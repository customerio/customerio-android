package io.customer.datapipelines.util

import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker.Result
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import com.segment.analytics.kotlin.core.Connection
import com.segment.analytics.kotlin.core.HTTPClient
import io.customer.commontest.config.TestConfig
import io.customer.commontest.util.DispatchersProviderStub
import io.customer.datapipelines.testutils.core.IntegrationTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.utils.givenAppOpen
import io.customer.datapipelines.testutils.utils.givenConnection
import io.customer.datapipelines.testutils.utils.givenProcessInForeground
import io.customer.datapipelines.testutils.utils.givenProcessWithNoScreen
import io.customer.datapipelines.testutils.utils.setRunning
import io.customer.sdk.CustomerIO
import io.customer.sdk.core.util.Clock
import io.customer.sdk.core.util.DispatchersProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The job against the SDK as an app sets it up, with only the uploads, the clock and the scheduler replaced. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class BackgroundFlushWorkerTest : IntegrationTest() {

    private val workManager: WorkManager = mockk(relaxed = true)
    private val scheduler = spyk(BackgroundFlushScheduler(mockk { every { getWorkManagerIfInitialized() } returns workManager }))
    private var now = 1_000L
    private var isServerUp = true
    private var uploadAttempts = 0
    private val uploaded = mutableListOf<String>()
    private var onUploaded: () -> Unit = {}

    override fun setup(testConfig: TestConfig) {
        // Each test sets up the SDK, with its settings request pending or answered
    }

    private fun setupSdk(isSettingsPending: Boolean = false) {
        if (isSettingsPending) network.hold()
        super.setup(
            testConfiguration {
                diGraph {
                    sdk {
                        overrideDependency<BackgroundFlushScheduler>(scheduler)
                        overrideDependency<DispatchersProvider>(DispatchersProviderStub())
                        overrideDependency<Clock>(mockk { every { elapsedRealtime() } answers { now } })
                    }
                }
                sdkConfig { autoAddCustomerIODestination(true) }
            }
        )
        givenProcessWithNoScreen()
        givenConnection(true)
        every { anyConstructed<HTTPClient>().upload(any()) } answers {
            uploadAttempts++
            if (!isServerUp) throw IOException("no connection")
            val body = ByteArrayOutputStream()
            object : Connection(mockk<HttpURLConnection>(relaxed = true), null, body) {
                override fun close() {
                    uploaded += Regex("\"event\":\"(e\\d+)\"").findAll(body.toString()).map { it.groupValues[1] }
                    onUploaded()
                }
            }
        }
    }

    override fun teardown() {
        // First, or closing the app uploads again and calls onUploaded
        analytics.shutdown()
        givenAppOpen(false)
        super.teardown()
    }

    private suspend fun runJob(runAttemptCount: Int = 0): Result =
        TestListenableWorkerBuilder<BackgroundFlushWorker>(contextMock).setRunAttemptCount(runAttemptCount).build().doWork()

    @Test
    fun doWork_givenQueuedEvents_expectAllSentAndJobEndsRightAway() = runTest {
        setupSdk()
        sdkInstance.track("e1")
        sdkInstance.track("e2")

        runJob() shouldBeEqualTo Result.success()

        uploaded shouldBeEqualTo listOf("e1", "e2")
        currentTime shouldBeEqualTo 0
        verify(exactly = 1) { scheduler.onJobStarted() }
    }

    @Test
    fun doWork_givenOfflineForALongTimeAndOnlineAgain_expectEverythingSentAtOnce() = runTest {
        setupSdk()
        sdkInstance.track("e1")
        givenConnection(false)
        isServerUp = false
        // Past every backoff each time, so the last failure starts the longest one
        repeat(5) {
            analytics.flush()
            now += 10 * 60_000L
        }
        analytics.flush()
        sdkInstance.track("e2")

        givenConnection(true)
        isServerUp = true
        runJob() shouldBeEqualTo Result.success()

        uploaded.sorted() shouldBeEqualTo listOf("e1", "e2")
    }

    @Test
    fun doWork_givenUploadsFailWhileOnline_expectBackoffKeptOnEveryLeave() = runTest {
        setupSdk()
        sdkInstance.track("e1")
        isServerUp = false
        // Left three times within the backoff. The app flushes each time, as on a device
        repeat(3) {
            analytics.flush()
            runJob() shouldBeEqualTo Result.retry()
        }
        uploadAttempts shouldBeEqualTo 1

        // WorkManager's retries, each past the backoff of the attempt before it, so none is wasted
        var delay = TimeUnit.SECONDS.toMillis(BackgroundFlushScheduler.RETRY_DELAY_SECONDS)
        for (retry in 1..5) {
            now += delay
            delay *= 2
            runJob(runAttemptCount = retry) shouldBeEqualTo if (retry < 5) Result.retry() else Result.success()
            uploadAttempts shouldBeEqualTo 1 + retry
        }
    }

    @Test
    fun doWork_givenFirstConnectionFails_expectSentByTheRetry() = runTest {
        setupSdk()
        sdkInstance.track("e1")
        isServerUp = false
        runJob() shouldBeEqualTo Result.retry()

        isServerUp = true
        now += 40_000
        runJob(runAttemptCount = 1) shouldBeEqualTo Result.success()

        uploaded shouldBeEqualTo listOf("e1")
        uploadAttempts shouldBeEqualTo 2
    }

    @Test
    fun doWork_givenTheAppsOwnRetryJustWorked_expectTheRestSentInTheSameRun() = runTest {
        setupSdk()
        isServerUp = false
        listOf("e1", "e2", "e3").forEach {
            sdkInstance.track(it)
            analytics.flush()
        }
        now += 40_000
        isServerUp = true
        analytics.flush()
        uploaded.size shouldBeEqualTo 1

        runJob() shouldBeEqualTo Result.success()

        uploaded.sorted() shouldBeEqualTo listOf("e1", "e2", "e3")
    }

    @Test
    fun doWork_givenAppReopenedBeforeTheJobStarts_expectItToEndAtOnceWithoutUploading() = runTest {
        setupSdk(isSettingsPending = true)
        sdkInstance.track("e1")
        givenAppOpen(true)

        runJob() shouldBeEqualTo Result.success()

        uploadAttempts shouldBeEqualTo 0
        currentTime shouldBeEqualTo 0
    }

    @Test
    fun doWork_givenAppReopenedWhileSending_expectNoMoreUploads() = runTest {
        setupSdk()
        sdkInstance.track("e1")
        onUploaded = {
            givenAppOpen(true)
            sdkInstance.track("e2")
        }

        runJob() shouldBeEqualTo Result.success()

        uploaded shouldBeEqualTo listOf("e1")
    }

    @Test
    fun doWork_givenOsReportsForegroundWithNoScreenOpen_expectEventsSent() = runTest {
        setupSdk()
        sdkInstance.track("e1")
        givenProcessInForeground()

        runJob() shouldBeEqualTo Result.success()

        uploaded shouldBeEqualTo listOf("e1")
    }

    @Test
    fun doWork_givenSettingsRequestPending_expectHeldEventsSentOnceItReturns() = runTest {
        setupSdk(isSettingsPending = true)
        sdkInstance.track("e1")
        var result: Result? = null
        launch { result = runJob() }

        advanceTimeBy(20_000)
        result shouldBeEqualTo null

        network.release()
        advanceTimeBy(2_500)
        result shouldBeEqualTo Result.success()
        uploaded shouldBeEqualTo listOf("e1")
    }

    @Test
    fun doWork_givenSegmentLeftPausedAfterSettingsReturned_expectEventsSent() = runTest {
        setupSdk()
        analytics.setRunning(false)
        sdkInstance.track("e1")

        runJob() shouldBeEqualTo Result.success()

        uploaded shouldBeEqualTo listOf("e1")
    }

    @Test
    fun doWork_givenHeldEventQueuedJustAfterSettingsReturn_expectItSentInTheSameRun() = runTest {
        setupSdk(isSettingsPending = true)
        var result: Result? = null
        launch { result = runJob() }
        advanceTimeBy(20_001)

        network.release()
        // The job has just seen the start-up queue open, and nothing is queued yet
        advanceTimeBy(1_200)
        sdkInstance.track("e1")
        advanceTimeBy(1_000)

        result shouldBeEqualTo Result.success()
        uploaded shouldBeEqualTo listOf("e1")
    }

    @Test
    fun doWork_givenEventRecordedAsTheJobStartsTheProcess_expectItSentAndNoOtherJob() = runTest {
        setupSdk(isSettingsPending = true)
        sdkInstance.track("e1")
        var result: Result? = null
        launch { result = runJob() }

        advanceTimeBy(1_500)
        network.release()
        advanceTimeBy(2_000)

        result shouldBeEqualTo Result.success()
        uploaded shouldBeEqualTo listOf("e1")
        // KEEP adds nothing while this job runs
        verify(exactly = 0) { workManager.enqueueUniqueWork(any<String>(), neq(ExistingWorkPolicy.KEEP), any<OneTimeWorkRequest>()) }
    }

    @Test
    fun doWork_givenSettingsRequestNeverReturns_expectRetryAfterTimeout() = runTest {
        setupSdk(isSettingsPending = true)

        runJob() shouldBeEqualTo Result.retry()

        currentTime shouldBeEqualTo 45_000
        verify(exactly = 1) { scheduler.onJobStarted() }
    }

    @Test
    fun doWork_givenEventsRecordedWhileSending_expectThemSentToo() = runTest {
        setupSdk()
        sdkInstance.track("e1")
        onUploaded = { if (uploaded.size == 1) sdkInstance.track("e2") }

        runJob() shouldBeEqualTo Result.success()

        uploaded shouldBeEqualTo listOf("e1", "e2")
    }

    @Test
    fun doWork_givenSdkNotSetUp_expectSuccessWithoutUpload() = runTest {
        setupSdk()
        sdkInstance.track("e1")
        CustomerIO.clearInstance()

        runJob() shouldBeEqualTo Result.success()

        uploadAttempts shouldBeEqualTo 0
    }
}
