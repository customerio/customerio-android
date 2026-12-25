package io.customer.datapipelines.plugins

import com.segment.analytics.kotlin.core.Storage
import io.customer.commontest.core.JUnit5Test
import io.customer.datapipelines.testutils.utils.decisionLines
import io.customer.sdk.core.util.Clock
import io.mockk.every
import io.mockk.mockk
import kotlin.random.Random
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

class UploadGateStorageTest : JUnit5Test() {
    private val queue = mutableListOf<String>()
    private var now = 1_000L
    private var isOnline = true
    private val backoffs = mutableListOf<Long>()
    private val probeIndexes = ArrayDeque<Int>()

    private val storage = mockk<Storage>(relaxed = true).also {
        every { it.read(Storage.Constants.Events) } answers { queue.joinToString(", ") }
        every { it.read(Storage.Constants.UserId) } returns "user-1"
    }
    private val clock = mockk<Clock>().also {
        every { it.elapsedRealtime() } answers { now }
    }

    // No jitter; picks probe files from probeIndexes (first file when empty)
    private val random = object : Random() {
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextInt(until: Int): Int = probeIndexes.removeFirstOrNull() ?: 0
    }
    private val savedCounts = mutableListOf<Int>()
    private val gate = gate()

    private fun gate(savedFailures: Int = 0) = UploadGateStorage(
        storage,
        clock,
        savedFailures = savedFailures,
        onFailuresChanged = { savedCounts += it },
        random = random,
        onBackoff = { backoffs += it },
        isOnline = { isOnline }
    )

    private fun flushSees(): List<String> = gate.read(Storage.Constants.Events)?.split(',')?.filter { it.isNotBlank() } ?: emptyList()

    private fun failOnce() {
        flushSees()
        flushSees()
    }

    @Test
    fun read_givenOtherKey_expectForwardedUnchanged() {
        gate.read(Storage.Constants.UserId) shouldBeEqualTo "user-1"
    }

    @Test
    fun read_givenNoFailures_expectEveryFile() {
        queue += listOf("f1", "f2", "f3")

        flushSees() shouldBeEqualTo listOf("f1", "f2", "f3")
        queue.clear()
        queue += "f4"
        flushSees() shouldBeEqualTo listOf("f4")
        backoffs shouldBeEqualTo emptyList()
    }

    @Test
    fun read_givenSomeFilesUploaded_expectNoBackoff() {
        queue += listOf("f1", "f2", "f3")
        flushSees()
        queue.remove("f2")

        flushSees() shouldBeEqualTo listOf("f1", "f3")
        backoffs shouldBeEqualTo emptyList()
    }

    @Test
    fun read_givenNoFileUploaded_expectNoFilesUntilBackoffEndsThenOne() {
        queue += listOf("f1", "f2")
        flushSees()

        now += 1_000
        flushSees() shouldBeEqualTo emptyList()
        backoffs shouldBeEqualTo listOf(30_000L)

        // Backoff counts from the failed attempt at 1_000
        now = 1_000 + 29_999
        flushSees() shouldBeEqualTo emptyList()
        now = 1_000 + 30_000
        flushSees() shouldBeEqualTo listOf("f1")
    }

    @Test
    fun read_givenOfflineForTheLastAttemptsAndOnlineNow_expectOneFileBeforeTheBackoffEnds() {
        queue += listOf("f1", "f2")
        isOnline = false
        repeat(4) {
            failOnce()
            now += backoffs.last()
        }
        failOnce()
        flushSees() shouldBeEqualTo emptyList()

        isOnline = true
        flushSees() shouldBeEqualTo listOf("f1")

        // That one failed with a connection, so the backoff holds, from its first delay
        flushSees() shouldBeEqualTo emptyList()
        backoffs.last() shouldBeEqualTo 30_000L
    }

    @Test
    fun read_givenFailureWhileOnlineThenOfflineForAMoment_expectBackoffKept() {
        queue += "f1"
        failOnce()

        isOnline = false
        flushSees() shouldBeEqualTo emptyList()
        isOnline = true
        flushSees() shouldBeEqualTo emptyList()
    }

    @Test
    fun read_givenOfflineThenUploadedOnceOnline_expectEveryFileAndNoSavedFailures() {
        queue += listOf("f1", "f2", "f3")
        isOnline = false
        failOnce()

        isOnline = true
        flushSees() shouldBeEqualTo listOf("f1")
        queue.remove("f1")

        flushSees() shouldBeEqualTo listOf("f2", "f3")
        savedCounts.last() shouldBeEqualTo 0
    }

    @Test
    fun read_givenCheck_expectNoFilesAndWhatIsQueued() {
        fun check(): QueueState {
            gate.isNextReadCheck = true
            flushSees() shouldBeEqualTo emptyList()
            return gate.lastRead.value.second
        }

        check() shouldBeEqualTo QueueState.EMPTY
        queue += listOf("f1", "f2")
        check() shouldBeEqualTo QueueState.HEALTHY
        failOnce()
        check() shouldBeEqualTo QueueState.BACKOFF
        now += backoffs.last()
        check() shouldBeEqualTo QueueState.RETRY

        flushSees() shouldBeEqualTo listOf("f1")
        queue.remove("f1")
        // The retry worked, and the rest waits for a later flush
        check() shouldBeEqualTo QueueState.BACKOFF
        check() shouldBeEqualTo QueueState.HEALTHY
    }

    @Test
    fun read_givenNextFlushAfterBackoffAlreadyEnded_expectProbeOnThatFlush() {
        queue += listOf("f1", "f2")
        flushSees()

        now += 60 * 60 * 1000L
        flushSees() shouldBeEqualTo listOf("f1")
    }

