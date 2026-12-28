package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.android.plugins.AndroidContextPlugin
import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.BaseEvent
import com.segment.analytics.kotlin.core.System
import com.segment.analytics.kotlin.core.platform.Plugin
import com.segment.analytics.kotlin.core.platform.plugins.StartupQueue
import com.segment.analytics.kotlin.core.platform.plugins.UserInfoPlugin
import com.segment.analytics.kotlin.core.platform.plugins.logger.log
import kotlinx.coroutines.launch
import sovran.kotlin.Subscriber

/**
 * Holds events in memory until the first settings return, then sends them through the pipeline again.
 *
 * Replaces Segment's [StartupQueue], which can keep every event until the app is next reopened. It follows the
 * store's "running" state, and that can say "paused" right after start-up when it shouldn't:
 * - the "paused" notice from before the settings can arrive after the "running" one;
 * - another change made at the same moment, such as adding a plugin, can write the paused state back.
 *
 * This one opens for good as soon as the store says "running" or lists plugins that got their settings. Segment
 * never clears that list, so an overwrite can't hide it. "Running" alone comes after 30 seconds without settings.
 * Later settings checks start from settings that are already loaded, so nothing needs to wait for them.
 */
internal class StartupEventQueue : Plugin, Subscriber {
    override val type: Plugin.Type = Plugin.Type.Before
    override lateinit var analytics: Analytics

    // Events and notices run on a thread pool, so without it an event could be held just after the held ones left
    private val lock = Any()

    @Volatile
    var isOpen = false
        private set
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
                ) { system -> if (system.running || system.initializedPlugins.isNotEmpty()) open() }
            }
        }
    }

    override fun execute(event: BaseEvent): BaseEvent? {
        synchronized(lock) {
            if (isOpen) return event
            if (heldEvents.size >= MAX_HELD_EVENTS) heldEvents.removeFirst()
            heldEvents.addLast(event)
        }
        analytics.log("Holding event until settings are loaded")
        return null
    }

    private fun open() {
        val released = synchronized(lock) {
            isOpen = true
            heldEvents.toList().also { heldEvents.clear() }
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
 * The plugins that ran behind Segment's queue move behind this one, in the same order. [UserInfoPlugin] sets the user on
 * an event, so behind the queue a held identify changes the user only once it's sent. Events run in parallel, so it also
 * has to stay ahead of slow plugins, or an event could pass the identify recorded before it.
 */
internal fun Analytics.replaceStartupQueue() {
    val plugins = findAll(Plugin::class).filter { it.type == Plugin.Type.Before }
    plugins.forEach { remove(it) }
    add(StartupEventQueue())
    plugins.filterNot { it is StartupQueue }.forEach { add(AlreadySetUp(it)) }
}

/** Moves a plugin without setting it up again: [AndroidContextPlugin] could pick a second device id on a first launch. */
internal class AlreadySetUp(val plugin: Plugin) : Plugin by plugin {
    override fun setup(analytics: Analytics) = Unit
}
