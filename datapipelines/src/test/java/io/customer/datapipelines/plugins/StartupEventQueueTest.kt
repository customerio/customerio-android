package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.System
import com.segment.analytics.kotlin.core.TrackEvent
import com.segment.analytics.kotlin.core.emptyJsonObject
import com.segment.analytics.kotlin.core.utilities.getString
import com.segment.analytics.kotlin.core.utilities.putInContext
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.stubs.TestCoroutineConfiguration
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.createTestAnalyticsInstance
import io.customer.datapipelines.testutils.utils.trackEvents
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.amshove.kluent.shouldBeEmpty
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StartupEventQueueTest : JUnitTest() {
    // Segment's settings request waits here until a test lets it return
    private val network = StandardTestDispatcher()
    private val output = OutputReaderPlugin()
    private val sentEvents get() = output.trackEvents.map { it.event }

    private fun startAnalytics(dispatcher: TestDispatcher = UnconfinedTestDispatcher(network.scheduler)): Analytics = createTestAnalyticsInstance(
        moduleConfig = sdkInstance.moduleConfig,
        testCoroutineConfiguration = TestCoroutineConfiguration(dispatcher, networkIODispatcher = network)
    ).apply { add(output) }

    private fun settingsReturn() = network.scheduler.runCurrent()

    private fun Analytics.setRunning(running: Boolean) = analyticsScope.launch(analyticsDispatcher) {
        store.dispatch(System.ToggleRunningAction(running), System::class)
    }

    @Test
    fun track_givenSettingsPending_expectEventsSentOnceInOrderWithTheirEnrichmentWhenTheyReturn() {
        val analytics = startAnalytics()
        val names = listOf("a", "b", "c")
        names.forEach { name -> analytics.track(name) { it?.putInContext("held", name) } }
        sentEvents.shouldBeEmpty()

        settingsReturn()

        sentEvents shouldBeEqualTo names
        output.trackEvents.map { it.context.getString("held") } shouldBeEqualTo names
    }

    @Test
    fun track_givenPausedAgainAfterSettingsReturned_expectEveryEventSentOnce() {
        val analytics = startAnalytics()
        analytics.track("held")
        settingsReturn()

        // A late notice from start-up, or the settings check of a later open
        analytics.setRunning(false)
        analytics.track("event")
        analytics.setRunning(true)

        sentEvents shouldBeEqualTo listOf("held", "event")
    }

    @Test
    fun track_givenAnotherChangeOverwritesTheRunningState_expectEventSent() {
        val dispatcher = StandardTestDispatcher(network.scheduler)
        val analytics = startAnalytics(dispatcher)
        settingsReturn()
        // Start over with a new queue, paused as during start-up
        analytics.setRunning(false)
        dispatcher.scheduler.runCurrent()
        analytics.remove(checkNotNull(analytics.find(StartupEventQueue::class)))
        analytics.add(StartupEventQueue())
        dispatcher.scheduler.runCurrent()

        // Both read the paused state first, and the second one writes it back
        analytics.setRunning(true)
        analytics.analyticsScope.launch(dispatcher) { analytics.store.dispatch(System.AddInitializedPlugins(setOf(1)), System::class) }
        dispatcher.scheduler.runCurrent()
        analytics.track("event")
        dispatcher.scheduler.runCurrent()

        sentEvents shouldBeEqualTo listOf("event")
    }

    @Test
    fun execute_givenSettingsReturnedBeforeTheQueueSubscribed_expectEventLetThrough() {
        val analytics = startAnalytics()
        settingsReturn()

        // No notice follows, so the queue has to look at the state it starts from
        val queue = StartupEventQueue().apply { setup(analytics) }

        val event = TrackEvent(emptyJsonObject, "event")
        queue.execute(event) shouldBeEqualTo event
    }

    @Test
    fun track_givenMoreEventsThanLimitWhileSettingsPending_expectOldestDropped() {
        val analytics = startAnalytics()
        repeat(1001) { analytics.track("$it") }

        settingsReturn()

        sentEvents shouldBeEqualTo (1..1000).map { "$it" }
    }
}
