package io.customer.datapipelines.testutils.stubs

import io.customer.datapipelines.util.ProcessStops

/** [ProcessStops] a test drives: [moveToBackground] calls every observer that is still open. */
internal class FakeProcessStops : ProcessStops {
    private val observers = mutableListOf<() -> Unit>()

    val observerCount: Int get() = observers.size

    override fun observe(onStop: () -> Unit): AutoCloseable {
        observers += onStop
        return AutoCloseable { observers.remove(onStop) }
    }

    fun moveToBackground() = observers.toList().forEach { it() }
}
