package io.customer.messaginginapp.reservedactions

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference

/**
 * The app's resumed activity, the SDK's own modal activity included. The push primer skip rule needs one
 * to read the system's rationale flag, which tells "denied once" from "denied for good". The host activity
 * tracker leaves the modal activity out, so it has nothing to offer while a modal loads.
 *
 * Registered at module startup: it only sees resumes that happen after it registers.
 */
internal class ResumedActivityTracker : Application.ActivityLifecycleCallbacks {
    @Volatile
    private var resumed: WeakReference<Activity>? = null

    val resumedActivity: Activity?
        get() = resumed?.get()?.takeUnless { it.isFinishing || it.isDestroyed }

    fun register(application: Application) {
        application.registerActivityLifecycleCallbacks(this)
    }

    /**
     * Records [activity] as resumed when the tracker registered after that activity resumed, as with a
     * React Native or Flutter host that starts the SDK late. A resumed activity the tracker already knows
     * wins. Same guard as the host activity tracker's seed. Call on the main thread.
     */
    fun seed(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (activity is LifecycleOwner && !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        if (resumedActivity != null) return
        resumed = WeakReference(activity)
    }

    /** A one-shot block for the next resume, see [runOnNextResume]. */
    private val nextResume = AtomicReference<(() -> Unit)?>(null)

    /**
     * Runs [block] once, on the main thread, when the next activity resumes. Only the latest block waits: one
     * queue pass covers every message held back. It never runs at once, even when an activity is resumed now.
     */
    fun runOnNextResume(block: () -> Unit) {
        nextResume.set(block)
    }

    override fun onActivityResumed(activity: Activity) {
        resumed = WeakReference(activity)
        nextResume.getAndSet(null)?.invoke()
    }

    override fun onActivityPaused(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (resumed?.get() === activity) resumed = null
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
