package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.Storage
import com.segment.analytics.kotlin.core.parseFilePaths
import com.segment.analytics.kotlin.core.platform.EventPipeline
import com.segment.analytics.kotlin.core.platform.plugins.logger.log
import com.segment.analytics.kotlin.core.platform.policies.FlushPolicy
import io.customer.datapipelines.di.uploadFailureStore
import io.customer.datapipelines.handoff.DataPipelinesLogTail
import io.customer.datapipelines.util.isOnline
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.di.clock
import io.customer.sdk.core.util.Clock
import kotlin.math.min
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/**
 * Segment's [EventPipeline], with its view of queued batch files gated by [UploadGateStorage]
 * so failing uploads back off instead of retrying every queued file on every flush.
 */
internal class CustomerIOEventPipeline(
    analytics: Analytics,
    logTag: String,
    apiKey: String,
    flushPolicies: List<FlushPolicy>,
    apiHost: String
) : EventPipeline(analytics, logTag, apiKey, flushPolicies, apiHost) {
    // Segment 1.25+ reads storage from EventPipeline's constructor, before this class's fields are
    // set, so until then the getter returns Segment's own storage. A plain lazy override throws there.
    private val gate: Lazy<UploadGateStorage>? = lazy {
        val failureStore = SDKComponent.uploadFailureStore
        UploadGateStorage(
            analytics.storage,
            SDKComponent.clock,
            savedFailures = failureStore.getFailureCount(apiKey),
            onFailuresChanged = { failureStore.setFailureCount(apiKey, it) },
            onBackoff = { delayMillis ->
                analytics.log("$logTag no batch uploaded, next attempt ${delayMillis / 1000} s after that one")
            },
            isOnline = { SDKComponent.android().applicationContext.isOnline() }
        )
    }

    override val storage: Storage
        get() = gate?.value ?: super.storage

    /**
     * Flushes and returns what the flush found queued. A flush starts once the uploads of the one before
     * it have ended, so the answer also tells how those went. With [isCheck] it uploads nothing itself.
     */
    suspend fun flushAndCheckQueue(isCheck: Boolean): QueueState {
        val gate = checkNotNull(gate).value
        if (isCheck) gate.isNextReadCheck = true
        val (earlierRead, _) = gate.lastRead.value
        flush()
        return gate.lastRead.first { (read, _) -> read > earlierRead }.second
    }
}

/** What a flush found queued: nothing, batches it can send, batches that have to wait, or one it can retry. */
internal enum class QueueState { EMPTY, HEALTHY, BACKOFF, RETRY }

/**
 * Forwards everything to [storage] except the list of queued batch files, which the pipeline
 * reads once per flush and then tries to upload in full. If none of the files a flush was given
 * left the queue, every upload failed, so:
 * - flushes see no files until the backoff ends, then one queued file;
 * - once a flush gets a file out, flushes see every file again;
 * - if the phone was offline for the last attempt and is online now, the backoff ends early and starts over. A
 *   failure with a connection means the server is down or its host is blocked, so then the backoff always holds.
 * A flush that starts failing still tries every file once; the backoff starts after it.
 * [savedFailures] carries the failure count across app restarts: when it's above 0, the first
 * flush sends one file instead of the whole queue. While failing, the count is saved before each
 * one-file retry and cleared as soon as a file uploads, so a restart in between sees the outcome.
 * The first failure after a healthy run is saved only when the next flush notices it.
 */
