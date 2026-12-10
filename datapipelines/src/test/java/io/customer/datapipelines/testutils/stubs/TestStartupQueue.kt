package io.customer.datapipelines.testutils.stubs

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.BaseEvent
import com.segment.analytics.kotlin.core.System
import com.segment.analytics.kotlin.core.platform.Plugin
import com.segment.analytics.kotlin.core.platform.plugins.logger.log
import java.util.Queue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.launch
import sovran.kotlin.Subscriber

/**
 * Copy of Segment's StartupQueue (analytics-kotlin 1.24.1) that receives System state
 * updates on `analyticsDispatcher`, so tests control when queued events are replayed.
 *
 * In 1.24.1 the plugin subscribes without a `queue`, so Sovran delivers `running = true`
 * on `Dispatchers.Default`. When that worker is late, an event tracked right after setup
 * is queued and its replay never runs on the test dispatcher (MBL-2992). Segment made the
 * same change in 1.25.0 (segmentio/analytics-kotlin#300); delete this copy once the
 * Segment pin is at 1.25.0 or later.
 */
class TestStartupQueue : Plugin, Subscriber {
    override val type: Plugin.Type = Plugin.Type.Before
    override lateinit var analytics: Analytics

    private val maxSize = 1000
    private val started: AtomicBoolean = AtomicBoolean(false)
    private val queuedEvents: Queue<BaseEvent> = ConcurrentLinkedQueue()

    override fun setup(analytics: Analytics) {
        super.setup(analytics)
        with(analytics) {
            analyticsScope.launch(analyticsDispatcher) {
                store.subscribe(
                    subscriber = this@TestStartupQueue,
                    stateClazz = System::class,
                    initialState = true,
                    queue = analyticsDispatcher,
                    handler = this@TestStartupQueue::runningUpdate
                )
            }
        }
    }

    override fun execute(event: BaseEvent): BaseEvent? {
        if (!started.get()) {
            analytics.log("SegmentStartupQueue queueing event")
            if (queuedEvents.size >= maxSize) {
                queuedEvents.remove()
            }
            queuedEvents.offer(event)
            return null
        }
        return event
    }

    private fun runningUpdate(state: System) {
        analytics.log("Analytics starting = ${state.running}")
        started.set(state.running)
        if (started.get()) {
            replayEvents()
        }
    }

    private fun replayEvents() {
        while (!queuedEvents.isEmpty()) {
            val event = queuedEvents.poll()
            event?.let {
                analytics.process(it, it.enrichment)
            }
        }
    }
}
