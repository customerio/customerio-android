package io.customer.scenariotests

import android.app.Application
import android.os.Looper
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import org.robolectric.Shadows.shadowOf

/**
 * The suite's one run mode, for one run (a fresh install and its relaunches). The SDK's own code runs
 * as in an app: its dispatchers (its DI seam for threads) are the live `IO` and `Default`, only
 * counted ([CountingDispatcher]) so time passing can wait for them, and `Main` on Robolectric's main
 * looper. What surrounds the SDK stays under the runner's control: the OS's WorkManager comes from
 * the androidx test helper and runs its workers on one test scheduler, and Segment runs on [segment]'s
 * threads. The scheduler and WorkManager belong to the OS: set up once ([installOs]) and kept across
 * relaunches, queued work included, as a device keeps them. Each process gets the dispatchers seam
 * again ([installDispatchers]), since the SDK's reset clears it.
 */
internal class RunMode(
    private val application: Application,
    private val segment: SegmentThreads,
    private val dispatcher: TestDispatcher = StandardTestDispatcher(),
    /**
     * Geofence only: the replay clock's elapsed realtime. With it, a job's initial delay is met
     * once that clock passes the delay, counted from when the job was first seen enqueued; without it
     * (data pipelines) delays are never met, as before.
     */
    private val delayClock: (() -> Long)? = null
) {
    private val released = mutableSetOf<UUID>()
    private val delayDue = mutableMapOf<UUID, Long>()
    private val inFlight = InFlight()

    // Threads that once never went idle (a hung disk, say): later steps don't wait on them again, as
    // each wait would cost the step the full timeout and the run its scenario timeout before it writes a row
    private var sdkHung = false
    private var segmentHung = false

    /** Once per install: WorkManager, its workers on [dispatcher]. */
    fun installOs() {
        WorkManagerTestInitHelper.closeWorkDatabase()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            application,
            Configuration.Builder()
                .setExecutor(SynchronousExecutor())
                .setWorkerCoroutineContext(dispatcher)
                .build()
        )
    }

    /** In each process, before the SDK is built: the SDK's live dispatchers, counted. */
    fun installDispatchers() {
        SDKComponent.overrideDependency<DispatchersProvider>(LiveDispatchers(inFlight))
    }

    /**
     * Time passes: Segment's held work runs; waits until the SDK's threads and Segment's have no task,
     * runs the scheduler until idle, idles the main looper, and lets the OS run the work WorkManager
     * holds (its constraints met, once each), until none of them has anything left in two rounds in a
     * row (work started right after a quiet round is caught by the next). False when they never
     * settle, which the run reports. The SDK's threads or Segment's that never went idle once aren't
     * waited on in later steps ([sdkHung], [segmentHung]).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun timePasses(): Boolean {
        val mainLooper = shadowOf(Looper.getMainLooper())
        segment.release()
        var quietRounds = 0
        repeat(MAX_ROUNDS) {
            if (!sdkHung && !inFlight.awaitIdle(IDLE_TIMEOUT_MS)) {
                sdkHung = true
                return unsettled()
            }
            if (!segmentHung && !segment.awaitIdle(IDLE_TIMEOUT_MS)) {
                segmentHung = true
                return unsettled()
            }
            dispatcher.scheduler.advanceUntilIdle()
            // The scheduler is idle now; done unless the looper or the OS has work that may schedule more
            if (!mainLooper.isIdle) {
                mainLooper.idle()
                quietRounds = 0
            } else if ((!sdkHung && !inFlight.isIdle) || (!segmentHung && !segment.isIdle)) {
                // The SDK's threads or Segment's were given work meanwhile: wait for it on the next round
                quietRounds = 0
            } else if (runScheduledWork()) {
                quietRounds = 0
            } else if (++quietRounds == QUIET_ROUNDS) {
                return true
            }
        }
        return unsettled()
    }

    /** Time didn't settle: what was still busy goes to the run's log (stdout), for a look by hand. */
    private fun unsettled(): Boolean {
        println("time never settled: SDK threads idle=${inFlight.isIdle}, Segment idle=${segment.isIdle}, main looper idle=${shadowOf(Looper.getMainLooper()).isIdle}")
        Thread.getAllStackTraces()
            .filterKeys { it.name.startsWith("segment-") || it.name.startsWith("DefaultDispatcher") }
            .forEach { (thread, stack) -> println("${thread.name} ${thread.state}\n" + stack.take(STACK_DEPTH).joinToString("\n") { "    at $it" }) }
        return false
    }

    /**
     * Whether the device has a network connection (`os.network`). Without one the OS releases no
     * work: the runner doesn't tell constraints apart, and the SDK's delivery receipts need a
     * connection. Work released earlier has already run.
     */
    var networkConnected = true

    /** The OS runs the work it was asked to: every enqueued request not yet released gets its constraints met. */
    private fun runScheduledWork(): Boolean {
        if (!networkConnected) return false
        val driver = WorkManagerTestInitHelper.getTestDriver(application) ?: return false
        val enqueued = WorkManager.getInstance(application).getWorkInfos(WorkQuery.fromStates(WorkInfo.State.ENQUEUED)).get()
        val waiting = enqueued.filter { released.add(it.id) }
        waiting.forEach { driver.setAllConstraintsMet(it.id) }
        val clock = delayClock ?: return waiting.isNotEmpty()
        val now = clock()
        val enqueuedIds = enqueued.mapTo(mutableSetOf()) { it.id }
        delayDue.keys.retainAll(enqueuedIds)
        enqueued.filter { it.initialDelayMillis > 0 }.forEach { delayDue.getOrPut(it.id) { now + it.initialDelayMillis } }
        val met = delayDue.filterValues { it <= now }.keys.toList()
        met.forEach { id ->
            driver.setInitialDelayMet(id)
            // Met once: a job still enqueued after this waits on something else
            delayDue[id] = Long.MAX_VALUE
        }
        return waiting.isNotEmpty() || met.isNotEmpty()
    }

    /** Geofence only: whether a job's initial delay comes due by [nowMs] on the replay clock, so an otherwise idle step must settle. */
    fun delayDueBy(nowMs: Long): Boolean = delayDue.values.any { it <= nowMs }

    /** Geofence only: the earliest replay-clock moment a job's initial delay comes due, of those not met yet; null when none waits. */
    fun nextDelayDue(): Long? = delayDue.values.filter { it != Long.MAX_VALUE }.minOrNull()

    private companion object {
        const val MAX_ROUNDS = 1_000
        const val IDLE_TIMEOUT_MS = 10_000L
        const val STACK_DEPTH = 25
        const val QUIET_ROUNDS = 2
    }
}