internal class UploadGateStorage(
    private val storage: Storage,
    private val clock: Clock,
    savedFailures: Int = 0,
    private val onFailuresChanged: (count: Int) -> Unit = {},
    private val random: Random = Random.Default,
    private val onBackoff: (delayMillis: Long) -> Unit = {},
    private val isOnline: () -> Boolean = { true }
) : Storage by storage {
    // Only read and written by the pipeline's upload loop, one flush at a time
    private var handedOut: Set<String> = emptySet()
    private var handedOutAtMillis = 0L
    private var wasOnlineAtHandOut = true
    private var consecutiveFailures = savedFailures
    private var lastSavedFailures = savedFailures
    private var nextAttemptAtMillis = 0L

    /** Makes the next read hand out no files, so its flush uploads nothing and only [lastRead] changes. */
    @Volatile
    var isNextReadCheck = false

    /** The number of times the queue was read, and what the last read found. */
    val lastRead = MutableStateFlow(0 to QueueState.EMPTY)

    override fun read(key: Storage.Constants): String? {
        val value = storage.read(key)
        if (key != Storage.Constants.Events) return value

        val files = parseFilePaths(value)
        if (handedOut.isNotEmpty()) {
            if (files.containsAll(handedOut)) onFailure() else onSuccess()
        }

        val now = clock.elapsedRealtime()
        val isOnline = isOnline()
        val isBackOnline = isOnline && !wasOnlineAtHandOut
        val state = when {
            files.isEmpty() -> QueueState.EMPTY
            consecutiveFailures == 0 -> QueueState.HEALTHY
            now < nextAttemptAtMillis && !isBackOnline -> QueueState.BACKOFF
            else -> QueueState.RETRY
        }
        val (readCount, stateBefore) = lastRead.value
        if (isNextReadCheck) {
            isNextReadCheck = false
            handedOut = emptySet()
            // Right after a retry that worked, the rest still waits for a later flush
            val isRecovering = state == QueueState.HEALTHY && stateBefore == QueueState.RETRY
            lastRead.value = readCount + 1 to if (isRecovering) QueueState.BACKOFF else state
            return ""
        }
        val allowed = when (state) {
            QueueState.EMPTY, QueueState.BACKOFF -> emptyList()
            QueueState.HEALTHY -> files
            // Any queued file, so one batch the server keeps failing can't hold back the rest
            // Saved as failed before the retry, so a process killed before the next flush keeps it
            QueueState.RETRY -> listOf(files.random(random)).also {
                if (isBackOnline) consecutiveFailures = 0
                save(consecutiveFailures + 1)
            }
        }
        DataPipelinesLogTail.decision("upload.gate") {
            listOf("queued" to files.size.toString(), "allowed" to allowed.size.toString(), "why" to state.name.lowercase())
        }
        handedOut = allowed.toSet()
        handedOutAtMillis = now
        if (allowed.isNotEmpty()) wasOnlineAtHandOut = isOnline
        lastRead.value = readCount + 1 to state
        return allowed.joinToString(",")
    }

    // Segment removes a file once it is uploaded, rejected or missing; treated as success like read() does
    override fun removeFile(filePath: String): Boolean {
        val removed = storage.removeFile(filePath)
        if (filePath in handedOut) onSuccess()
        return removed
    }

    private fun onSuccess() {
        consecutiveFailures = 0
        save(0)
    }

    private fun onFailure() {
        consecutiveFailures++
        save(consecutiveFailures)
        val delay = backoffMillis(consecutiveFailures)
        // Counted from the failed attempt, not from this later flush
        nextAttemptAtMillis = handedOutAtMillis + delay
        onBackoff(delay)
    }

    private fun save(count: Int) {
        if (count == lastSavedFailures) return
        lastSavedFailures = count
        onFailuresChanged(count)
    }

    private fun backoffMillis(failures: Int): Long {
        val exponential = BASE_BACKOFF_MILLIS * (1L shl min(failures - 1, 16))
        val capped = min(exponential, MAX_BACKOFF_MILLIS)
        // Up to 10% jitter so devices don't retry in step after an outage
        return capped + (random.nextDouble() * capped * 0.1).toLong()
    }

    companion object {
        private const val BASE_BACKOFF_MILLIS = 30_000L
        private const val MAX_BACKOFF_MILLIS = 5 * 60 * 1000L
    }
}