    @Test
    fun read_givenRepeatedFailures_expectBackoffDoublesUpToFiveMinutes() {
        queue += "f1"
        flushSees()
        repeat(6) {
            flushSees()
            now += backoffs.last()
            flushSees()
        }

        backoffs shouldBeEqualTo listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L)
    }

    @Test
    fun read_givenProbeUploaded_expectEveryFileAndBackoffReset() {
        queue += listOf("f1", "f2", "f3")
        failOnce()
        now += backoffs.last()
        flushSees() shouldBeEqualTo listOf("f1")
        queue.remove("f1")

        flushSees() shouldBeEqualTo listOf("f2", "f3")
        flushSees()
        backoffs.last() shouldBeEqualTo 30_000L
    }

    @Test
    fun read_givenOneFileKeepsFailing_expectOtherFilesStillProbed() {
        queue += listOf("bad", "f2")
        failOnce()
        now += backoffs.last()
        probeIndexes += listOf(0, 1)
        flushSees() shouldBeEqualTo listOf("bad")

        flushSees()
        now += backoffs.last()
        flushSees() shouldBeEqualTo listOf("f2")
        queue.remove("f2")

        flushSees() shouldBeEqualTo listOf("bad")
    }

    @Test
    fun read_givenHealthyFlushes_expectNothingSaved() {
        queue += listOf("f1", "f2")
        flushSees()
        queue.clear()
        queue += "f3"
        flushSees()
        queue.clear()
        flushSees()

        savedCounts shouldBeEqualTo emptyList()
    }

    @Test
    fun read_givenFailuresThenUpload_expectCountSavedThenCleared() {
        queue += listOf("f1", "f2")
        failOnce()
        now += backoffs.last()
        flushSees()
        flushSees()
        now += backoffs.last()
        flushSees()
        queue.remove("f1")
        flushSees()

        // 3 is saved before the retry that then uploads
        savedCounts shouldBeEqualTo listOf(1, 2, 3, 0)
    }

    @Test
    fun removeFile_givenFileNotHandedOut_expectCountKept() {
        queue += listOf("f1", "f2")
        val restarted = gate(savedFailures = 2)
        restarted.read(Storage.Constants.Events)

        restarted.removeFile("f2")

        savedCounts shouldBeEqualTo listOf(3)
    }

    @Test
    fun removeFile_givenRetryUploads_expectCountClearedBeforeNextFlush() {
        queue += listOf("f1", "f2")
        val restarted = gate(savedFailures = 2)
        restarted.read(Storage.Constants.Events)

        restarted.removeFile("f1")

        savedCounts shouldBeEqualTo listOf(3, 0)
    }

    @Test
    fun read_givenSavedFailuresAndProbeFails_expectBackoffContinuesFromSavedCount() {
        queue += listOf("f1", "f2")
        val restarted = gate(savedFailures = 2)
        restarted.read(Storage.Constants.Events)

        restarted.read(Storage.Constants.Events) shouldBeEqualTo ""
        backoffs shouldBeEqualTo listOf(120_000L)
        // Saved before the retry, so a restart during it already counts it as failed
        savedCounts shouldBeEqualTo listOf(3)
    }

    @Test
    fun read_givenSavedFailuresAndProbeUploads_expectWholeQueueAndCountCleared() {
        queue += listOf("f1", "f2", "f3")
        val restarted = gate(savedFailures = 2)
        restarted.read(Storage.Constants.Events) shouldBeEqualTo "f1"
        queue.remove("f1")

        restarted.read(Storage.Constants.Events) shouldBeEqualTo "f2,f3"
        savedCounts shouldBeEqualTo listOf(3, 0)
    }

    @Test
    fun read_givenLogTailOn_expectOneDecisionLinePerQueueReadWithWhy() {
        val lines = decisionLines(logTailOn = true) {
            flushSees() // nothing queued
            queue += listOf("f1", "f2")
            flushSees() // healthy: every file
            flushSees() // neither left the queue: a failure, so the backoff starts
            now += 29_999
            flushSees() // still backing off
            now += 1
            flushSees() // backoff over: one file
            queue.remove("f1")
            flushSees() // it uploaded: healthy again
            gate.read(Storage.Constants.UserId) // another key: no line
        }

        lines shouldBeEqualTo listOf(
            "SDK decision || ev=upload.gate io=decision queued=0 allowed=0 why=empty",
            "SDK decision || ev=upload.gate io=decision queued=2 allowed=2 why=healthy",
            "SDK decision || ev=upload.gate io=decision queued=2 allowed=0 why=backoff",
            "SDK decision || ev=upload.gate io=decision queued=2 allowed=0 why=backoff",
            "SDK decision || ev=upload.gate io=decision queued=2 allowed=1 why=retry",
            "SDK decision || ev=upload.gate io=decision queued=1 allowed=1 why=healthy"
        )
    }

    @Test
    fun read_givenFailingWithAnEmptyQueue_expectWhyEmpty() {
        queue += "f1"
        failOnce()
        queue.clear()

        val lines = decisionLines(logTailOn = true) { flushSees() }

        lines shouldBeEqualTo listOf("SDK decision || ev=upload.gate io=decision queued=0 allowed=0 why=empty")
    }

    @Test
    fun read_givenLogTailOff_expectNoDecisionLine() {
        queue += listOf("f1", "f2")

        val lines = decisionLines(logTailOn = false) {
            failOnce()
            now += 30_000
            flushSees()
        }

        lines shouldBeEqualTo emptyList()
    }
}
