package io.customer.messagingpush.activity

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload

/**
 * The click intent of a notification the SDK renders: regular, live and carousel notifications.
 * A tap opens [NotificationClickReceiverActivity] with [payload] and any [extras].
 *
 * @param data tells apart intents that differ only in extras, which would otherwise share one PendingIntent.
 */
internal fun createIntentForNotificationClick(
    context: Context,
    requestCode: Int,
    payload: CustomerIOParsedPushPayload,
    data: Uri? = null,
    extras: Bundle? = null
): PendingIntent {
    val notifyIntent = Intent(context, NotificationClickReceiverActivity::class.java)
        .setData(data)
        .putExtra(NotificationClickReceiverActivity.NOTIFICATION_PAYLOAD_EXTRA, payload)
    extras?.let(notifyIntent::putExtras)
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    return PendingIntent.getActivity(
        context,
        requestCode,
        notifyIntent,
        flags
    )
}
