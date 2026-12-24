package io.customer.datapipelines.plugins

import android.app.Activity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.platform.EventPlugin
import com.segment.analytics.kotlin.core.platform.Plugin
import io.customer.commontest.config.TestConfig
import io.customer.datapipelines.di.backgroundFlushScheduler
import io.customer.datapipelines.testutils.core.IntegrationTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.utils.decisionLines
import io.customer.datapipelines.testutils.utils.givenProcessWithNoScreen
import io.customer.datapipelines.testutils.utils.setRunning
import io.customer.datapipelines.util.BackgroundFlushScheduler
import io.customer.datapipelines.util.ProcessLifecycleStops
import io.customer.datapipelines.util.ProcessStops
import io.customer.sdk.CustomerIO
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.CustomerIOWorkManagerProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The flush when the app goes to the background, through the SDK as an app sets it up and the
 * process lifecycle's observer it uses on a device ([ProcessLifecycleStops]): one flush per background
 * whether lifecycle events are on or off. The lifecycle is the test's own, moved as a device's process
 * lifecycle moves: the process-wide one outlives the test and other tests read its state.
 */
@RunWith(RobolectricTestRunner::class)
class BackgroundFlushIntegrationTest : IntegrationTest() {

    private val processOwner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private val processLifecycle: LifecycleRegistry get() = processOwner.registry

    private val workManager: WorkManager = mockk(relaxed = true)
    private val workManagerProvider: CustomerIOWorkManagerProvider = mockk { every { getWorkManagerIfInitialized() } returns workManager }

    private val flush = "flush"
    private val flushDecision = "SDK decision || ev=sdk.flush io=decision why=app_backgrounded"

    override fun setup(testConfig: TestConfig) {
        // Each test sets up the SDK with the lifecycle-events setting it covers
    }

    private fun setupSdk(trackLifecycleEvents: Boolean) {
        // The process starts in the background
        processLifecycle.currentState = Lifecycle.State.CREATED
        super.setup(
            testConfiguration {
                diGraph {
                    sdk {
                        overrideDependency<ProcessStops>(ProcessLifecycleStops { processOwner })
                        overrideDependency<CustomerIOWorkManagerProvider>(workManagerProvider)
                    }
                }
                sdkConfig { trackApplicationLifecycleEvents(trackLifecycleEvents) }
            }
        )
    }

    /** Reports each flush the SDK asks of Segment. */
    private class FlushRecorder(private val onFlush: () -> Unit) : EventPlugin {
        override lateinit var analytics: Analytics
        override val type: Plugin.Type = Plugin.Type.Utility
        override fun flush() = onFlush()
    }

    private fun recordFlushes(onFlush: () -> Unit) {
        analytics.add(FlushRecorder(onFlush))
    }

    @Test
    fun background_givenLifecycleEventsOff_expectOneFlushPerBackground() {
        setupSdk(trackLifecycleEvents = false)

        val lines = decisionLines(logTailOn = true) { onFlush ->
            recordFlushes(onFlush)
            processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            sdkInstance.track("e1")
            processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }

        lines shouldBeEqualTo listOf(flushDecision, flush, flushDecision, flush)
    }

    @Test
    fun foreground_givenLifecycleEventsOff_expectNoFlush() {
        setupSdk(trackLifecycleEvents = false)

        val lines = decisionLines(logTailOn = true) { onFlush ->
            recordFlushes(onFlush)
            processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            sdkInstance.track("e1")
        }

        lines shouldBeEqualTo emptyList()
    }

