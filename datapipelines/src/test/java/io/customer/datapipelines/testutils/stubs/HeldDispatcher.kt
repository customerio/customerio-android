package io.customer.datapipelines.testutils.stubs

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable

/** A network dispatcher that can keep its work waiting, such as Segment's settings request, until it's released. */
class HeldDispatcher(private var isHeld: Boolean = true) : CoroutineDispatcher() {
    private val waiting = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        if (isHeld) waiting.addLast(block) else block.run()
    }

    fun hold() {
        isHeld = true
    }

    fun release() {
        isHeld = false
        while (waiting.isNotEmpty()) waiting.removeFirst().run()
    }
}
