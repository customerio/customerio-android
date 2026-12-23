package io.customer.messaginginapp.reservedactions

import android.app.Activity
import android.app.Application
import android.os.Bundle
import io.customer.messaginginapp.gist.presentation.GistModalActivity
import io.customer.sdk.core.util.Logger
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Holds modal display while a reserved action has sent the user to another screen: the system prompt or
 * the notification settings. Closing the message processes the queue at once, and the next modal would
 * otherwise open on top of that screen, hiding the prompt or covering Settings.
 *
 * The hold ends when an app activity other than the SDK's own screens resumes, which is when the user is
 * back in the app. [onRelease] then passes the queue again for the messages held back.
 */
internal class ModalDisplayHold(
    private val application: Application,
    private val logger: Logger,
    private val onRelease: () -> Unit
) {
    private val held = AtomicBoolean(false)

    /** Whether modals are held now. */
    val isHeld: Boolean
        get() = held.get()

    /** Holds modals until the user is back in the app. A hold already in place is kept. */
    fun holdUntilHostResumes() {
        if (!held.compareAndSet(false, true)) return
        logger.debug("Holding in-app modals until the app is back in the foreground", RESERVED_ACTION_LOG_TAG)
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (activity is GistModalActivity || activity is PushPermissionRequestActivity) return
                application.unregisterActivityLifecycleCallbacks(this)
                held.set(false)
                logger.debug("The app is back in the foreground, showing held in-app modals", RESERVED_ACTION_LOG_TAG)
                onRelease()
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }
}
