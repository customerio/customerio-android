package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.BaseEvent
import com.segment.analytics.kotlin.core.System
import com.segment.analytics.kotlin.core.platform.Plugin
import com.segment.analytics.kotlin.core.platform.plugins.StartupQueue
import com.segment.analytics.kotlin.core.platform.plugins.UserInfoPlugin
import com.segment.analytics.kotlin.core.platform.plugins.logger.log
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import sovran.kotlin.Subscriber

/**
 * Holds events in memory while analytics is paused for its settings, then sends them through the pipeline again.
 *
 * Replaces Segment's [StartupQueue], which can hold every event until the app is next reopened: it trusts the state
 * each change notice carries, and notices can arrive out of order (segmentio/analytics-kotlin#326). This one takes a
 * notice only as a reason to read the current state.
 */
internal class StartupEventQueue : Plugin, Subscriber {
    override val type: Plugin.Type = Plugin.Type.Before
    override lateinit var analytics: Analytics

    // One notice at a time, so an older read of the state can't be applied after a newer one
    private val noticeMutex = Mutex()

    // Guards isRunning and heldEvents together, so no event is held just after the held ones were taken out
    private val lock = Any()
    private var isRunning = false
    private val heldEvents = ArrayDeque<BaseEvent>()

    override fun setup(analytics: Analytics) {
        super.setup(analytics)
        with(analytics) {
            analyticsScope.launch(analyticsDispatcher) {
                store.subscribe(
                    subscriber = this@StartupEventQueue,
                    stateClazz = System::class,
                    initialState = true,
                    queue = analyticsDispatcher
                ) { onSystemChanged() }
            }
        }
    }

    override fun execute(event: BaseEvent): BaseEvent? {
        synchronized(lock) {
            if (isRunning) return event
            if (heldEvents.size >= MAX_HELD_EVENTS) heldEvents.removeFirst()
            heldEvents.addLast(event)
        }
        analytics.log("Holding event until settings are loaded")
        return null
    }

    private suspend fun onSystemChanged() {
        val released = noticeMutex.withLock {
            val system = analytics.store.currentState(System::class) ?: return
            synchronized(lock) {
                isRunning = system.running
                if (isRunning) heldEvents.toList().also { heldEvents.clear() } else emptyList()
            }
        }
        if (released.isEmpty()) return
        analytics.log("Sending ${released.size} held events")
        released.forEach { analytics.process(it, it.enrichment) }
    }

    private companion object {
        const val MAX_HELD_EVENTS = 1000
    }
}

/**
 * Puts [StartupEventQueue] in place of Segment's [StartupQueue]. Call it before any event is tracked.
 *
 * [UserInfoPlugin] is added again to stay behind the queue, so a held identify changes the user only once it's sent.
 * The other plugins ahead of the queue only fill in the event's context, which is reset when a held event is sent.
 */
internal fun Analytics.replaceStartupQueue() {
    find(StartupQueue::class)?.let { remove(it) }
    add(StartupEventQueue())
    find(UserInfoPlugin::class)?.let { plugin ->
        remove(plugin)
        add(plugin)
    }
}
