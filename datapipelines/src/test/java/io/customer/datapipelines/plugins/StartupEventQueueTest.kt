package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.System
import com.segment.analytics.kotlin.core.TrackEvent
import com.segment.analytics.kotlin.core.emptyJsonObject
import com.segment.analytics.kotlin.core.utilities.getString
import com.segment.analytics.kotlin.core.utilities.putInContext
import io.customer.commontest.config.TestConfig
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.TestRunPlugin
import io.customer.datapipelines.testutils.utils.createAnalyticsConfig
import io.customer.datapipelines.testutils.utils.trackEvents
import io.mockk.coEvery
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.amshove.kluent.shouldBeEmpty
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeTrue
import org.junit.jupiter.api.Test
import sovran.kotlin.Store

class StartupEventQueueTest : JUnitTest() {
    private val output = OutputReaderPlugin()
    private val sentEvents get() = output.trackEvents.map { it.event }

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfig)
        analytics.add(output)
    }

    @Test
    fun track_givenPausedNoticeArrivesAfterSettingsLoaded_expectEventSent() {
        setRunning(true)
        deliverNotice(running = false)

        sdkInstance.track("event")

        sentEvents shouldBeEqualTo listOf("event")
    }

    @Test
    fun track_givenSettingsLoadWhileEarlierNoticeIsReadingState_expectEventSent() {
        val running = runBlocking { checkNotNull(analytics.store.currentState(System::class)) }.copy(running = true)
        val slowRead = CompletableDeferred<Unit>()
        coEvery { analytics.store.currentState(System::class) } coAnswers {
            slowRead.await()
            running.copy(running = false)
        } coAndThen { running }
        setRunning(false)
        setRunning(true)
        slowRead.complete(Unit)

        sdkInstance.track("event")

        sentEvents shouldBeEqualTo listOf("event")
    }

    // An event is only at risk in the instant between seeing that settings are pending and being held. So each round
    // offers events until one is let through, which crosses that instant, and none may be left behind.
    @Test
    fun execute_givenSettingsLoadOnAnotherThread_expectNoEventLeftBehind() {
        // Segment's own threads, not the test dispatcher
        val analytics = Analytics(createAnalyticsConfig(sdkInstance.moduleConfig, application = "Test")).apply { replaceStartupQueue() }
        val queue = checkNotNull(analytics.find(StartupEventQueue::class))
        val sentCount = AtomicInteger()
        analytics.add(TestRunPlugin { sentCount.incrementAndGet() })
        fun offerEvent() = queue.execute(TrackEvent(emptyJsonObject, "event"))

        try {
            // Start-up is over, so only the rounds pause and resume from here
            await { runBlocking { analytics.store.currentState(System::class) }?.running == true }
            repeat(50) {
                sentCount.set(0)
                runBlocking { analytics.store.dispatch(System.ToggleRunningAction(false), System::class) }
                await { offerEvent() == null }
                var heldCount = 1
                val settings = thread { runBlocking { analytics.store.dispatch(System.ToggleRunningAction(true), System::class) } }
                while (heldCount < 900 && offerEvent() == null) heldCount++
                settings.join()

                await { sentCount.get() == heldCount }
            }
        } finally {
            analytics.shutdown()
        }
    }

    @Test
    fun track_givenSettingsPending_expectEventsSentOnceInOrderWithTheirEnrichment() {
        // Settings are pending at start-up, and again when they're checked on a later open
        listOf(listOf("a", "b", "c"), listOf("d", "e")).forEach { names ->
            output.reset()
            setRunning(false)
            names.forEach { name -> analytics.track(name) { it?.putInContext("held", name) } }
            sentEvents.shouldBeEmpty()

            setRunning(true)

            sentEvents shouldBeEqualTo names
            output.trackEvents.map { it.context.getString("held") } shouldBeEqualTo names
        }
    }

    @Test
    fun track_givenMoreEventsThanLimitWhileSettingsPending_expectOldestDropped() {
        setRunning(false)
        repeat(1001) { sdkInstance.track("$it") }

        setRunning(true)

        sentEvents shouldBeEqualTo (1..1000).map { "$it" }
    }

    // Other tests rely on this: with the replay on Dispatchers.Default they'd miss held events now and then (MBL-2992)
    @Test
    fun track_givenDefaultDispatcherBusy_expectHeldEventSent() {
        setRunning(false)
        sdkInstance.track("event")

        whileDefaultDispatcherBusy {
            setRunning(true)

            sentEvents shouldBeEqualTo listOf("event")
        }
    }

    private fun await(condition: () -> Boolean) = runBlocking {
        withTimeout(10_000) { while (!condition()) yield() }
    }

    private fun setRunning(running: Boolean) = runBlocking {
        analytics.store.dispatch(System.ToggleRunningAction(running), System::class)
    }

    // Hands every subscriber a notice with an older state than the store has now, as a late one would
    private fun deliverNotice(running: Boolean) = runBlocking {
        val state = checkNotNull(analytics.store.currentState(System::class)).copy(running = running)
        val subscriptions = analytics.store.read<List<Any>>("subscriptions", Store::class.java)
        subscriptions.filter { it.read<Any>("key") == System::class }.forEach { it.read<suspend (System) -> Unit>("handler")(state) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> Any.read(field: String, type: Class<*> = javaClass): T =
        type.getDeclaredField(field).apply { isAccessible = true }.get(this) as T

    // Blocks every Dispatchers.Default worker until block returns, so nothing can run there in between
    private fun whileDefaultDispatcherBusy(block: () -> Unit) {
        val workers = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val started = CountDownLatch(workers)
        val release = CountDownLatch(1)
        val jobs = List(workers) {
            CoroutineScope(Dispatchers.Default).launch {
                started.countDown()
                release.await()
            }
        }
        try {
            started.await(10, TimeUnit.SECONDS).shouldBeTrue()
            block()
        } finally {
            release.countDown()
            runBlocking { jobs.joinAll() }
        }
    }
}
