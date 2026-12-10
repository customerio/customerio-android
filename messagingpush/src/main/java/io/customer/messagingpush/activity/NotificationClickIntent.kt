package io.customer.messagingpush.activity

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload

/**
 * The content intent of a notification the SDK renders, for both regular and live notifications.
 * A tap opens [NotificationClickReceiverActivity] with [payload].
 */
internal fun createIntentForNotificationClick(
    context: Context,
    requestCode: Int,
    payload: CustomerIOParsedPushPayload
): PendingIntent {
    val notifyIntent = Intent(context, NotificationClickReceiverActivity::class.java)
    notifyIntent.putExtra(NotificationClickReceiverActivity.NOTIFICATION_PAYLOAD_EXTRA, payload)
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    return PendingIntent.getActivity(
        context,
        requestCode,
        notifyIntent,
        flags
    )
}
