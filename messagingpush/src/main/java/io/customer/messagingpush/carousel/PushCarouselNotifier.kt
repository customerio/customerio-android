package io.customer.messagingpush.carousel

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
 * Shows a [PushCarousel] as one notification whose expanded view is the current card, and redraws it in place
 * when the user taps an arrow.
 */
internal class PushCarouselNotifier(private val context: Context, dispatchers: DispatchersProvider) {

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    // Arrow taps, dismissals and card taps run one at a time, in the order they arrive. So two quick taps
    // move two cards, and a redraw can never land after the dismissal that removed its carousel.
    private val queue = Channel<Runnable>(Channel.UNLIMITED)

    init {
        CoroutineScope(dispatchers.background).launch {
            for (task in queue) task.run()
        }
    }

    fun filesForNewCarousel(deliveryId: String): PushCarouselFiles =
        PushCarouselFiles.forNewCarousel(context, notificationId = deliveryId.hashCode(), showing = showing())

    /** Shows a carousel that just arrived, with the [cards] whose images downloaded. False when it can't be drawn or posted. */
    fun post(files: PushCarouselFiles, carousel: PushCarousel, cards: List<Int>, data: Map<String, String>, channelId: String): Boolean {
        val state = PushCarouselFiles.State(data, channelId, postedAt = System.currentTimeMillis(), cards = cards, current = 0)
        return try {
            files.writeState(state)
            val notification = compose(files, carousel, state) ?: return false
            notificationManager.notify(NOTIFICATION_TAG, files.notificationId, notification)
            true
        } catch (e: Exception) {
            // False rather than thrown, so the fallback push still gets its downloaded image and the files are deleted.
            SDKComponent.pushLogger.logPushCarouselPostFailed(e)
            false
        }
    }

    fun move(notificationId: Int, step: Int, onDone: () -> Unit) = enqueue(onDone) {
        val files = PushCarouselFiles.of(context, notificationId)
        val moved = files.readState()?.let { state -> movedCarousel(files, state, step) }
        // A swipe removes the notification before its delete intent reaches close(), so ask the system just before posting.
        val shown = notificationManager.activeNotifications.find { it.tag == NOTIFICATION_TAG && it.id == notificationId } ?: return@enqueue
        if (moved == null) {
            // Without its state, or with fewer than two images left, the carousel can't move, so it becomes an ordinary notification.
            notificationManager.notify(NOTIFICATION_TAG, notificationId, ordinary(shown.notification))
            return@enqueue
        }
        val (state, notification) = moved
        notificationManager.notify(NOTIFICATION_TAG, notificationId, notification)
        files.writeState(state)
    }

    /** Removes the carousel, from a swipe or a tap, and stops any redraw still queued for it. */
    fun close(notificationId: Int, onDone: () -> Unit = {}) = enqueue(onDone) {
        notificationManager.cancel(NOTIFICATION_TAG, notificationId)
        PushCarouselFiles.of(context, notificationId).delete()
    }

    /** [state] moved by [step], with its notification. Null when fewer than two cards can still be drawn. */
    private fun movedCarousel(files: PushCarouselFiles, state: PushCarouselFiles.State, step: Int): Pair<PushCarouselFiles.State, Notification>? {
        val carousel = PushCarousel.parse(state.data[PushCarousel.DATA_KEY]) ?: return null
        var moved = state.copy(current = (state.current + step).mod(state.cards.size))
        while (true) {
            compose(files, carousel, moved)?.let { notification -> return moved to notification }
            // The system can delete cached files while a carousel shows, so drop a card whose image is gone and try the next.
            if (moved.cards.size <= PushCarousel.MIN_CARDS) return null
            val remaining = moved.cards - moved.cards[moved.current]
            val from = if (step > 0) moved.current - 1 else moved.current
            moved = moved.copy(cards = remaining, current = (from + step).mod(remaining.size))
        }
    }

    private fun ordinary(carousel: Notification): Notification =
        Notification.Builder.recoverBuilder(context, carousel)
            .setCustomBigContentView(null)
            .setStyle(Notification.BigTextStyle().bigText(carousel.extras.getCharSequence(Notification.EXTRA_TEXT)))
            .build()

