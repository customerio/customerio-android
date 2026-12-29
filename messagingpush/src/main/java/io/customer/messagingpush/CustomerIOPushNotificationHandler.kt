package io.customer.messagingpush

import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.media.RingtoneManager
import android.os.Bundle
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import io.customer.messagingpush.activity.createIntentForNotificationClick
import io.customer.messagingpush.carousel.PushCarousel
import io.customer.messagingpush.data.model.CustomerIOBackgroundPushPayload
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload
import io.customer.messagingpush.di.backgroundPushCallbackFallback
import io.customer.messagingpush.di.backgroundPushDeliveryMetrics
import io.customer.messagingpush.di.liveNotificationManager
import io.customer.messagingpush.di.pushCarouselNotifier
import io.customer.messagingpush.di.pushLogger
import io.customer.messagingpush.di.pushMessageProcessor
import io.customer.messagingpush.di.pushModuleConfig
import io.customer.messagingpush.extensions.*
import io.customer.messagingpush.processor.BackgroundPushDeliveryMetrics
import io.customer.messagingpush.processor.BackgroundPushParseResult
import io.customer.messagingpush.processor.BackgroundPushParser
import io.customer.messagingpush.processor.PushMessageProcessor
import io.customer.messagingpush.util.BitmapDownloader
import io.customer.messagingpush.util.NotificationChannelCreator
import io.customer.messagingpush.util.PushTrackingUtil.Companion.DELIVERY_ID_KEY
import io.customer.messagingpush.util.PushTrackingUtil.Companion.DELIVERY_TOKEN_KEY
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.extensions.applicationMetaData
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Class to handle PushNotification.
 *
 * Make sure [CustomerIO] instance is always initialized before using this class.
 */
