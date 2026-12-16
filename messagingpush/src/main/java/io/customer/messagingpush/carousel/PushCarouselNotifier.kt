package io.customer.messagingpush.carousel

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import io.customer.messagingpush.CustomerIOPushNotificationHandler
import io.customer.messagingpush.R
import io.customer.messagingpush.activity.createIntentForNotificationClick
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload
import io.customer.messagingpush.di.pushLogger
import io.customer.messagingpush.di.pushModuleConfig
import io.customer.messagingpush.util.BitmapDownloader
import io.customer.messagingpush.util.PushTrackingUtil
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * Shows a [PushCarousel] as one notification whose expanded view is the current card, and redraws it in place
 * when the user taps an arrow.
 */
internal class PushCarouselNotifier(private val context: Context, dispatchers: DispatchersProvider) {

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    // Arrow taps, redraws, dismissals and card taps run one at a time, in the order they arrive. So two quick taps
    // move two cards, and a redraw can never land after the dismissal that removed its carousel.
    private val queue = Channel<Runnable>(Channel.UNLIMITED)
    private val timer = Handler(Looper.getMainLooper())

    // Only the queue reads and writes these.
    private val waiting = mutableMapOf<Int, Redraw>()
    private var lastRedrawAt: Long? = null

    /** A carousel's next redraw: the direction of the latest tap, and the taps it finishes. */
    private class Redraw(var step: Int, val done: MutableList<() -> Unit>)

    init {
        CoroutineScope(dispatchers.background).launch {
            for (task in queue) task.run()
        }
    }

    fun filesForNewCarousel(deliveryId: String): PushCarouselFiles =
        PushCarouselFiles.forNewCarousel(context, notificationId = deliveryId.hashCode(), showing = showing())

    /**
     * Shows a carousel that just arrived, with the [cards] whose images downloaded. [builder] is the push's notification,
     * already holding the [title], [body], icon and color the push resolved. False when it can't be drawn or posted.
     */
    fun post(
        files: PushCarouselFiles,
        carousel: PushCarousel,
        cards: List<Int>,
        data: Map<String, String>,
        title: String,
        body: String,
        builder: NotificationCompat.Builder
    ): Boolean {
        val state = PushCarouselFiles.State(data, cards, current = 0)
        return try {
            files.writeState(state)
            val notification = compose(files, carousel, state, payload(data).copy(title = title, body = body), builder) ?: return false
            notificationManager.notify(NOTIFICATION_TAG, files.notificationId, notification)
            true
        } catch (e: Exception) {
            // False rather than thrown, so the fallback push still gets its downloaded image and the files are deleted.
            SDKComponent.pushLogger.logPushCarouselPostFailed(e)
            false
        }
    }

    /** Moves the saved card by [step] at once, so every tap counts, and calls [onDone] once a redraw shows it. */
    fun move(notificationId: Int, step: Int, onDone: () -> Unit) = enqueue(onDone) { finish ->
        val files = PushCarouselFiles.of(context, notificationId)
        files.readState()?.let { state -> save(files, state.copy(current = (state.current + step).mod(state.cards.size))) }
        val redraw = waiting[notificationId]
        if (redraw != null) {
            // Android hands the receiver a tap only after the previous one finished, but its docs don't promise that,
            // so a tap that arrives while a redraw waits joins it.
            redraw.step = step
            redraw.done += finish
        } else {
            waiting[notificationId] = Redraw(step, mutableListOf(finish))
            redrawWhenDue(notificationId)
        }
    }

    /** Removes the carousel after it's swiped away or cleared. */
    fun close(notificationId: Int, onDone: () -> Unit) = enqueue(onDone) { finish ->
        remove(notificationId)
        finish()
    }

    /**
     * Closes the carousel after a tap on it or a card, unless the app turned auto-cancel off, as for any push. Android
     * closes a push itself only for a tap outside its custom views, and never deletes the carousel's files.
     */
    fun closeAfterTap(notificationId: Int) = enqueue(onDone = {}) { finish ->
        val autoCancel = shown(notificationId)?.let { it.notification.flags and Notification.FLAG_AUTO_CANCEL != 0 } ?: true
        if (autoCancel) remove(notificationId)
        finish()
    }

    /** Cancels the carousel, deletes its files, and drops any redraw still waiting for it. */
    private fun remove(notificationId: Int) {
        notificationManager.cancel(NOTIFICATION_TAG, notificationId)
        PushCarouselFiles.of(context, notificationId).delete()
        waiting.remove(notificationId)?.done?.forEach { it() }
    }

    /**
     * Android drops an app's notification updates beyond 5 a second, which would leave the card showing behind the
     * saved one. So redraws of every carousel go out at least [MIN_REDRAW_INTERVAL_MS] apart, and since the receiver
     * holds each tap until its redraw is out, quick taps are drawn one by one.
     */
    private fun redrawWhenDue(notificationId: Int) {
        val redraw = waiting[notificationId] ?: return
        val wait = lastRedrawAt?.let { it + MIN_REDRAW_INTERVAL_MS - SystemClock.elapsedRealtime() } ?: 0
        if (wait > 0) {
            timer.postDelayed({ queue.trySend(Runnable { redrawWhenDue(notificationId) }) }, wait)
            return
        }
        waiting.remove(notificationId)
        try {
            redraw(notificationId, redraw.step)
        } catch (e: Exception) {
            SDKComponent.pushLogger.logPushCarouselUpdateFailed(e)
        } finally {
            redraw.done.forEach { it() }
        }
    }

