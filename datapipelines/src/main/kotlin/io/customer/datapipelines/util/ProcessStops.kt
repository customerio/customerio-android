package io.customer.datapipelines.util

import android.os.Handler
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean

/** Tells when the app process moves to the background. */
internal interface ProcessStops {
    /**
     * Calls [onStop] on the main thread each time the app process moves to the background, until the
     * returned handle is closed. Both can be called from any thread.
     */
    fun observe(onStop: () -> Unit): AutoCloseable
}

/**
 * [ProcessStops] backed by [ProcessLifecycleOwner]'s `ON_STOP`: the process lifecycle reports it once
 * the last started Activity has stopped (after a short delay, so a configuration change doesn't
 * count), and not again until an Activity starts. Adding an observer replays only the states the
 * process has reached (created, started), never a stop. The observer is added and removed on the main
 * thread, as the lifecycle requires.
 */
internal class ProcessLifecycleStops(
    private val processLifecycleOwnerProvider: () -> LifecycleOwner = { ProcessLifecycleOwner.get() }
) : ProcessStops {

    override fun observe(onStop: () -> Unit): AutoCloseable {
        val closed = AtomicBoolean(false)
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !closed.get()) onStop()
        }
        runOnMain {
            // Closed before this ran: never added
            if (!closed.get()) processLifecycleOwnerProvider().lifecycle.addObserver(observer)
        }
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                runOnMain { processLifecycleOwnerProvider().lifecycle.removeObserver(observer) }
            }
        }
    }

    // Posted work runs in order, so a removal posted after an add runs after it
    private fun runOnMain(block: () -> Unit) {
        val mainLooper = Looper.getMainLooper()
        if (Looper.myLooper() == mainLooper) block() else Handler(mainLooper).post(block)
    }
}