internal class CustomerIOPushNotificationHandler(
    // Lazy since the processor keeps the module config it's built with, so a push that doesn't need it, a silent
    // one included, never builds it before SDK setup.
    private val pushMessageProcessor: Lazy<PushMessageProcessor> = lazy { SDKComponent.pushMessageProcessor },
    private val remoteMessage: RemoteMessage,
    private val notificationChannelCreator: NotificationChannelCreator,
    // Lazy so a regular push never builds it.
    private val backgroundPushDeliveryMetrics: Lazy<BackgroundPushDeliveryMetrics> = lazy { SDKComponent.backgroundPushDeliveryMetrics }
) {

    companion object {
        const val DEEP_LINK_KEY = "link"
        const val IMAGE_KEY = "image"
        const val TITLE_KEY = "title"
        const val BODY_KEY = "body"

        const val NOTIFICATION_REQUEST_CODE = "requestCode"
        private const val FCM_METADATA_DEFAULT_NOTIFICATION_ICON =
            "com.google.firebase.messaging.default_notification_icon"
        private const val FCM_METADATA_DEFAULT_NOTIFICATION_COLOR =
            "com.google.firebase.messaging.default_notification_color"
        private const val MAX_BIG_PICTURE_DIMENSION_PX = 1024
        private const val MAX_LARGE_ICON_DP = 64
    }

    private val diGraph = SDKComponent
    private val pushLogger = SDKComponent.pushLogger

    private val moduleConfig: MessagingPushModuleConfig
        get() = diGraph.pushModuleConfig

    private val bundle: Bundle by lazy {
        Bundle().apply {
            for (entry in remoteMessage.data) {
                putString(entry.key, entry.value)
            }
        }
    }

    fun handleMessage(
        context: Context,
        handleNotificationTrigger: Boolean = true
    ): Boolean {
        pushLogger.logReceivedPushMessage(remoteMessage, handleNotificationTrigger)
        // Check if message contains a data payload.
        if (bundle.isEmpty) {
            pushLogger.logReceivedEmptyPushMessage()
            return false
        }

        // A message with the silent delivery ID is never displayed, even one missing its token.
        when (val background = BackgroundPushParser.parse(remoteMessage)) {
            BackgroundPushParseResult.NotBackground -> Unit
            BackgroundPushParseResult.Unsupported -> {
                pushLogger.logUnsupportedBackgroundPush()
                return true
            }
            is BackgroundPushParseResult.Received -> {
                deliverBackgroundPush(context, background.payload)
                return true
            }
        }

        // Customer.io push notifications include data regarding the push
        // message in the data part of the payload which can be used to send
        // feedback into our system.
        val deliveryId = bundle.getString(DELIVERY_ID_KEY)
        val deliveryToken = bundle.getString(DELIVERY_TOKEN_KEY)

        if (deliveryId != null && deliveryToken != null) {
            // CIO push notification
            pushLogger.logReceivedCioPushMessage()
            // Use processor to track metrics properly and avoid duplication
            pushMessageProcessor.value.processRemoteMessageDeliveredMetrics(
                deliveryId = deliveryId,
                deliveryToken = deliveryToken
            )
        } else {
            pushLogger.logReceivedNonCioPushMessage()
            // not a CIO push notification
            return false
        }

        // Check if message contains a notification payload.
        if (handleNotificationTrigger) {
            handleNotification(context, deliveryId, deliveryToken)
        }

        return true
    }

    private fun deliverBackgroundPush(context: Context, payload: CustomerIOBackgroundPushPayload) {
        // A failed receipt must not keep the data from the app.
        try {
            backgroundPushDeliveryMetrics.value.trackDelivered(payload.deliveryId, payload.deliveryToken)
        } catch (error: Exception) {
            pushLogger.logBackgroundPushReceiptFailed(error)
        }
        val callback = moduleConfig.backgroundPushCallback ?: diGraph.backgroundPushCallbackFallback.callback
        if (callback == null) {
            pushLogger.logBackgroundPushCallbackMissing()
            return
        }
        try {
            callback.onBackgroundPushReceived(context, payload)
        } catch (error: Exception) {
            pushLogger.logBackgroundPushCallbackFailed(error)
        }
    }

    private fun handleNotification(
        context: Context,
        deliveryId: String,
        deliveryToken: String
    ) {
        pushLogger.logShowingPushNotification(remoteMessage)

        val applicationName = context.applicationInfo.loadLabel(context.packageManager).toString()

        val appMetaData = context.applicationMetaData()

        @DrawableRes
        val smallIcon: Int =
            remoteMessage.notification?.icon?.let { iconName -> context.getDrawableByName(iconName) }
                ?: appMetaData?.getMetaDataResource(name = FCM_METADATA_DEFAULT_NOTIFICATION_ICON)
                ?: context.applicationInfo.icon

        @ColorInt
        val tintColor: Int? =
            remoteMessage.notification?.color?.toColorOrNull()
                ?: appMetaData?.getMetaDataResource(name = FCM_METADATA_DEFAULT_NOTIFICATION_COLOR)
                    ?.let { id -> context.getColorOrNull(id) }
                ?: appMetaData?.getMetaDataString(name = FCM_METADATA_DEFAULT_NOTIFICATION_COLOR)
                    ?.toColorOrNull()

        // set title and body
        val title = bundle.getString(TITLE_KEY) ?: remoteMessage.notification?.title ?: ""
        val body = bundle.getString(BODY_KEY) ?: remoteMessage.notification?.body ?: ""

        val notificationManager =
            context.getSystemService(FirebaseMessagingService.NOTIFICATION_SERVICE) as NotificationManager

        // Branch before creating the standard channel: live notifications use their own
        // channel, so registering the standard one here would add a channel the user sees
        // in app settings but that nothing ever posts to.
        val activityId = bundle.getString(LiveNotificationHandler.CIO_INSTANCE_ID_KEY)
        if (activityId != null) {
            val liveChannelId = notificationChannelCreator.createLiveNotificationChannelIfNeededAndReturnChannelId(
                context = context,
                applicationName = applicationName,
                appMetaData = appMetaData,
                notificationManager = notificationManager
            )
            val liveNotificationHandler = LiveNotificationHandler(bundle)
            liveNotificationHandler.recordServerExpiry()
            // onNotificationComposed is intentionally not called for live notifications.
            // Dispatched rather than run inline: the handler performs a blocking branding-logo
            // download (up to ~20s), which would otherwise hold Firebase's onMessageReceived
            // thread and delay follow-up pushes.
            SDKComponent.liveNotificationManager.renderFromPush(activityId) { isSuperseded ->
                liveNotificationHandler.handle(
                    context = context,
                    deliveryId = deliveryId,
                    deliveryToken = deliveryToken,
                    smallIcon = smallIcon,
                    tintColor = tintColor,
                    channelId = liveChannelId,
                    notificationManager = notificationManager,
                    isSuperseded = isSuperseded
                )
            }
            return
        }

        val channelId = notificationChannelCreator.createNotificationChannelIfNeededAndReturnChannelId(
            context = context,
            applicationName = applicationName,
            appMetaData = appMetaData,
            notificationManager = notificationManager
        )

        // A carousel gets a builder of its own, since it can still fall back to this rich push after the app's callback changed it.
        fun pushBuilder() = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(smallIcon)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
            .setTicker(applicationName)
            .apply { tintColor?.let { color -> setColor(color) } }

        val display = context.resources.displayMetrics
        val maxPictureWidth = display.widthPixels.coerceIn(1, MAX_BIG_PICTURE_DIMENSION_PX)
        val maxPictureHeight = display.heightPixels.coerceIn(1, MAX_BIG_PICTURE_DIMENSION_PX)
        // check for image in data and notification payload to cater for both simple and rich push
        // data only payload (foreground and background)
        // notification + data payload (foreground)
        val imageUrl = bundle.getString(IMAGE_KEY) ?: remoteMessage.notification?.imageUrl?.toString()
        val carouselJson = bundle.getString(PushCarousel.DATA_KEY)
        val carousel = PushCarousel.parse(carouselJson)
        if (carouselJson != null && carousel == null) pushLogger.logShowingPushCarouselFallback("the SDK can't draw or track the carousel")
        val picture: Bitmap? = try {
            if (carousel == null) {
                imageUrl?.let { url -> BitmapDownloader.download(url, maxPictureWidth, maxPictureHeight) }
            } else {
                val carouselNotifier = diGraph.pushCarouselNotifier
                val files = carouselNotifier.filesForNewCarousel(deliveryId)
                // The time a single rich push image gets today, so a carousel that falls back is no slower.
                val deadline = BitmapDownloader.deadline()
                val downloads = files.download(carousel, fallbackImageUrl = imageUrl, deadline)
                // A card whose image fails is left out, as long as two cards remain to move between.
                if (downloads.cards.size < carousel.cards.size) pushLogger.logPushCarouselCardsLeftOut(carousel.cards.size - downloads.cards.size)
                if (downloads.cards.size >= PushCarousel.MIN_CARDS && carouselNotifier.post(files, carousel, downloads.cards, remoteMessage.data, title, body, pushBuilder())) return
                pushLogger.logShowingPushCarouselFallback("fewer than two cards could be downloaded and drawn, or posting failed")
                // When the cache can't take the image, as when storage is full, it's fetched into memory the way a rich push does, by the same deadline.
                val fallbackImage = downloads.fallbackImage?.let { file -> BitmapDownloader.decodeFile(file, maxPictureWidth, maxPictureHeight) }
                    ?: imageUrl?.let { url -> BitmapDownloader.download(url, maxPictureWidth, maxPictureHeight, deadline = deadline) }
                files.delete()
                fallbackImage
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }

        val requestCode = abs(System.currentTimeMillis().toInt())
        bundle.putInt(NOTIFICATION_REQUEST_CODE, requestCode)

        val notificationBuilder = pushBuilder()
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        picture?.let { addImage(context, it, notificationBuilder, body) }

        // set pending intent
        val payload = CustomerIOParsedPushPayload(
            extras = Bundle(bundle),
            deepLink = bundle.getString(DEEP_LINK_KEY),
            cioDeliveryId = deliveryId,
            cioDeliveryToken = deliveryToken,
            title = title,
            body = body
        )

        moduleConfig.notificationCallback?.onNotificationComposed(
            payload = payload,
            builder = notificationBuilder
        )
        createIntentForNotificationClick(
            context,
            requestCode,
            payload
        ).let { pendingIntent ->
            notificationBuilder.setContentIntent(pendingIntent)
        }

        val notification = notificationBuilder.build()
        notificationManager.notify(requestCode, notification)
    }

    private fun addImage(context: Context, bitmap: Bitmap, builder: NotificationCompat.Builder, body: String) {
        val style = NotificationCompat.BigPictureStyle()
            .bigLargeIcon(null as Bitmap?)
            .setSummaryText(body)
            .bigPicture(bitmap)
        val iconSize = (MAX_LARGE_ICON_DP * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        builder.setLargeIcon(BitmapDownloader.cropCenter(bitmap, iconSize, iconSize))
        builder.setStyle(style)
    }
}
