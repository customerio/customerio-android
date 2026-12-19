package io.customer.datapipelines.util

import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import io.customer.commontest.core.RobolectricTest
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ProcessLifecycleStopsTest : RobolectricTest() {

    private val owner = object : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }
    private val processStops = ProcessLifecycleStops { owner }
    private var stops = 0

    private fun move(vararg events: Lifecycle.Event) = events.forEach { owner.registry.handleLifecycleEvent(it) }

    private fun observeFromAnotherThread(): AutoCloseable {
        var handle: AutoCloseable? = null
        Thread { handle = processStops.observe { stops++ } }.apply { start() }.join()
        return handle!!
    }

    @Test
    fun observe_givenForegroundTransitions_expectOneStopPerBackground() {
        processStops.observe { stops++ }

        move(Lifecycle.Event.ON_CREATE, Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME)
        stops shouldBeEqualTo 0

        move(Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP)
        stops shouldBeEqualTo 1

        move(Lifecycle.Event.ON_START, Lifecycle.Event.ON_STOP)
        stops shouldBeEqualTo 2
    }

    @Test
    fun observe_givenProcessAlreadyStartedOrStopped_expectNoStopReplayed() {
        move(Lifecycle.Event.ON_CREATE, Lifecycle.Event.ON_START, Lifecycle.Event.ON_STOP)

        processStops.observe { stops++ }
        move(Lifecycle.Event.ON_START)

        stops shouldBeEqualTo 0
    }

    @Test
    fun close_expectNoStopAfterwards() {
        move(Lifecycle.Event.ON_CREATE, Lifecycle.Event.ON_START)
        val handle = processStops.observe { stops++ }

        handle.close()
        move(Lifecycle.Event.ON_STOP)

        stops shouldBeEqualTo 0
    }

    @Test
    fun observe_givenOffMainThread_expectObservedOnceMainThreadRuns() {
        move(Lifecycle.Event.ON_CREATE, Lifecycle.Event.ON_START)

        observeFromAnotherThread()
        shadowOf(Looper.getMainLooper()).idle()
        move(Lifecycle.Event.ON_STOP)

        stops shouldBeEqualTo 1
    }

    @Test
    fun close_givenBeforePostedObserveRan_expectNeverObserved() {
        move(Lifecycle.Event.ON_CREATE, Lifecycle.Event.ON_START)

        val handle = observeFromAnotherThread()
        handle.close()
        shadowOf(Looper.getMainLooper()).idle()
        move(Lifecycle.Event.ON_STOP)

        stops shouldBeEqualTo 0
    }
}