    private fun enqueue(onDone: () -> Unit, task: () -> Unit) {
        queue.trySend(
            Runnable {
                try {
                    task()
                } catch (e: Exception) {
                    SDKComponent.pushLogger.logPushCarouselUpdateFailed(e)
                } finally {
                    onDone()
                }
            }
        )
    }

    private fun showing(): Set<Int> =
        notificationManager.activeNotifications.filter { it.tag == NOTIFICATION_TAG }.map { it.id }.toSet()

    private fun compose(files: PushCarouselFiles, carousel: PushCarousel, state: PushCarouselFiles.State): Notification? {
        val index = state.cards[state.current]
        // Cards are 2:1, decoded no wider than the screen and cropped from the center to fill the card, as on iOS.
        val width = context.resources.displayMetrics.widthPixels.coerceIn(1, MAX_CARD_WIDTH_PX)
        val picture = BitmapDownloader.decodeFile(files.card(index), width, width / 2, centerCrop = true)
            ?.let(::eightBitColor) ?: return null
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
        // No large icon: from Android 12 the expanded view keeps room for it, which halves the card image.
        val builder = context.pushNotificationBuilder(state.channelId, title, body, context.defaultPushSmallIcon(), context.defaultPushColor())
            // A redraw keeps the arrival time.
            .setWhen(state.postedAt)
        SDKComponent.pushModuleConfig.notificationCallback?.onNotificationComposed(payload, builder)
        // Set after the host's callback, since the carousel doesn't work without them and a redraw must not alert again.
        return builder
            .setOnlyAlertOnce(true)
            .setStyle(NotificationCompat.DecoratedCustomViewStyle())
            .setCustomBigContentView(cardView(files.notificationId, carousel.cards[index], state, picture, payload))
            .setContentIntent(openIntent(files.notificationId, payload, cardId = null))
            .setDeleteIntent(broadcast(files.notificationId, ACTION_DISMISS))
            .build()
    }

    /** [picture] at 4 bytes a pixel. A 16-bit image decodes to 8, which puts a full-width card over Android's custom view size warning. */
    private fun eightBitColor(picture: Bitmap): Bitmap {
        if (picture.config == Bitmap.Config.ARGB_8888) return picture
        return picture.copy(Bitmap.Config.ARGB_8888, false)?.also { picture.recycle() } ?: picture
    }

    private fun cardView(
        notificationId: Int,
        card: PushCarousel.Card,
        state: PushCarouselFiles.State,
        picture: Bitmap,
        payload: CustomerIOParsedPushPayload
    ): RemoteViews {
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
            setOnClickPendingIntent(
                R.id.cio_push_carousel_card,
                openIntent(notificationId, payload.copy(deepLink = card.link ?: payload.deepLink), card.id)
            )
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

    private fun openIntent(notificationId: Int, payload: CustomerIOParsedPushPayload, cardId: String?): PendingIntent {
        val intent = Intent(context, NotificationClickReceiverActivity::class.java)
            // Intents that differ only in extras share one PendingIntent, so each target gets its own data.
            .setData("$URI_SCHEME://$notificationId/open/${cardId.orEmpty()}".toUri())
            .putExtra(NotificationClickReceiverActivity.NOTIFICATION_PAYLOAD_EXTRA, payload)
            .putExtra(EXTRA_NOTIFICATION_ID, notificationId)
            .putExtra(EXTRA_CARD_ID, cardId)
        return PendingIntent.getActivity(context, notificationId, intent, PENDING_INTENT_FLAGS)
    }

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
        const val EXTRA_CARD_ID = "io.customer.messagingpush.carousel.CARD_ID"
        const val EXTRA_STEP = "io.customer.messagingpush.carousel.STEP"

        private const val URI_SCHEME = "cio-push-carousel"
        private const val PENDING_INTENT_FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        // 960 x 480 ARGB_8888 is 1,843,200 bytes. Android warns that a custom notification view over 2,000,000
        // bytes of bitmaps may be stripped.
        private const val MAX_CARD_WIDTH_PX = 960
    }
}
