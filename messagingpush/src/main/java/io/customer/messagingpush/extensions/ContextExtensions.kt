package io.customer.messagingpush.extensions

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.media.RingtoneManager
import android.os.Build
import android.os.Bundle
import androidx.annotation.ColorInt
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.extensions.applicationMetaData

@SuppressLint("DiscouragedApi")
@DrawableRes
internal fun Context.getDrawableByName(name: String?): Int? {
    if (name.isNullOrBlank()) {
        return null
    }

    // Using getIdentifier is discouraged, but it's the only way to get drawable resource by name.
    // We need this to get the icon from push payload.
    return resources?.getIdentifier(name, "drawable", packageName)?.takeUnless { id ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            id == Resources.ID_NULL
        } else {
            id == 0
        }
    }
}

@ColorInt
internal fun Context.getColorOrNull(@ColorRes id: Int): Int? = try {
    ContextCompat.getColor(this, id)
} catch (ex: Resources.NotFoundException) {
    SDKComponent.logger.error("Invalid resource $id, ${ex.message}")
    null
}

private const val FCM_METADATA_DEFAULT_NOTIFICATION_ICON = "com.google.firebase.messaging.default_notification_icon"
private const val FCM_METADATA_DEFAULT_NOTIFICATION_COLOR = "com.google.firebase.messaging.default_notification_color"

/** A builder with what every push the SDK shows has, before its style and intents. */
internal fun Context.pushNotificationBuilder(
    channelId: String,
    title: String,
    body: String,
    @DrawableRes smallIcon: Int,
    @ColorInt color: Int?
): NotificationCompat.Builder = NotificationCompat.Builder(this, channelId)
    .setSmallIcon(smallIcon)
    .setContentTitle(title)
    .setContentText(body)
    .setAutoCancel(true)
    .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))
    .setTicker(applicationInfo.loadLabel(packageManager))
    .apply { color?.let { setColor(it) } }

/** The small icon for a push that names none: the app's Firebase default, else the app icon. */
@DrawableRes
internal fun Context.defaultPushSmallIcon(appMetaData: Bundle? = applicationMetaData()): Int =
    appMetaData?.getMetaDataResource(name = FCM_METADATA_DEFAULT_NOTIFICATION_ICON) ?: applicationInfo.icon

/** The accent color for a push that names none: the app's Firebase default, as a color resource or a string. */
@ColorInt
internal fun Context.defaultPushColor(appMetaData: Bundle? = applicationMetaData()): Int? =
    appMetaData?.getMetaDataResource(name = FCM_METADATA_DEFAULT_NOTIFICATION_COLOR)?.let { id -> getColorOrNull(id) }
        ?: appMetaData?.getMetaDataString(name = FCM_METADATA_DEFAULT_NOTIFICATION_COLOR)?.toColorOrNull()
