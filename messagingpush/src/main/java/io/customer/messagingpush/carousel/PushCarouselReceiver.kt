package io.customer.messagingpush.carousel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.customer.messagingpush.di.pushCarouselNotifier
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.di.setupAndroidComponent

/** Receives a carousel's arrow taps and its dismissal. Only the SDK's own PendingIntents reach it. */
internal class PushCarouselReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        SDKComponent.setupAndroidComponent(context = context)
        val notificationId = intent.getIntExtra(PushCarouselNotifier.EXTRA_NOTIFICATION_ID, 0)
        // Null when onReceive is called directly rather than by the framework.
        val pendingResult: PendingResult? = goAsync()
        val onDone = { pendingResult?.finish() ?: Unit }
        when (intent.action) {
            PushCarouselNotifier.ACTION_MOVE ->
                SDKComponent.pushCarouselNotifier.move(notificationId, intent.getIntExtra(PushCarouselNotifier.EXTRA_STEP, 0), onDone)
            PushCarouselNotifier.ACTION_DISMISS -> SDKComponent.pushCarouselNotifier.close(notificationId, onDone)
        }
    }
}
