package io.customer.datapipelines.testutils.stubs

import com.segment.analytics.kotlin.core.CoroutineConfiguration
import io.customer.datapipelines.testutils.utils.createTestStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import sovran.kotlin.Store

/**
 * Test implementation of [CoroutineConfiguration] that uses [TestDispatcher] and
 * [TestScope] for testing.
 */
@Suppress("MemberVisibilityCanBePrivate")
class TestCoroutineConfiguration(
    val testDispatcher: TestDispatcher,
    val testScope: TestScope = TestScope(testDispatcher),
    override val networkIODispatcher: CoroutineDispatcher = testDispatcher
) : CoroutineConfiguration {
    override val store: Store = createTestStore(testScope, testDispatcher)
    override val analyticsScope: CoroutineScope get() = testScope

    // Segment reads it for each coroutine it starts, so a test can switch it after setup
    override var analyticsDispatcher: CoroutineDispatcher = testDispatcher
    override val fileIODispatcher: CoroutineDispatcher get() = testDispatcher
}
