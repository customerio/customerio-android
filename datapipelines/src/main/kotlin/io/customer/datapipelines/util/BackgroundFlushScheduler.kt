package io.customer.datapipelines.util

import android.app.ActivityManager
import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.BackoffPolicy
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
    // How an event schedules the next job, null while one is waiting in this process. The first one joins a job
    // left by an earlier process. Later ones follow a job that started and may have sent its events already.
    private val nextEventPolicy = AtomicReference<ExistingWorkPolicy?>(ExistingWorkPolicy.KEEP)

    /** Starts right away, so an upload already under way keeps its network. */
    fun scheduleOnAppLeft() {
        nextEventPolicy.set(null)
        enqueue(ExistingWorkPolicy.REPLACE, delaySeconds = 0)
    }

    /** Waits [EVENTS_DELAY_SECONDS] first, so events recorded in that time go in one send. */
    fun scheduleForEventWithNoScreen() {
        val policy = nextEventPolicy.getAndSet(null) ?: return
        enqueue(policy, EVENTS_DELAY_SECONDS)
    }

    fun onJobStarted() {
        nextEventPolicy.set(ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    private fun enqueue(policy: ExistingWorkPolicy, delaySeconds: Long) {
        // Not set up by the app yet, so the next event tries again
        val workManager = workManagerProvider.getWorkManagerIfInitialized() ?: return nextEventPolicy.set(ExistingWorkPolicy.KEEP)
        val workRequest = OneTimeWorkRequestBuilder<BackgroundFlushWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, RETRY_DELAY_SECONDS, TimeUnit.SECONDS)
            .addTag(WORK_MANAGER_TAG_CIO)
            .build()
        workManager.enqueueUniqueWork(WORK_NAME, policy, workRequest)
    }

    internal companion object {
        const val WORK_NAME = "cio-background-flush"
        const val WORK_MANAGER_TAG_CIO = "cio-requests"
        const val EVENTS_DELAY_SECONDS = 30L

        // Doubles like the upload backoff, and is a little longer than its first 30 to 33 seconds
        const val RETRY_DELAY_SECONDS = 40L
    }
}

/** Asks the running SDK to flush until the queue is empty. It never uploads by itself, so nothing is sent twice. */
internal class BackgroundFlushWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    // The periodic flush uses the same check, so the job leaves the queue only to a running one. The OS alone isn't
    // enough here: it also reports the foreground with no screen open, such as while the launcher shows the app's widget.
    private val foregroundState: AppForegroundState = ProcessLifecycleForegroundState()

    override suspend fun doWork(): Result {
        val logger = SDKComponent.dataPipelinesLogger
        // Null when WorkManager started the process and the app sets up the SDK from JavaScript or Dart
        val analytics = (SDKComponent.getOrNull<DataPipeline>() as? CustomerIO)?.analytics
        val destination = analytics?.find(CustomerIODestination::class)
        if (destination == null) {
            logger.logBackgroundFlushSkipped()
            return Result.success()
        }
        // The app was opened before the job started. There the periodic flush sends the queue.
        if (foregroundState.isInForeground()) return Result.success()
        logger.logBackgroundFlushStarted()

        val state = withTimeoutOrNull(SEND_TIMEOUT_MILLIS) {
            try {
                analytics.awaitHeldEvents()
            } finally {
                // Only now, as this job also sends what was held. Otherwise an event the app records in every new
                // process would add another job, which starts the next process.
                SDKComponent.backgroundFlushScheduler?.onJobStarted()
            }
            var state: QueueState
            // Each flush waits for the one before it, the app's own included, so it sends only what that one left
            do {
                state = destination.flushAndCheckQueue()
            } while ((state == QueueState.HEALTHY || state == QueueState.RETRY) && !foregroundState.isInForeground())
            state
        }
        val isDone = state == QueueState.EMPTY || foregroundState.isInForeground()
        logger.logBackgroundFlushFinished(isDone)
        return if (isDone || runAttemptCount >= MAX_RETRIES) Result.success() else Result.retry()
    }

    /** Segment keeps events in memory until its settings request returns, then queues them one by one. */
    private suspend fun Analytics.awaitHeldEvents() {
        if (isRunning()) return
        while (!isRunning()) delay(SETTINGS_POLL_MILLIS)
        delay(SETTINGS_POLL_MILLIS)
    }

    private suspend fun Analytics.isRunning(): Boolean = store.currentState(System::class)?.running == true

    internal companion object {
        const val SEND_TIMEOUT_MILLIS = 45_000L
        const val SETTINGS_POLL_MILLIS = 1_000L

        // About 20 minutes in all. WorkManager also counts a run that lost its connection.
        const val MAX_RETRIES = 5
    }
}

/**
 * True from the moment the first screen is opening, when the OS already reports the foreground and the process
 * lifecycle hasn't started yet. A process started by a push or a job has a lower importance, unless the app on top
 * is bound to it.
 */
internal fun isAppInForeground(): Boolean {
    // Read first: a system call for every event isn't needed while the app is open
    if (ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return true
    val process = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
    return process.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
}