    private fun redraw(notificationId: Int, step: Int) {
        val files = PushCarouselFiles.of(context, notificationId)
        val saved = files.readState()
        val view = saved?.let { cardToDraw(files, it, step) }?.takeIf { (state, _) -> state == saved || save(files, state) }?.second
        // A swipe removes the notification before its delete intent reaches close(), so ask the system just before posting.
        val shown = shown(notificationId)
        if (shown == null) {
            files.delete()
            return
        }
        val notification = if (view == null) {
            // Without its state, or with fewer than two images left, the carousel can't move, so it becomes an ordinary notification.
            ordinary(shown.notification)
        } else {
            // A copy of the posted notification keeps the host's changes, the post time and alerting only once, without calling the host again.
            Notification.Builder.recoverBuilder(context, shown.notification).setCustomBigContentView(view).build()
        }
        notificationManager.notify(NOTIFICATION_TAG, notificationId, notification)
        // Timed from when the update has reached Android, which counts it then, however long the card's picture took to send.
        lastRedrawAt = SystemClock.elapsedRealtime()
    }

    /**
     * Saves [state], or deletes the carousel's files when it can't, as when storage is full. Its arrows couldn't move
     * it, so without its files a redraw turns it into an ordinary notification, as when Android deletes them.
     */
    private fun save(files: PushCarouselFiles, state: PushCarouselFiles.State): Boolean = try {
        files.writeState(state)
        true
    } catch (e: IOException) {
        SDKComponent.pushLogger.logPushCarouselUpdateFailed(e)
        files.delete()
        false
    }

    /** The view of [state]'s card, or of the next one in [step]'s direction whose image is still there. Null when fewer than two can be drawn. */
    private fun cardToDraw(files: PushCarouselFiles, state: PushCarouselFiles.State, step: Int): Pair<PushCarouselFiles.State, RemoteViews>? {
        val carousel = PushCarousel.parse(state.data[PushCarousel.DATA_KEY]) ?: return null
        val payload = payload(state.data)
        var drawn = state
        while (true) {
            cardView(files, carousel, drawn, payload)?.let { view -> return drawn to view }
            // The system can delete cached files while a carousel shows, so drop a card whose image is gone and try the next.
            if (drawn.cards.size <= PushCarousel.MIN_CARDS) return null
            val remaining = drawn.cards - drawn.cards[drawn.current]
            val from = if (step > 0) drawn.current - 1 else drawn.current
            drawn = drawn.copy(cards = remaining, current = (from + step).mod(remaining.size))
        }
    }

    private fun ordinary(carousel: Notification): Notification =
        Notification.Builder.recoverBuilder(context, carousel)
            .setCustomBigContentView(null)
            .setStyle(Notification.BigTextStyle().bigText(carousel.extras.getCharSequence(Notification.EXTRA_TEXT)))
            .build()

    /** Runs [task] on the queue. The task calls the finish it's given when its work is done; a failure calls it at once. */
    private fun enqueue(onDone: () -> Unit, task: (finish: () -> Unit) -> Unit) {
        queue.trySend(
            Runnable {
                try {
                    task(onDone)
                } catch (e: Exception) {
                    SDKComponent.pushLogger.logPushCarouselUpdateFailed(e)
                    onDone()
                }
            }
        )
    }

    private fun shown(notificationId: Int): StatusBarNotification? =
        notificationManager.activeNotifications.find { it.tag == NOTIFICATION_TAG && it.id == notificationId }

    private fun showing(): Set<Int> =
        notificationManager.activeNotifications.filter { it.tag == NOTIFICATION_TAG }.map { it.id }.toSet()

    private fun compose(
        files: PushCarouselFiles,
        carousel: PushCarousel,
        state: PushCarouselFiles.State,
        payload: CustomerIOParsedPushPayload,
        builder: NotificationCompat.Builder
    ): Notification? {
        val view = cardView(files, carousel, state, payload) ?: return null
        SDKComponent.pushModuleConfig.notificationCallback?.onNotificationComposed(payload, builder)
        // Set after the host's callback, since the carousel doesn't work without them. No large icon: from Android 12
        // the expanded view keeps room for it, which halves the card image.
        return builder
            .setLargeIcon(null as Bitmap?)
            .setOnlyAlertOnce(true)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomBigContentView(view)
            .setContentIntent(openIntent(files.notificationId, payload, cardId = null))
            .setDeleteIntent(broadcast(files.notificationId, ACTION_DISMISS))
            .build()
    }

