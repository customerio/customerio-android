package io.customer.messagingpush.story

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import io.customer.messagingpush.CustomerIOPushNotificationHandler
import io.customer.messagingpush.R
import io.customer.messagingpush.activity.NotificationClickReceiverActivity
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload
import io.customer.messagingpush.di.pushLogger
import io.customer.messagingpush.di.pushModuleConfig
import io.customer.messagingpush.extensions.defaultPushColor
import io.customer.messagingpush.extensions.defaultPushSmallIcon
import io.customer.messagingpush.extensions.pushNotificationBuilder
import io.customer.messagingpush.util.BitmapDownloader
import io.customer.messagingpush.util.PushTrackingUtil
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Shows a [PushStory] as one notification whose expanded view is the current page, and redraws it in place
 * when the user taps an arrow.
 */
internal class PushStoryNotifier(private val context: Context, dispatchers: DispatchersProvider) {

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    // Arrow taps, dismissals and page taps run one at a time, in the order they arrive. So two quick taps
    // move two pages, and a redraw can never land after the dismissal that removed its story.
    private val queue = Channel<Runnable>(Channel.UNLIMITED)

    init {
        CoroutineScope(dispatchers.background).launch {
            for (task in queue) task.run()
        }
    }

    fun filesForNewStory(deliveryId: String): PushStoryFiles =
        PushStoryFiles.forNewStory(context, notificationId = deliveryId.hashCode(), showing = showing())

    /** Shows a story that just arrived, with the [pages] whose images downloaded. False when it can't be drawn. */
    fun post(files: PushStoryFiles, story: PushStory, pages: List<Int>, data: Map<String, String>, channelId: String): Boolean {
        val state = PushStoryFiles.State(data, channelId, postedAt = System.currentTimeMillis(), pages = pages, current = 0)
        files.writeState(state)
        val notification = compose(files, story, state) ?: return false
        notificationManager.notify(NOTIFICATION_TAG, files.notificationId, notification)
        return true
    }

    fun move(notificationId: Int, step: Int, onDone: () -> Unit) = enqueue(onDone) {
        val files = PushStoryFiles.of(context, notificationId)
        val state = files.readState() ?: return@enqueue
        val story = PushStory.parse(state.data[PushStory.DATA_KEY]) ?: return@enqueue
        var moved = state.copy(current = (state.current + step).mod(state.pages.size))
        var notification = compose(files, story, moved)
        // The system can delete cached files while a story shows, so drop a page whose image is gone and try the next.
        while (notification == null && moved.pages.size > PushStory.MIN_PAGES) {
            val remaining = moved.pages - moved.pages[moved.current]
            val from = if (step > 0) moved.current - 1 else moved.current
            moved = moved.copy(pages = remaining, current = (from + step).mod(remaining.size))
            notification = compose(files, story, moved)
        }
        notification ?: return@enqueue
        // A swipe removes the notification before its delete intent reaches close(), so ask the system just before posting.
        if (notificationId !in showing()) return@enqueue
        notificationManager.notify(NOTIFICATION_TAG, notificationId, notification)
        files.writeState(moved)
    }

    /** Removes the story, from a swipe or a tap, and stops any redraw still queued for it. */
    fun close(notificationId: Int, onDone: () -> Unit = {}) = enqueue(onDone) {
        notificationManager.cancel(NOTIFICATION_TAG, notificationId)
        PushStoryFiles.of(context, notificationId).delete()
    }

    private fun enqueue(onDone: () -> Unit, task: () -> Unit) {
        queue.trySend(
            Runnable {
                try {
                    task()
                } catch (e: Exception) {
                    SDKComponent.pushLogger.logPushStoryUpdateFailed(e)
                } finally {
                    onDone()
                }
            }
        )
    }

    private fun showing(): Set<Int> =
        notificationManager.activeNotifications.filter { it.tag == NOTIFICATION_TAG }.map { it.id }.toSet()

