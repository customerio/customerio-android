package io.customer.datapipelines.extensions

import android.content.Context
import com.segment.analytics.kotlin.android.Analytics as AndroidAnalytics
import com.segment.analytics.kotlin.android.plugins.AndroidContextPlugin
import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.Configuration
import com.segment.analytics.kotlin.core.Storage
import com.segment.analytics.kotlin.core.platform.Plugin
import com.segment.analytics.kotlin.core.platform.plugins.ContextPlugin as SegmentContextPlugin
import com.segment.analytics.kotlin.core.platform.plugins.StartupQueue
import com.segment.analytics.kotlin.core.platform.plugins.UserInfoPlugin
import io.customer.commontest.core.RobolectricTest
import io.customer.datapipelines.config.DataPipelinesModuleConfig
import io.customer.datapipelines.config.ScreenView
import io.customer.datapipelines.plugins.AlreadySetUp
import io.customer.datapipelines.plugins.StartupEventQueue
import io.customer.datapipelines.storage.CustomerIOStorageProvider
import io.customer.datapipelines.testutils.utils.mockHTTPClient
import io.customer.sdk.data.model.Region
import kotlinx.coroutines.runBlocking
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * With no test hook registered, [createAnalytics] builds the same Analytics as Segment's Android
 * builder `Analytics(writeKey, context, configs)`, the call it replaces in [io.customer.sdk.CustomerIO],
 * apart from keeping queued batches in this SDK's own folder and using its own start-up queue.
 */
@RunWith(RobolectricTestRunner::class)
class CreateAnalyticsTest : RobolectricTest() {

    private val moduleConfig = DataPipelinesModuleConfig(
        cdpApiKey = "create-analytics-test",
        region = Region.US,
        flushAt = 20,
        flushInterval = 30,
        flushPolicies = emptyList(),
        autoAddCustomerIODestination = true,
        trackApplicationLifecycleEvents = true,
        autoTrackDeviceAttributes = true,
        autoTrackActivityScreens = false,
        screenViewUse = ScreenView.All
    )

    private val errorHandler: (Throwable) -> Unit = {}

    private val configs: Configuration.() -> Unit = updateAnalyticsConfig(moduleConfig = moduleConfig, errorHandler = errorHandler)

    /** What the comparison reads off an instance, taken before it is shut down. */
    private data class Built(
        val type: Class<*>,
        val configuration: Configuration,
        val requestFactoryType: Class<*>,
        val dispatcherTypes: List<Class<*>>,
        val pluginTypes: List<Class<*>>,
        val batchFolder: String
    )

    private fun Analytics.snapshot(): Built = Built(
        type = this::class.java,
        configuration = configuration,
        requestFactoryType = configuration.requestFactory::class.java,
        dispatcherTypes = listOf(analyticsDispatcher, networkIODispatcher, fileIODispatcher).map { it::class.java },
        pluginTypes = findAll(Plugin::class).map { ((it as? AlreadySetUp)?.plugin ?: it)::class.java },
        batchFolder = batchFolder()
    )

    // The folder a batch written through the instance's storage lands in, emptied after for the next instance
    private fun Analytics.batchFolder(): String {
        runBlocking { storage.write(Storage.Constants.Events, "{}") }
        val folders = listOf(CustomerIOStorageProvider.EVENTS_DIRECTORY, SEGMENT_EVENTS_DIRECTORY)
        val written = folders.single { name -> applicationMock.getDir(name, Context.MODE_PRIVATE).list().orEmpty().isNotEmpty() }
        folders.forEach { name -> applicationMock.getDir(name, Context.MODE_PRIVATE).listFiles()?.forEach { it.delete() } }
        return written
    }

    // One instance at a time: both use the same write key, so they share Segment's storage
    private fun build(create: () -> Analytics): Built {
        val analytics = create()
        return try {
            analytics.snapshot()
        } finally {
            analytics.shutdown()
        }
    }

    @Test
    fun createAnalytics_givenNoHookRegistered_expectSameAnalyticsAsSegmentBuilder() {
        mockHTTPClient()
        val expected = build { AndroidAnalytics(writeKey = moduleConfig.cdpApiKey, context = applicationMock, configs = configs) }
        val actual = build { createAnalytics(writeKey = moduleConfig.cdpApiKey, context = applicationMock, configs = configs) }

        actual.type shouldBeEqualTo expected.type
        actual.requestFactoryType shouldBeEqualTo expected.requestFactoryType
        // Segment's builder keeps batches in the folder every key in the app shares, this SDK in its own
        expected.batchFolder shouldBeEqualTo SEGMENT_EVENTS_DIRECTORY
        actual.batchFolder shouldBeEqualTo CustomerIOStorageProvider.EVENTS_DIRECTORY
        // Segment makes a new request factory per configuration, so it is compared by type above
        actual.configuration.copy(
            requestFactory = expected.configuration.requestFactory,
            storageProvider = expected.configuration.storageProvider
        ) shouldBeEqualTo expected.configuration
        actual.dispatcherTypes shouldBeEqualTo expected.dispatcherTypes
        // This SDK's start-up queue takes the place of Segment's. The plugins that depend on the order keep it: the
        // user is set behind the queue, and before the slow AndroidContextPlugin
        expected.pluginTypes.take(4) shouldBeEqualTo
            listOf(StartupQueue::class, SegmentContextPlugin::class, UserInfoPlugin::class, AndroidContextPlugin::class).map { it.java }
        actual.pluginTypes shouldBeEqualTo
            listOf(SegmentContextPlugin::class, StartupEventQueue::class, UserInfoPlugin::class, AndroidContextPlugin::class).map { it.java } +
            expected.pluginTypes.drop(4)
    }

    private companion object {
        const val SEGMENT_EVENTS_DIRECTORY = "segment-disk-queue"
    }
}
