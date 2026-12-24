package io.customer.datapipelines.util

import android.content.Context
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkerParameters
import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.System
import io.customer.datapipelines.di.backgroundFlushScheduler
import io.customer.datapipelines.di.dataPipelinesLogger
import io.customer.datapipelines.plugins.CustomerIODestination
import io.customer.datapipelines.plugins.QueueState
import io.customer.sdk.CustomerIO
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.pipeline.DataPipeline
import io.customer.sdk.core.util.CustomerIOWorkManagerProvider
import io.customer.sdk.core.util.isProcessInForeground
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Schedules a job that sends queued events while the app has no screen. Android 15+ cuts an app's network
 * seconds after it is left, but gives a job network access, and holds the job until there is a connection.
 * Call it off the main thread, as the first use of WorkManager can initialize it.
 */
internal class BackgroundFlushScheduler(private val workManagerProvider: CustomerIOWorkManagerProvider) {
    // How to schedule the next job for events, null while one is waiting in this process. The first one joins a
    // job left by an earlier process. Later ones follow a job that started and may have sent its events already.
    private val nextEventsJob = AtomicReference<ExistingWorkPolicy?>(ExistingWorkPolicy.KEEP)

    /** Starts right away, so an upload already under way keeps its network. */
    fun scheduleOnAppLeft() {
        enqueue(WORK_APP_LEFT, ExistingWorkPolicy.REPLACE, delaySeconds = 0)
    }

    /** Waits [EVENTS_DELAY_SECONDS] first, so events recorded in that time go in one send. */
    fun scheduleForEventWithNoScreen() {
        val policy = nextEventsJob.getAndSet(null) ?: return
        if (!enqueue(WORK_EVENTS, policy, EVENTS_DELAY_SECONDS)) nextEventsJob.compareAndSet(null, policy)
    }

    fun onJobStarted() {
        nextEventsJob.set(ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    private fun enqueue(workName: String, policy: ExistingWorkPolicy, delaySeconds: Long): Boolean {
        val workManager = workManagerProvider.getWorkManagerIfInitialized() ?: return false
        val workRequest = OneTimeWorkRequestBuilder<BackgroundFlushWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .addTag(WORK_MANAGER_TAG_CIO)
            .addTag(WORK_MANAGER_TAG_BACKGROUND_FLUSH)
            .build()
        workManager.enqueueUniqueWork(workName, policy, workRequest)
        return true
    }

    internal companion object {
        const val WORK_APP_LEFT = "cio-background-flush-app-left"
        const val WORK_EVENTS = "cio-background-flush-events"
        const val WORK_MANAGER_TAG_CIO = "cio-requests"
        const val WORK_MANAGER_TAG_BACKGROUND_FLUSH = "cio-background-flush"
        const val EVENTS_DELAY_SECONDS = 30L
    }
}

/** Asks the running SDK to flush until the queue is empty. It never uploads by itself, so nothing is sent twice. */
internal class BackgroundFlushWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val logger = SDKComponent.dataPipelinesLogger
        // Null when WorkManager started the process and the app sets up the SDK from JavaScript or Dart
        val analytics = (SDKComponent.getOrNull<DataPipeline>() as? CustomerIO)?.analytics
        val destination = analytics?.find(CustomerIODestination::class)
        if (destination == null) {
            logger.logBackgroundFlushSkipped()
            return Result.success()
        }
        logger.logBackgroundFlushStarted()
        SDKComponent.backgroundFlushScheduler?.onJobStarted()

        val isSent = withTimeoutOrNull(SEND_TIMEOUT_MILLIS) {
            analytics.awaitHeldEvents()
            // The first connection after the network returns can fail, and Android may run a retry much later
            destination.sendQueue() || run {
                delay(SECOND_TRY_DELAY_MILLIS)
                destination.sendQueue()
            }
        } ?: false
        logger.logBackgroundFlushFinished(isSent)
        return if (isSent || runAttemptCount >= MAX_RETRIES) Result.success() else Result.retry()
    }

    /** Segment keeps events in memory until its settings request returns, then queues them one by one. */
    private suspend fun Analytics.awaitHeldEvents() {
        if (isRunning()) return
        while (!isRunning()) delay(SETTINGS_POLL_MILLIS)
        delay(SETTINGS_POLL_MILLIS)
    }

    private suspend fun Analytics.isRunning(): Boolean = store.currentState(System::class)?.running == true

    /** False when an upload failed. In the foreground the periodic flush takes over again, so this stops. */
    private suspend fun CustomerIODestination.sendQueue(): Boolean {
        // The job only runs with a connection, which the last failures may not have had
        var state = flushAndCheckQueue(ignoreBackoff = true)
        while (state != QueueState.EMPTY && state != QueueState.BACKOFF && !isAppInForeground()) {
            state = flushAndCheckQueue()
        }
        return state != QueueState.BACKOFF
    }

    internal companion object {
        const val SEND_TIMEOUT_MILLIS = 45_000L
        const val SETTINGS_POLL_MILLIS = 1_000L
        const val SECOND_TRY_DELAY_MILLIS = 5_000L
        const val MAX_RETRIES = 2
    }
}

internal fun isAppInForeground(): Boolean =
    isProcessInForeground(ProcessLifecycleOwner.get().lifecycle, countVisibleAsForeground = false)
