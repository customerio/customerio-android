package io.customer.scenariotests

import io.customer.sdk.core.util.Clock
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The clock the SDK reads (`SDKComponent.clock`), as the runner gives it to each process: the
 * device's clocks plus the time the scenario's `os.time_passes` inputs added. Until one does, it reads
 * exactly what the SDK's own clock reads: Robolectric's `SystemClock.elapsedRealtime()` (which moves
 * when the runner idles the main looper) and `System.currentTimeMillis()`. Nothing else is moved:
 * Segment's timers, the OS's scheduler, WorkManager and Robolectric's looper clocks don't see the added
 * time, so a scenario can jump past the SDK's upload backoff without waking Segment's own flush policies.
 * One per run, kept across relaunches: the time that passed doesn't come back when the app restarts.
 */
internal class ReplayClock : Clock {
    private val addedMillis = AtomicLong(0)

    fun advance(seconds: Int) {
        addedMillis.addAndGet(TimeUnit.SECONDS.toMillis(seconds.toLong()))
    }

    override fun currentTimeMillis(): Long = System.currentTimeMillis() + addedMillis.get()
    override fun currentTimeSeconds(): Long = TimeUnit.MILLISECONDS.toSeconds(currentTimeMillis())
    override fun elapsedRealtime(): Long = android.os.SystemClock.elapsedRealtime() + addedMillis.get()
}
