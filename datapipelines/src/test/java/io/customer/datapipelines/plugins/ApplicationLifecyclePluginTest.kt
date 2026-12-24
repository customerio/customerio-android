package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.IdentifyEvent
import com.segment.analytics.kotlin.core.TrackEvent
import com.segment.analytics.kotlin.core.emptyJsonObject
import com.segment.analytics.kotlin.core.platform.Plugin
import io.customer.commontest.config.TestConfig
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.stubs.FakeProcessStops
import io.customer.datapipelines.testutils.utils.decisionLines
import io.customer.datapipelines.util.BackgroundFlushScheduler
import io.customer.sdk.util.EventNames
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@OptIn(ExperimentalCoroutinesApi::class)
class ApplicationLifecyclePluginTest : JUnitTest() {
    private lateinit var plugin: ApplicationLifecyclePlugin
    private lateinit var mockAnalytics: Analytics

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfig)

        mockAnalytics = mockk(relaxed = true)
        plugin = ApplicationLifecyclePlugin()
        plugin.analytics = mockAnalytics
    }

    @Test
    fun type_verifyPluginTypeIsAfter() {
        plugin.type shouldBeEqualTo Plugin.Type.After
    }

    @Test
    fun track_givenApplicationBackgroundedEvent_expectAnalyticsFlushed() {
        val event = TrackEvent(
            event = EventNames.APPLICATION_BACKGROUNDED,
            properties = emptyJsonObject
        )

        val result = plugin.track(event)

        verify(exactly = 1) { mockAnalytics.flush() }
        result shouldBeEqualTo event
    }

    @ParameterizedTest
    @ValueSource(strings = ["Custom Event", "Application Foregrounded"])
    fun track_givenOtherEvent_expectAnalyticsNotFlushed(eventName: String) {
        val event = TrackEvent(
            event = eventName,
            properties = emptyJsonObject
        )

        val result = plugin.track(event)

        verify(exactly = 0) { mockAnalytics.flush() }
        result shouldBeEqualTo event
    }

    @Test
    fun track_givenMultipleBackgroundEvents_expectFlushCalledEachTime() {
        val event1 = TrackEvent(
            event = EventNames.APPLICATION_BACKGROUNDED,
            properties = emptyJsonObject
        )
        val event2 = TrackEvent(
            event = EventNames.APPLICATION_BACKGROUNDED,
            properties = emptyJsonObject
        )

        plugin.track(event1)
        plugin.track(event2)

        verify(exactly = 2) { mockAnalytics.flush() }
    }

    @Test
    fun track_givenApplicationBackgroundedAndLogTailOn_expectFlushDecisionLineBeforeTheFlush() {
        val event = TrackEvent(event = EventNames.APPLICATION_BACKGROUNDED, properties = emptyJsonObject)

        val lines = decisionLines(logTailOn = true) { onFlush ->
            every { mockAnalytics.flush() } answers { onFlush() }
            plugin.track(event)
        }

        lines shouldBeEqualTo listOf("SDK decision || ev=sdk.flush io=decision why=app_backgrounded", "flush")
    }

    @Test
    fun track_givenApplicationBackgroundedAndLogTailOff_expectNoDecisionLine() {
        val event = TrackEvent(event = EventNames.APPLICATION_BACKGROUNDED, properties = emptyJsonObject)

        val lines = decisionLines(logTailOn = false) { onFlush ->
            every { mockAnalytics.flush() } answers { onFlush() }
            plugin.track(event)
        }

        lines shouldBeEqualTo listOf("flush")
    }

    @Test
    fun track_givenOtherEventAndLogTailOn_expectNoDecisionLine() {
        val lines = decisionLines(logTailOn = true) {
            plugin.track(TrackEvent(event = "Custom Event", properties = emptyJsonObject))
        }

        lines shouldBeEqualTo emptyList()
    }

    // Lifecycle events off: the process lifecycle's stop is the trigger

    private val backgrounded = TrackEvent(event = EventNames.APPLICATION_BACKGROUNDED, properties = emptyJsonObject)

    private fun setupFlushOnProcessStop(): Pair<ApplicationLifecyclePlugin, FakeProcessStops> {
        every { mockAnalytics.enabled } returns true
        val processStops = FakeProcessStops()
        val plugin = ApplicationLifecyclePlugin(flushOnProcessStop = true, processStops = processStops)
        plugin.setup(mockAnalytics)
        return plugin to processStops
    }

    @Test
    fun processStop_givenFlushOnProcessStop_expectOneFlushPerBackground() {
        val (_, processStops) = setupFlushOnProcessStop()

        processStops.moveToBackground()
        verify(exactly = 1) { mockAnalytics.flush() }

        processStops.moveToBackground()
        verify(exactly = 2) { mockAnalytics.flush() }
    }

    @Test
    fun track_givenFlushOnProcessStopAndApplicationBackgrounded_expectNoSecondFlush() {
        val (plugin, processStops) = setupFlushOnProcessStop()

        // An app that tracks the event itself still gets a single flush for the background
        val result = plugin.track(backgrounded)
        processStops.moveToBackground()

        verify(exactly = 1) { mockAnalytics.flush() }
        result shouldBeEqualTo backgrounded
    }

    @Test
    fun setup_givenFlushOnApplicationBackgrounded_expectProcessLifecycleNotObserved() {
        val processStops = FakeProcessStops()
        val plugin = ApplicationLifecyclePlugin(flushOnProcessStop = false, processStops = processStops)

        plugin.setup(mockAnalytics)
        processStops.moveToBackground()

        processStops.observerCount shouldBeEqualTo 0
        verify(exactly = 0) { mockAnalytics.flush() }
    }

    @Test
    fun processStop_givenFlushOnProcessStopAndLogTailOn_expectFlushDecisionLineBeforeTheFlush() {
        val (_, processStops) = setupFlushOnProcessStop()

        val lines = decisionLines(logTailOn = true) { onFlush ->
            every { mockAnalytics.flush() } answers { onFlush() }
            processStops.moveToBackground()
        }

        lines shouldBeEqualTo listOf("SDK decision || ev=sdk.flush io=decision why=app_backgrounded", "flush")
    }

    @Test
    fun processStop_givenAnalyticsDisabled_expectNoFlush() {
        val (_, processStops) = setupFlushOnProcessStop()
        every { mockAnalytics.enabled } returns false

        processStops.moveToBackground()

        verify(exactly = 0) { mockAnalytics.flush() }
    }

    @Test
    fun shutdown_givenFlushOnProcessStop_expectProcessLifecycleNoLongerObserved() {
        val (plugin, processStops) = setupFlushOnProcessStop()

        plugin.shutdown()
        processStops.moveToBackground()

        processStops.observerCount shouldBeEqualTo 0
        verify(exactly = 0) { mockAnalytics.flush() }
    }

    // Android 15+: a job sends what the flush could not

    private val scheduler: BackgroundFlushScheduler = mockk(relaxed = true)

    private fun setupWithScheduler(
        flushOnProcessStop: Boolean = false,
        isAppInForeground: Boolean = false
    ): Pair<ApplicationLifecyclePlugin, FakeProcessStops> {
        every { mockAnalytics.enabled } returns true
        every { mockAnalytics.analyticsScope } returns delegate.testScope
        every { mockAnalytics.analyticsDispatcher } returns testDispatcher
        val processStops = FakeProcessStops()
        val plugin = ApplicationLifecyclePlugin(flushOnProcessStop, processStops, scheduler) { isAppInForeground }
        plugin.setup(mockAnalytics)
        return plugin to processStops
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun processStop_givenScheduler_expectOneJobAndOneFlushPerBackground(flushOnProcessStop: Boolean) {
        val (plugin, processStops) = setupWithScheduler(flushOnProcessStop)

        if (!flushOnProcessStop) plugin.track(backgrounded)
        processStops.moveToBackground()

        verify(exactly = 1) { scheduler.scheduleOnAppLeft() }
        verify(exactly = 1) { mockAnalytics.flush() }
        verify(exactly = 0) { scheduler.scheduleForEventWithNoScreen() }
    }

    @Test
    fun processStop_givenScheduler_expectJobScheduledOffTheCallingThread() {
        val (_, processStops) = setupWithScheduler()
        val analyticsDispatcher = StandardTestDispatcher(delegate.testScope.testScheduler)
        every { mockAnalytics.analyticsDispatcher } returns analyticsDispatcher

        processStops.moveToBackground()
        verify(exactly = 0) { scheduler.scheduleOnAppLeft() }

        analyticsDispatcher.scheduler.runCurrent()
        verify(exactly = 1) { scheduler.scheduleOnAppLeft() }
    }

    @Test
    fun processStop_givenSchedulerAndAnalyticsDisabled_expectNoJob() {
        val (_, processStops) = setupWithScheduler()
        every { mockAnalytics.enabled } returns false

        processStops.moveToBackground()

        verify(exactly = 0) { scheduler.scheduleOnAppLeft() }
    }

    @Test
    fun track_givenNoScreen_expectJobForTheEvent() {
        val (plugin, _) = setupWithScheduler(isAppInForeground = false)

        plugin.track(TrackEvent(event = "Custom Event", properties = emptyJsonObject))

        verify(exactly = 1) { scheduler.scheduleForEventWithNoScreen() }
    }

    @Test
    fun track_givenNoScreenAndDeviceUpdate_expectNoJob() {
        val (plugin, _) = setupWithScheduler(isAppInForeground = false)

        plugin.track(TrackEvent(event = EventNames.DEVICE_UPDATE, properties = emptyJsonObject))

        verify(exactly = 0) { scheduler.scheduleForEventWithNoScreen() }
    }

    @Test
    fun identify_givenNoScreen_expectNoJob() {
        val (plugin, _) = setupWithScheduler(isAppInForeground = false)

        plugin.identify(IdentifyEvent(userId = "user", traits = emptyJsonObject))

        verify(exactly = 0) { scheduler.scheduleForEventWithNoScreen() }
    }

    @Test
    fun track_givenAppInForeground_expectNoJob() {
        val (plugin, _) = setupWithScheduler(isAppInForeground = true)

        plugin.track(TrackEvent(event = "Custom Event", properties = emptyJsonObject))

        verify(exactly = 0) { scheduler.scheduleForEventWithNoScreen() }
    }
}
