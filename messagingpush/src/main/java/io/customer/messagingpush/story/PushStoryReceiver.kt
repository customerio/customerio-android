package io.customer.messagingpush.story

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.customer.messagingpush.di.pushStoryNotifier
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.di.setupAndroidComponent

/** Receives a story's arrow taps and its dismissal. Only the SDK's own PendingIntents reach it. */
internal class PushStoryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        SDKComponent.setupAndroidComponent(context = context)
        val notificationId = intent.getIntExtra(PushStoryNotifier.EXTRA_NOTIFICATION_ID, 0)
        // Null when onReceive is called directly rather than by the framework.
        val pendingResult: PendingResult? = goAsync()
        val onDone = { pendingResult?.finish() ?: Unit }
        when (intent.action) {
            PushStoryNotifier.ACTION_MOVE ->
                SDKComponent.pushStoryNotifier.move(notificationId, intent.getIntExtra(PushStoryNotifier.EXTRA_STEP, 0), onDone)
            PushStoryNotifier.ACTION_DISMISS -> SDKComponent.pushStoryNotifier.close(notificationId, onDone)
        }
    }
}
