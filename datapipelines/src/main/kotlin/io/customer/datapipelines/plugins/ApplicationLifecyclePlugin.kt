package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.BaseEvent
import com.segment.analytics.kotlin.core.TrackEvent
import com.segment.analytics.kotlin.core.platform.EventPlugin
import com.segment.analytics.kotlin.core.platform.Plugin
import io.customer.datapipelines.di.backgroundFlushScheduler
import io.customer.datapipelines.di.processStops
import io.customer.datapipelines.handoff.DataPipelinesLogTail
import io.customer.datapipelines.util.BackgroundFlushScheduler
import io.customer.datapipelines.util.ProcessStops
import io.customer.datapipelines.util.isAppInForeground
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.util.EventNames
import kotlinx.coroutines.launch

/**
 * Plugin that flushes queued analytics events when the app enters background, once per background.
 *
 * This is critical for Android 15+ where background network requests are restricted by the OS.
 * Flushing on background prevents event delays until the next app launch.
 *
 * With lifecycle events on, the flush follows Application Backgrounded through the pipeline, so that
 * event is queued before the flush. With them off there is no such event, so the flush follows the
 * process lifecycle's stop instead ([flushOnProcessStop]). Only one of the two is used, so a background
 * never flushes twice.
 *
 * On Android 15+ it also schedules a job ([backgroundFlushScheduler]) on every process stop, to send what
 * the flush couldn't before the OS cut the network. Application Backgrounded can't start that job:
 * Segment holds it in memory until its settings request returns. Events recorded with no screen get a job
 * too, since the periodic flush only runs in the foreground there.
 */
internal class ApplicationLifecyclePlugin(
    private val flushOnProcessStop: Boolean = false,
    private val processStops: ProcessStops = SDKComponent.processStops,
    private val backgroundFlushScheduler: BackgroundFlushScheduler? = SDKComponent.backgroundFlushScheduler,
    private val isInForeground: () -> Boolean = ::isAppInForeground
) : EventPlugin {
    override lateinit var analytics: Analytics
    override val type: Plugin.Type = Plugin.Type.After

    private val logger = SDKComponent.logger

    @Volatile
    private var processStopObservation: AutoCloseable? = null

    override fun setup(analytics: Analytics) {
        super.setup(analytics)
        if (flushOnProcessStop || backgroundFlushScheduler != null) {
            processStopObservation?.close()
            processStopObservation = processStops.observe {
                // A disabled instance handles no events, so it has nothing to flush
                if (analytics.enabled) {
                    if (flushOnProcessStop) flushOnBackground()
                    scheduleJob { scheduleOnAppLeft() }
                }
            }
        }
    }

    override fun track(payload: TrackEvent): BaseEvent? {
        // Flush events when app backgrounds to send before Android 15+ network restrictions apply
        if (!flushOnProcessStop && payload.event == EventNames.APPLICATION_BACKGROUNDED) {
            flushOnBackground()
        } else if (backgroundFlushScheduler != null && payload.event != EventNames.DEVICE_UPDATE && !isInForeground()) {
            // Not for device updates or identify calls, which the SDK or the app can repeat each time a push starts the process
            scheduleJob { scheduleForEventWithNoScreen() }
        }
        return super.track(payload)
    }

    override fun shutdown() {
        // The process lifecycle outlives this instance
        processStopObservation?.close()
        processStopObservation = null
        super.shutdown()
    }

    private fun scheduleJob(schedule: BackgroundFlushScheduler.() -> Unit) {
        val scheduler = backgroundFlushScheduler ?: return
        with(analytics) {
            analyticsScope.launch(analyticsDispatcher) { scheduler.schedule() }
        }
    }

    private fun flushOnBackground() {
        logger.debug("App backgrounded, flushing events queue")
        DataPipelinesLogTail.decision("sdk.flush") { listOf("why" to "app_backgrounded") }
        analytics.flush()
    }
}