    @Test
    fun background_givenLifecycleEventsOn_expectOneFlushPerBackground() {
        setupSdk(trackLifecycleEvents = true)
        val activity = mockk<Activity>(relaxed = true) { every { isChangingConfigurations } returns false }
        val lifecycleTracking = analytics.find(AutomaticApplicationLifecycleTrackingPlugin::class)!!

        val lines = decisionLines(logTailOn = true) { onFlush ->
            recordFlushes(onFlush)
            repeat(2) {
                // As a device reports it: the Activity stops, then the process lifecycle follows
                lifecycleTracking.onActivityStarted(activity)
                processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
                lifecycleTracking.onActivityStopped(activity)
                processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            }
        }

        lines shouldBeEqualTo listOf(flushDecision, flush, flushDecision, flush)
    }

    @Test
    fun background_givenSdkClearedWithLifecycleEventsOff_expectNoFlush() {
        setupSdk(trackLifecycleEvents = false)

        val lines = decisionLines(logTailOn = true) { onFlush ->
            recordFlushes(onFlush)
            processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
            CustomerIO.clearInstance()
            processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }

        lines shouldBeEqualTo emptyList()
    }

    private fun verifyJobs(workName: String, count: Int) = verify(exactly = count) {
        workManager.enqueueUniqueWork(workName, any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>())
    }

    private fun openAndLeaveApp() {
        processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        processLifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
    }

    @Test
    fun background_givenLifecycleEventsOn_expectOneJobPerBackground() {
        setupSdk(trackLifecycleEvents = true)

        repeat(2) { openAndLeaveApp() }

        verifyJobs(BackgroundFlushScheduler.WORK_APP_LEFT, count = 2)
    }

    @Test
    fun background_givenLifecycleEventsOff_expectOneJobPerBackground() {
        setupSdk(trackLifecycleEvents = false)

        repeat(2) { openAndLeaveApp() }

        verifyJobs(BackgroundFlushScheduler.WORK_APP_LEFT, count = 2)
    }

    @Test
    fun background_givenSettingsRequestPending_expectJobWhileEventsAreHeldInMemory() {
        setupSdk(trackLifecycleEvents = true)
        analytics.setRunning(false)

        sdkInstance.track("held")
        openAndLeaveApp()

        verifyJobs(BackgroundFlushScheduler.WORK_EVENTS, count = 0)
        verifyJobs(BackgroundFlushScheduler.WORK_APP_LEFT, count = 1)
    }

    @Test
    fun settingsReturn_givenJobAlreadyFoundAnEmptyQueue_expectJobForTheHeldEvents() {
        givenProcessWithNoScreen()
        setupSdk(trackLifecycleEvents = false)
        analytics.setRunning(false)
        sdkInstance.track("held")
        openAndLeaveApp()
        SDKComponent.backgroundFlushScheduler!!.onJobStarted()

        analytics.setRunning(true)

        verifyJobs(BackgroundFlushScheduler.WORK_EVENTS, count = 1)
    }

    @Test
    fun track_givenNoScreen_expectOneJobForAllEvents() {
        givenProcessWithNoScreen()
        setupSdk(trackLifecycleEvents = false)

        repeat(10) { sdkInstance.track("e$it") }

        verifyJobs(BackgroundFlushScheduler.WORK_EVENTS, count = 1)
    }

    @Test
    @Config(sdk = [34])
    fun background_givenAndroid14_expectFlushAndNoJob() {
        givenProcessWithNoScreen()
        setupSdk(trackLifecycleEvents = false)

        val lines = decisionLines(logTailOn = true) { onFlush ->
            recordFlushes(onFlush)
            sdkInstance.track("no screen")
            openAndLeaveApp()
        }

        lines shouldBeEqualTo listOf(flushDecision, flush)
        verify(exactly = 0) { workManagerProvider.getWorkManagerIfInitialized() }
    }

    @Test
    fun background_givenWorkManagerUnavailable_expectFlush() {
        every { workManagerProvider.getWorkManagerIfInitialized() } returns null
        setupSdk(trackLifecycleEvents = false)

        val lines = decisionLines(logTailOn = true) { onFlush ->
            recordFlushes(onFlush)
            openAndLeaveApp()
        }

        lines shouldBeEqualTo listOf(flushDecision, flush)
    }
}
