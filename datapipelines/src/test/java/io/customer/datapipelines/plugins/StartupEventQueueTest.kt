package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.HTTPClient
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
import io.mockk.every
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.amshove.kluent.shouldBeEmpty
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StartupEventQueueTest : JUnitTest() {
    // Segment's settings request waits here until a test lets it return
    private val settingsRequest = object : CoroutineDispatcher() {
        val waiting = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = waiting.addLast(block)
    }
    private val dispatcher = UnconfinedTestDispatcher()
    private val output = OutputReaderPlugin()
    private val sentEvents get() = output.trackEvents.map { it.event }

    private fun startAnalytics(): Analytics = createTestAnalyticsInstance(
        moduleConfig = sdkInstance.moduleConfig,
        testCoroutineConfiguration = TestCoroutineConfiguration(dispatcher, networkIODispatcher = settingsRequest)
    ).apply { add(output) }

    private fun settingsReturn() {
        while (settingsRequest.waiting.isNotEmpty()) settingsRequest.waiting.removeFirst().run()
    }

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
    fun track_givenSettingsRequestFails_expectHeldEventSent() {
        every { anyConstructed<HTTPClient>().settings(any()) } throws IOException("offline")
        val analytics = startAnalytics()
        analytics.track("held")
        sentEvents.shouldBeEmpty()

        settingsReturn()

        sentEvents shouldBeEqualTo listOf("held")
    }

    @Test
    fun track_givenPausedAgainAfterSettingsReturned_expectEveryEventSentOnce() {
        val analytics = startAnalytics()
        analytics.track("held")
        settingsReturn()

        // A late notice or an overwrite from start-up, or the settings check of a later open
        analytics.setRunning(false)
        analytics.track("event")
        sentEvents shouldBeEqualTo listOf("held", "event")

        analytics.setRunning(true)
        sentEvents shouldBeEqualTo listOf("held", "event")
    }

    @Test
    fun execute_givenStoreLeftPausedBeforeTheQueueSubscribed_expectEventLetThrough() {
        val analytics = startAnalytics()
        settingsReturn()
        // Where an overwrite leaves the store. No other notice follows
        analytics.setRunning(false)

        val queue = StartupEventQueue().apply { setup(analytics) }

        val event = TrackEvent(emptyJsonObject, "event")
        queue.execute(event) shouldBeEqualTo event
    }

    @Test
    fun track_givenNoSettingsFor30Seconds_expectHeldEventSent() {
        val analytics = startAnalytics()
        analytics.track("held")

        dispatcher.scheduler.advanceTimeBy(29_000)
        sentEvents.shouldBeEmpty()

        // Segment stops waiting then
        dispatcher.scheduler.advanceTimeBy(2_000)
        sentEvents shouldBeEqualTo listOf("held")
    }

    @Test
    fun track_givenMoreEventsThanLimitWhileSettingsPending_expectOldestDropped() {
        val analytics = startAnalytics()
        repeat(1001) { analytics.track("$it") }

        settingsReturn()

        sentEvents shouldBeEqualTo (1..1000).map { "$it" }
    }
}
