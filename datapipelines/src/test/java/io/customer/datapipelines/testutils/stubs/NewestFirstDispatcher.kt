package io.customer.datapipelines.testutils.stubs

import java.util.ArrayDeque
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent

/**
 * Runs the newest work first, so a later call into Segment overtakes the ones before it. Segment's
 * own dispatcher is a thread pool, where this happens now and then; here it happens every time.
 */
class NewestFirstDispatcher(private val testScope: TestScope) : CoroutineDispatcher() {
    private val pending = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) = pending.push(block)

    fun runAll() {
        while (pending.isNotEmpty()) {
            pending.pop().run()
            @Suppress("OPT_IN_USAGE")
            testScope.runCurrent()
        }
    }
}