private class LiveDispatchers(inFlight: InFlight) : DispatchersProvider {
    override val background: CoroutineDispatcher = CountingDispatcher(Dispatchers.IO, inFlight)
    override val main: CoroutineDispatcher = Dispatchers.Main
    override val default: CoroutineDispatcher = CountingDispatcher(Dispatchers.Default, inFlight)
}

/**
 * A live dispatcher, counted: each task it's given is in flight from dispatch until it returns. A
 * coroutine suspended in a collect isn't a task, so the SDK's long-lived collectors don't keep it busy.
 */
private class CountingDispatcher(private val delegate: CoroutineDispatcher, private val inFlight: InFlight) : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        inFlight.started()
        try {
            delegate.dispatch(context) {
                try {
                    block.run()
                } finally {
                    inFlight.finished()
                }
            }
        } catch (error: Throwable) {
            inFlight.finished()
            throw error
        }
    }
}

/** Tasks given to the SDK's live dispatchers and not yet finished. */
private class InFlight {
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var count = 0

    val isIdle: Boolean get() = lock.withLock { count == 0 }

    fun started() = lock.withLock { count++ }

    fun finished() = lock.withLock {
        count--
        if (count == 0) idle.signalAll()
    }

    /** False when tasks were still running after [timeoutMs]. */
    fun awaitIdle(timeoutMs: Long): Boolean = lock.withLock {
        var nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (count > 0) {
            if (nanos <= 0) return false
            nanos = idle.awaitNanos(nanos)
        }
        true
    }
}
