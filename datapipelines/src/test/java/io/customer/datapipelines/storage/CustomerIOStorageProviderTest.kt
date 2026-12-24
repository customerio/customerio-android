package io.customer.datapipelines.storage

import android.content.Context
import com.segment.analytics.kotlin.android.AndroidStorageProvider
import com.segment.analytics.kotlin.core.Storage
import io.customer.commontest.config.TestConfig
import io.customer.commontest.core.RobolectricTest
import io.customer.datapipelines.di.registerSegmentCoroutineConfiguration
import io.customer.datapipelines.testutils.stubs.TestCoroutineConfiguration
import io.customer.datapipelines.testutils.utils.flush
import io.customer.datapipelines.testutils.utils.mockHTTPClient
import io.customer.datapipelines.testutils.utils.storageFor
import io.customer.datapipelines.testutils.utils.trackEventJson
import io.customer.sdk.CustomerIO
import io.customer.sdk.CustomerIOConfigBuilder
import io.customer.sdk.core.di.SDKComponent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Segment's own SDK, which an app can run next to this one, keeps every key's batches in one shared
 * folder and uploads all of them. Versions of this SDK before its own folder kept theirs there too.
 */
@RunWith(RobolectricTestRunner::class)
class CustomerIOStorageProviderTest : RobolectricTest() {

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun setup(testConfig: TestConfig) {
        super.setup(testConfig)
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
    fun write_givenOpenBatchFromAnEarlierProcess_expectBothEventsInOneBatch() = runBlocking<Unit> {
        CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock).write(Storage.Constants.Events, trackEventJson("earlier"))

        val storage = CustomerIOStorageProvider.storageFor(CUSTOMER_IO_KEY, applicationMock)
        storage.write(Storage.Constants.Events, trackEventJson("later"))

        storage.flush() shouldBeEqualTo listOf("earlier", "later")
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
