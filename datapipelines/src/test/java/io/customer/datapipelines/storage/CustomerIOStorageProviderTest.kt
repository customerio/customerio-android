package io.customer.datapipelines.storage

import android.app.Application
import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.segment.analytics.kotlin.android.AndroidStorageProvider
import com.segment.analytics.kotlin.core.Connection
import com.segment.analytics.kotlin.core.HTTPClient
import com.segment.analytics.kotlin.core.Storage
import io.customer.commontest.config.TestConfig
import io.customer.commontest.core.RobolectricTest
import io.customer.commontest.util.DispatchersProviderStub
import io.customer.datapipelines.di.registerSegmentCoroutineConfiguration
import io.customer.datapipelines.testutils.stubs.TestCoroutineConfiguration
import io.customer.datapipelines.testutils.utils.flush
import io.customer.datapipelines.testutils.utils.givenProcessWithNoScreen
import io.customer.datapipelines.testutils.utils.mockHTTPClient
import io.customer.datapipelines.testutils.utils.storageFor
import io.customer.datapipelines.testutils.utils.trackEventJson
import io.customer.datapipelines.util.BackgroundFlushWorker
import io.customer.sdk.CustomerIO
import io.customer.sdk.CustomerIOConfigBuilder
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import io.mockk.every
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/**
 * Segment's own SDK, which an app can run next to this one, keeps every key's batches in one shared
 * folder and uploads all of them. Versions of this SDK before its own folder kept theirs there too.
 */
@RunWith(RobolectricTestRunner::class)
class CustomerIOStorageProviderTest : RobolectricTest() {

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun setup(testConfig: TestConfig) {
        super.setup(testConfig)
        givenThisIsTheMainProcess(true)
        // This SDK's own initialization, with Segment's work on the test thread and its settings answered without a network
        SDKComponent.registerSegmentCoroutineConfiguration { TestCoroutineConfiguration(UnconfinedTestDispatcher()) }
        mockHTTPClient()
    }

    override fun teardown() {
        CustomerIO.clearInstance()
        listOf(CUSTOMER_IO_KEY, SEGMENT_KEY).forEach { key ->
            applicationMock.getSharedPreferences("analytics-android-$key", Context.MODE_PRIVATE).edit().clear().commit()
        }
        listOf(CustomerIOStorageProvider.EVENTS_DIRECTORY, SEGMENT_EVENTS_DIRECTORY).forEach { name ->
            applicationMock.getDir(name, Context.MODE_PRIVATE).listFiles()?.forEach { it.deleteRecursively() }
        }

        super.teardown()
    }

    private fun givenThisIsTheMainProcess(isMain: Boolean) {
        applicationMock.applicationInfo.processName = if (isMain) Application.getProcessName() else "main.process"
        // Each process has its own copy of the prefs, the batch index included
        ReflectionHelpers.setStaticField(Class.forName("android.app.ContextImpl"), "sSharedPrefsCache", null)
    }

    private suspend fun Storage.writeFinishedAndOpenBatch(prefix: String) {
        write(Storage.Constants.Events, trackEventJson("$prefix-finished"))
        rollover()
        write(Storage.Constants.Events, trackEventJson("$prefix-open"))
    }

    @Test
    fun flush_givenOpenBatchFromAnEarlierProcess_expectItSentWithoutANewEvent() = runBlocking<Unit> {
        CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock).write(Storage.Constants.Events, trackEventJson("earlier"))

        val storage = CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock)
        storage.flush() shouldBeEqualTo listOf("earlier")

        storage.write(Storage.Constants.Events, trackEventJson("later"))
        storage.flush() shouldBeEqualTo listOf("later")
    }

    @Test
    @Config(sdk = [34])
    fun flush_givenAnotherProcessWithAnOpenBatchOnAndroid14_expectThatBatchLeftAlone() = runBlocking<Unit> {
        val mainProcess = CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock)
        mainProcess.write(Storage.Constants.Events, trackEventJson("main-1"))

        CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock).flush() shouldBeEqualTo emptyList()

        mainProcess.write(Storage.Constants.Events, trackEventJson("main-2"))
        mainProcess.flush() shouldBeEqualTo listOf("main-1", "main-2")
    }

    @Test
    fun flush_givenSecondProcessStartedWhileTheMainOneHasAnOpenBatch_expectEachSendsItsOwnEvents() = runBlocking<Unit> {
        val mainProcess = CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock)
        mainProcess.write(Storage.Constants.Events, trackEventJson("main"))

        givenThisIsTheMainProcess(false)
        val secondProcess = CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock)
        mainProcess.flush() shouldBeEqualTo listOf("main")

        secondProcess.write(Storage.Constants.Events, trackEventJson("second"))
        secondProcess.flush() shouldBeEqualTo listOf("second")
    }

    @Test
    fun backgroundJob_givenBatchLeftOpenByAnEarlierProcess_expectItUploaded() = runTest {
        CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock).write(Storage.Constants.Events, trackEventJson("earlier"))
        givenProcessWithNoScreen()
        SDKComponent.overrideDependency<DispatchersProvider>(DispatchersProviderStub())
        val uploads = mutableListOf<ByteArrayOutputStream>()
        every { anyConstructed<HTTPClient>().upload(any()) } answers {
            object : Connection(mockk<HttpURLConnection>(relaxed = true), null, ByteArrayOutputStream().also { uploads += it }) {}
        }

        // The process WorkManager starts for the job: the app sets the SDK up and records nothing
        CustomerIO.initialize(CustomerIOConfigBuilder(applicationMock, CUSTOMER_IO_KEY).trackApplicationLifecycleEvents(false).build())
        TestListenableWorkerBuilder<BackgroundFlushWorker>(contextMock).build().doWork() shouldBeEqualTo ListenableWorker.Result.success()

        uploads.single().toString().contains("\"earlier\"") shouldBeEqualTo true
    }

    @Test
    fun initialize_givenSegmentsOwnSdkInApp_expectEachSdkQueuesOnlyItsOwnBatches() = runBlocking<Unit> {
        val segmentStorage = AndroidStorageProvider.storageFor(SEGMENT_KEY, applicationMock).apply { writeFinishedAndOpenBatch("segment") }
        // What a version of this SDK before its own folder left when the app was updated
        AndroidStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock).apply {
            writeFinishedAndOpenBatch("customerio")
            close()
        }

        // No destination, so nothing is uploaded
        CustomerIO.initialize(CustomerIOConfigBuilder(applicationMock, CUSTOMER_IO_KEY).autoAddCustomerIODestination(false).build())
        val customerIOStorage = CustomerIO.instance().analytics.storage
        customerIOStorage.write(Storage.Constants.Events, trackEventJson("customerio-after-update"))

        customerIOStorage.flush() shouldBeEqualTo listOf("customerio-after-update", "customerio-finished", "customerio-open")
        segmentStorage.flush() shouldBeEqualTo listOf("segment-finished", "segment-open")
    }

    private companion object {
        const val CUSTOMER_IO_KEY = "cio-write-key"
        const val SEGMENT_KEY = "segment-write-key"
        const val SEGMENT_EVENTS_DIRECTORY = "segment-disk-queue"
    }
}