    private fun payload(data: Map<String, String>) = CustomerIOParsedPushPayload(
        extras = Bundle().apply { data.forEach { (key, value) -> putString(key, value) } },
        deepLink = data[CustomerIOPushNotificationHandler.DEEP_LINK_KEY],
        cioDeliveryId = data[PushTrackingUtil.DELIVERY_ID_KEY].orEmpty(),
        cioDeliveryToken = data[PushTrackingUtil.DELIVERY_TOKEN_KEY].orEmpty(),
        title = data[CustomerIOPushNotificationHandler.TITLE_KEY].orEmpty(),
        body = data[CustomerIOPushNotificationHandler.BODY_KEY].orEmpty()
    )

    /** [picture] at 4 bytes a pixel. A 16-bit image decodes to 8, which puts a full-width card over Android's custom view size warning. */
    private fun eightBitColor(picture: Bitmap): Bitmap {
        if (picture.config == Bitmap.Config.ARGB_8888) return picture
        return picture.copy(Bitmap.Config.ARGB_8888, false)?.also { picture.recycle() } ?: picture
    }

    /** [state]'s card, or null when its image is gone or won't decode. */
    private fun cardView(
        files: PushCarouselFiles,
        carousel: PushCarousel,
        state: PushCarouselFiles.State,
        payload: CustomerIOParsedPushPayload
    ): RemoteViews? {
        val index = state.cards[state.current]
        // Cropped from the center to 2:1, the shape iOS shows, and decoded no wider than the screen. The card shows all of it.
        val width = context.resources.displayMetrics.widthPixels.coerceIn(1, MAX_CARD_WIDTH_PX)
        val picture = BitmapDownloader.decodeFile(files.card(index), width, width / 2, centerCrop = true)
            ?.let(::eightBitColor) ?: return null
        val card = carousel.cards[index]
        val notificationId = files.notificationId
        val position = state.current + 1
        return RemoteViews(context.packageName, R.layout.cio_push_carousel).apply {
            setImageViewBitmap(R.id.cio_push_carousel_image, picture)
            setContentDescription(R.id.cio_push_carousel_image, card.title)
            setTextOrHide(R.id.cio_push_carousel_title, card.title)
            setTextOrHide(R.id.cio_push_carousel_subtitle, card.subtitle)
            setTextViewText(
                R.id.cio_push_carousel_indicator,
                context.getString(R.string.cio_push_carousel_indicator, position, state.cards.size)
            )
            setContentDescription(R.id.cio_push_carousel_indicator, cardDescription(card, payload.title, position, state.cards.size))
            setOnClickPendingIntent(R.id.cio_push_carousel_card, openIntent(notificationId, PushCarousel.tapped(payload, card), card.id))
            setOnClickPendingIntent(R.id.cio_push_carousel_previous, broadcast(notificationId, ACTION_MOVE, step = -1))
            setOnClickPendingIntent(R.id.cio_push_carousel_next, broadcast(notificationId, ACTION_MOVE, step = 1))
        }
    }

    /** A card without text would be read only as its position, so it borrows the push's title. */
    private fun cardDescription(card: PushCarousel.Card, pushTitle: String, position: Int, count: Int): String =
        if (card.title == null && card.subtitle == null && pushTitle.isNotBlank()) {
            context.getString(R.string.cio_push_carousel_indicator_description_with_push_title, pushTitle, position, count)
        } else {
            context.getString(R.string.cio_push_carousel_indicator_description, position, count)
        }

    private fun RemoteViews.setTextOrHide(viewId: Int, text: String?) {
        setTextViewText(viewId, text)
        setViewVisibility(viewId, if (text == null) View.GONE else View.VISIBLE)
    }

    private fun openIntent(notificationId: Int, payload: CustomerIOParsedPushPayload, cardId: String?): PendingIntent =
        createIntentForNotificationClick(
            context,
            requestCode = notificationId,
            payload = payload,
            data = "$URI_SCHEME://$notificationId/open/${cardId.orEmpty()}".toUri(),
            extras = bundleOf(EXTRA_NOTIFICATION_ID to notificationId)
        )

    private fun broadcast(notificationId: Int, action: String, step: Int = 0): PendingIntent {
        val intent = Intent(context, PushCarouselReceiver::class.java)
            .setAction(action)
            .setData("$URI_SCHEME://$notificationId/$action/$step".toUri())
            .putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            .putExtra(EXTRA_STEP, step)
        return PendingIntent.getBroadcast(context, notificationId, intent, PENDING_INTENT_FLAGS)
    }

    companion object {
        const val NOTIFICATION_TAG = "cio_push_carousel"
        const val ACTION_MOVE = "io.customer.messagingpush.carousel.MOVE"
        const val ACTION_DISMISS = "io.customer.messagingpush.carousel.DISMISS"
        const val EXTRA_NOTIFICATION_ID = "io.customer.messagingpush.carousel.NOTIFICATION_ID"
        const val EXTRA_STEP = "io.customer.messagingpush.carousel.STEP"

        private const val URI_SCHEME = "cio-push-carousel"
        private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        private const val MIN_REDRAW_INTERVAL_MS = 250L

        // 960 x 480 ARGB_8888 is 1,843,200 bytes. Android warns that a custom notification view over 2,000,000
        // bytes of bitmaps may be stripped.
        private const val MAX_CARD_WIDTH_PX = 960
    }
}
