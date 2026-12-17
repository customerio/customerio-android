package io.customer.scenariotests

import com.segment.analytics.kotlin.core.CoroutineConfiguration
import com.segment.analytics.kotlin.core.UserInfo
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import sovran.kotlin.Store

/**
 * Segment's threads, under the runner's control (one per run, kept across relaunches). The work each
 * Segment instance starts runs on one thread per dispatcher (analytics, network, file), in the order
 * it was started. While a step's inputs are fed ([hold]), that work waits, as Segment lags behind
 * calls an app makes back to back; time passing lets it run ([release]) and waits until it has
 * ([awaitIdle]). So Segment has applied every call by the next step, and a relaunch never cuts off
 * work it still had.
 */
internal class SegmentThreads {
    private val lock = ReentrantLock()
    private val idle = lock.newCondition()
    private var held = false
    private val waiting = ArrayDeque<Pair<ExecutorService, Runnable>>()

    /** Work started and not finished, held or running. */
    private var count = 0

    private val analytics = thread("analytics")
    private val network = thread("network")
    private val file = thread("file")

    val isIdle: Boolean get() = lock.withLock { count == 0 }

    /** How many Segment instances the SDK built on these threads: 0 means the hook was never used. */
    @Volatile
    var instancesBuilt = 0
        private set

    /** The store of the Segment instance built last, which holds the user Segment has applied. */
    @Volatile
    private var lastStore: Store? = null

    /** The user id in the latest Segment instance's store, or null when it has none (or no instance). */
    fun storedUserId(): String? = lastStore?.let { store -> runBlocking { store.currentState(UserInfo::class)?.userId } }

    /** For each Segment instance the SDK builds: its scope, and dispatchers on these threads. */
    fun coroutineConfiguration(): CoroutineConfiguration = object : CoroutineConfiguration {
        override val store = Store().also {
            lastStore = it
            instancesBuilt++
        }
        override val analyticsScope = CoroutineScope(
            SupervisorJob() + CoroutineExceptionHandler { _, error -> System.err.println("Segment coroutine failed: $error") }
        )
        override val analyticsDispatcher: CoroutineDispatcher = Held(analytics)
        override val networkIODispatcher: CoroutineDispatcher = Held(network)
        override val fileIODispatcher: CoroutineDispatcher = Held(file)
    }

    /** A step's inputs are about to be fed: Segment's work waits until [release]. */
    fun hold() = lock.withLock { held = true }

    /** Segment's work runs, held work first, in the order it was started. */
    fun release() = lock.withLock {
        held = false
        while (waiting.isNotEmpty()) {
            val (executor, task) = waiting.removeFirst()
            executor.execute(task)
        }
    }

    /** False when work was still running after [timeoutMs]. */
    fun awaitIdle(timeoutMs: Long): Boolean = lock.withLock {
        var nanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (count > 0) {
            if (nanos <= 0) return false
            nanos = idle.awaitNanos(nanos)
        }
        true
    }

    private fun finished() = lock.withLock {
        count--
        if (count == 0) idle.signalAll()
    }

    private inner class Held(private val executor: ExecutorService) : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val task = Runnable {
                try {
                    block.run()
                } finally {
                    finished()
                }
            }
            // Under the lock, so work started while held work is being released queues behind it
            lock.withLock {
                count++
                if (held) waiting.addLast(executor to task) else executor.execute(task)
            }
        }
    }

    private fun thread(name: String): ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "segment-$name").apply { isDaemon = true }
    }
}