    private fun compose(files: PushStoryFiles, story: PushStory, state: PushStoryFiles.State): Notification? {
        val index = state.pages[state.current]
        // Pages are 2:1, decoded no wider than the screen.
        val width = context.resources.displayMetrics.widthPixels.coerceIn(1, MAX_PAGE_WIDTH_PX)
        val picture = BitmapDownloader.decodeFile(files.page(index), width, width / 2) ?: return null
        val data = state.data
        val title = data[CustomerIOPushNotificationHandler.TITLE_KEY].orEmpty()
        val body = data[CustomerIOPushNotificationHandler.BODY_KEY].orEmpty()
        val payload = CustomerIOParsedPushPayload(
            extras = Bundle().apply { data.forEach { (key, value) -> putString(key, value) } },
            deepLink = data[CustomerIOPushNotificationHandler.DEEP_LINK_KEY],
            cioDeliveryId = data[PushTrackingUtil.DELIVERY_ID_KEY].orEmpty(),
            cioDeliveryToken = data[PushTrackingUtil.DELIVERY_TOKEN_KEY].orEmpty(),
            title = title,
            body = body
        )
        // No large icon: from Android 12 the expanded view keeps room for it, which halves the page image.
        val builder = context.pushNotificationBuilder(state.channelId, title, body, context.defaultPushSmallIcon(), context.defaultPushColor())
            // A redraw keeps the arrival time.
            .setWhen(state.postedAt)
        SDKComponent.pushModuleConfig.notificationCallback?.onNotificationComposed(payload, builder)
        // Set after the host's callback, since the story doesn't work without them and a redraw must not alert again.
        return builder
            .setOnlyAlertOnce(true)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomBigContentView(pageView(files.notificationId, story.pages[index], state, picture, payload))
            .setContentIntent(openIntent(files.notificationId, payload, pageId = null))
            .setDeleteIntent(broadcast(files.notificationId, ACTION_DISMISS))
            .build()
    }

    private fun pageView(
        notificationId: Int,
        page: PushStory.Page,
        state: PushStoryFiles.State,
        picture: Bitmap,
        payload: CustomerIOParsedPushPayload
    ): RemoteViews {
        val position = state.current + 1
        return RemoteViews(context.packageName, R.layout.cio_push_story).apply {
            setImageViewBitmap(R.id.cio_push_story_image, picture)
            setContentDescription(R.id.cio_push_story_image, page.title)
            setTextOrHide(R.id.cio_push_story_title, page.title)
            setTextOrHide(R.id.cio_push_story_subtitle, page.subtitle)
            setTextViewText(
                R.id.cio_push_story_indicator,
                context.getString(R.string.cio_push_story_indicator, position, state.pages.size)
            )
            setContentDescription(
                R.id.cio_push_story_indicator,
                context.getString(R.string.cio_push_story_indicator_description, position, state.pages.size)
            )
            setOnClickPendingIntent(
                R.id.cio_push_story_page,
                openIntent(notificationId, payload.copy(deepLink = page.link ?: payload.deepLink), page.id)
            )
            setOnClickPendingIntent(R.id.cio_push_story_previous, broadcast(notificationId, ACTION_MOVE, step = -1))
            setOnClickPendingIntent(R.id.cio_push_story_next, broadcast(notificationId, ACTION_MOVE, step = 1))
        }
    }

    private fun RemoteViews.setTextOrHide(viewId: Int, text: String?) {
        setTextViewText(viewId, text)
        setViewVisibility(viewId, if (text == null) View.GONE else View.VISIBLE)
    }

    private fun openIntent(notificationId: Int, payload: CustomerIOParsedPushPayload, pageId: String?): PendingIntent {
        val intent = Intent(context, NotificationClickReceiverActivity::class.java)
            // Intents that differ only in extras share one PendingIntent, so each target gets its own data.
            .setData("$URI_SCHEME://$notificationId/open/${pageId.orEmpty()}".toUri())
            .putExtra(NotificationClickReceiverActivity.NOTIFICATION_PAYLOAD_EXTRA, payload)
            .putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            .putExtra(EXTRA_PAGE_ID, pageId)
        return PendingIntent.getActivity(context, notificationId, intent, PENDING_INTENT_FLAGS)
    }

    private fun broadcast(notificationId: Int, action: String, step: Int = 0): PendingIntent {
        val intent = Intent(context, PushStoryReceiver::class.java)
            .setAction(action)
            .setData("$URI_SCHEME://$notificationId/$action/$step".toUri())
            .putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            .putExtra(EXTRA_STEP, step)
        return PendingIntent.getBroadcast(context, notificationId, intent, PENDING_INTENT_FLAGS)
    }

    companion object {
        const val NOTIFICATION_TAG = "cio_push_story"
        const val ACTION_MOVE = "io.customer.messagingpush.story.MOVE"
        const val ACTION_DISMISS = "io.customer.messagingpush.story.DISMISS"
        const val EXTRA_NOTIFICATION_ID = "io.customer.messagingpush.story.NOTIFICATION_ID"
        const val EXTRA_PAGE_ID = "io.customer.messagingpush.story.PAGE_ID"
        const val EXTRA_STEP = "io.customer.messagingpush.story.STEP"

        private const val URI_SCHEME = "cio-push-story"
        private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        // 960 x 480 ARGB_8888 is 1,843,200 bytes. Android warns that a custom notification view over 2,000,000
        // bytes of bitmaps may be stripped.
        private const val MAX_PAGE_WIDTH_PX = 960
    }
}
