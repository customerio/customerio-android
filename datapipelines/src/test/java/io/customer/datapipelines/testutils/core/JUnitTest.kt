package io.customer.datapipelines.testutils.core

import com.segment.analytics.kotlin.core.Analytics
import io.customer.commontest.config.TestConfig
import io.customer.commontest.core.JUnit5Test
import io.customer.datapipelines.testutils.stubs.FakeProcessStops
import io.customer.datapipelines.testutils.stubs.JvmClock
import io.customer.datapipelines.util.ProcessStops
import io.customer.sdk.CustomerIO
import io.customer.sdk.core.util.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher

/**
 * Extension of [JUnit5Test] that utilizes [UnitTestDelegate] to setup test environment
 * for running unit tests.
 * This class should be used for running unit tests using JUnit.
 */
abstract class JUnitTest(
    @OptIn(ExperimentalCoroutinesApi::class)
    dispatcher: TestDispatcher = UnconfinedTestDispatcher()
) : JUnit5Test() {
    protected val delegate: UnitTestDelegate = UnitTestDelegate("Test", dispatcher)
    private val defaultTestConfiguration: DataPipelinesTestConfig = testConfiguration {
        diGraph {
            sdk {
                overrideDependency<Clock>(JvmClock())
                // The process lifecycle needs the main looper, which JVM tests don't have
                overrideDependency<ProcessStops>(FakeProcessStops())
            }
        }
    }

    val testDispatcher: TestDispatcher get() = delegate.testDispatcher
    val sdkInstance: CustomerIO get() = delegate.sdkInstance
    val analytics: Analytics get() = delegate.analytics

    override fun setup(testConfig: TestConfig) {
        val config = defaultTestConfiguration + testConfig

        super.setup(config)
        delegate.setup(config)
    }

    override fun teardown() {
        delegate.teardownSDKComponent()

        super.teardown()
    }
}
