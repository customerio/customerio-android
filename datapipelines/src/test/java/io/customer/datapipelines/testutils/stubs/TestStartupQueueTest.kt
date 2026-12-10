package io.customer.datapipelines.testutils.stubs

import com.segment.analytics.kotlin.core.platform.Plugin
import com.segment.analytics.kotlin.core.platform.plugins.ContextPlugin
import com.segment.analytics.kotlin.core.platform.plugins.UserInfoPlugin
import io.customer.commontest.config.TestConfig
import io.customer.commontest.extensions.flushCoroutines
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.trackEvents
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeTrue
import org.amshove.kluent.shouldHaveSize
import org.junit.jupiter.api.Test

/**
 * Guards the harness against MBL-2992: events must not depend on a `Dispatchers.Default`
 * worker to leave Segment's startup queue.
 */
class TestStartupQueueTest : JUnitTest(dispatcher = StandardTestDispatcher()) {

    private val testScope get() = delegate.testScope
    private lateinit var outputReaderPlugin: OutputReaderPlugin

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfiguration { sdkConfig { autoAddCustomerIODestination(true) } })

        outputReaderPlugin = OutputReaderPlugin()
        analytics.add(outputReaderPlugin)
    }

    @Test
    fun createTestAnalyticsInstance_expectSegmentBeforePluginOrder() {
        val beforePlugins = analytics.findAll(Plugin::class).filter { it.type == Plugin.Type.Before }

        beforePlugins.take(3).map { it::class } shouldBeEqualTo listOf(
            TestStartupQueue::class,
            ContextPlugin::class,
            UserInfoPlugin::class
        )
    }

    @Test
    fun track_givenDefaultDispatcherBusyAtStartup_expectEventReplayed() {
        whileDefaultDispatcherBusy {
            @Suppress("OPT_IN_USAGE")
            testScope.runCurrent()
            sdkInstance.track("event").flushCoroutines(testScope)

            outputReaderPlugin.trackEvents shouldHaveSize 1
        }
    }

    // Blocks every Dispatchers.Default worker until block returns, so nothing delivered
    // on Default can run in between.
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
