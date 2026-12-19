package io.customer.geofence.replay

import android.os.SystemClock
import io.customer.geofence.GeofenceCrossingPipeline
import io.customer.geofence.GeofenceForegroundCoordinator
import io.customer.geofence.GeofenceServices
import io.customer.geofence.polygon.PolygonPassiveReceiver
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.robolectric.shadows.ShadowSystemClock

/**
 * Feeds a scenario's inputs into a composed SDK in recorded order, each through the door the OS or
 * host app uses. Network and Play Services calls park on [ReplayBoundaryGate] until their recorded
 * moments, so the recording decides how far the SDK has got when each input arrives.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class ReplayRunner(
    private val gate: ReplayBoundaryGate,
    private val scheduler: TestCoroutineScheduler,
    private val api: ReplayApiService,
    private val registrar: ReplayRegistrar,
    private var runtime: Runtime,
    private val reenterProcess: () -> Runtime,
    private val initializeModule: (Runtime) -> Unit,
    private val identifyUser: (Runtime) -> Unit,
    private val restoreBoot: (Runtime) -> Unit,
    private val identity: MutableIdentity,
    private val freshFix: ReplayPolygonFreshFixSource,
    private val locationModule: ReplayLocationServices,
    private val assertDelivery: (ScenarioRecord) -> String? = { "delivery.queued has no outbox assertion seam" }
) {
    /** Process-local consumers change on relaunch; the recorded clock and OS ports do not. */
    data class Runtime(
        val scope: CoroutineScope,
        val pipeline: GeofenceCrossingPipeline,
        val services: GeofenceServices,
        val foreground: GeofenceForegroundCoordinator
    )

    /** A stimulus the scenario carries that this composition has nowhere to put. */
    data class Unsupported(val ev: String, val at: Double)

    /**
     * [unanswered]: recorded `polygon.freshfix.received` times no open request was waiting for, i.e.
     * a request the replay never made (unlike [unsupported], a missing seam).
     */
    data class Result(
        val unsupported: List<Unsupported>,
        val unanswered: List<Double> = emptyList(),
        val assertionFailures: List<String> = emptyList()
    )

    /** Last recorded position. Not read: identify passes no position (see `identity.changed`). */
    private var lastFix: Pair<Double, Double>? = null

    /** Drive time the coroutine scheduler has been carried to. */
    private var pumpedThrough: Double = 0.0

    suspend fun run(scenario: Scenario): Result {
        // The SDK ages fixes on SystemClock and they are stamped on this clock; start both on one
        // origin.
        gate.clock.uptimeBaseMillis = maxOf(gate.clock.uptimeBaseMillis, SystemClock.elapsedRealtime())
        syncSystemClock()

        val unsupported = mutableListOf<Unsupported>()
        val unanswered = mutableListOf<Double>()
        val assertionFailures = mutableListOf<String>()
        var processStarted = false

        // Queued up front, not on the timeline: a fixture's `at` is its release time (see
        // ReplayApiService).
        scenario.given
            .filter { it.ev == "fixture.api.fetch" }
            .sortedBy { it.at }
            .forEach { api.enqueue(it) }

        registrar.loadAnswerTimes(
            added = scenario.records.filter { it.ev == "registration.added" }.map { it.at },
            removed = scenario.records.filter { it.ev == "registration.removed" }.map { it.at },
            cleared = scenario.records.filter { it.ev == "registration.cleared" }.map { it.at }
        )

        val timeline = scenario.records.filter {
            it.kind == Scenario.Kind.WHEN || (it.kind == Scenario.Kind.THEN && it.ev == ReplayDeliveryAssertions.EVENT)
        }
        for (record in timeline) {
            gate.advanceTo(record.at) { pump() }
            // The gate reaches `record.at` after its last pump, so pump again: work due by then
            // runs first.
            pump()
            if (record.kind == Scenario.Kind.THEN) {
                assertDelivery(record)?.let(assertionFailures::add)
                continue
            }
            // A suspended app takes no input. Queuing one for resume would misdate it, so it is
            // reported, not delivered.
            if (gate.suspended && record.ev !in EXECUTION_STARTS) {
                unsupported.add(Unsupported(record.ev, record.at))
                continue
            }
            when (record.ev) {
                "process.start" -> {
                    // Clocks first: a process started while suspended begins at the current time.
                    // The closing pump runs the old coroutines' cancellation, which withdraws
                    // their held answers.
                    if (gate.suspended) resumeRuntime()
                    if (processStarted) {
                        locationModule.onProcessRestarted()
                        runtime = reenterProcess()
                    }
                    processStarted = true
                }

                "module.init" -> {
                    if (record.string("launch") in listOf(null, "app_start")) {
                        initializeModule(runtime)
                    } else {
                        unsupported.add(Unsupported(record.ev, record.at))
                    }
                }

                "module.wake" -> {
                    if (record.string("launch") == "boot_restore") {
                        restoreBoot(runtime)
                    } else {
                        unsupported.add(Unsupported(record.ev, record.at))
                    }
                }

                // Real external inputs this composition does not model; accepted as no-ops.
                "permission.changed", "os.error" -> Unit

                "app.foreground" -> runtime.foreground.onForeground()

                // Host background cancellation is not modeled by this composition. Backgrounding
                // never suspends execution; only `app.suspend` does.
                "app.background" -> Unit

                "app.suspend" -> gate.suspendExecution()

                "app.resume" ->
                    if (gate.suspended) {
                        resumeRuntime()
                        // Answers that came due while suspended arrive now, in recorded order.
                        gate.advanceTo(gate.virtualNow()) { pump() }
                    } else {
                        unsupported.add(Unsupported(record.ev, record.at))
                    }

                "identity.changed" -> {
                    val signedIn = record.boolean("ok") ?: true
                    if (signedIn) {
                        identity.userId = REPLAY_USER_ID
                        identifyUser(runtime)
                    } else {
                        identity.userId = null
                        locationModule.onSignedOut()
                        runtime.services.onUserSignedOut()
                    }
                }

                "location.fix" -> {
                    val lat = record.double("lat")
                    val lon = record.double("lon")
                    if (lat != null && lon != null) {
                        lastFix = lat to lon
                        // Only `prov=bus` is a fix the Location module delivered. Other sources are
                        // reads the SDK made, and feeding one back would invent a location update.
                        if (record.string("prov") == ARRIVAL_FIX_SOURCE) {
                            locationModule.onFixDelivered(lat, lon)
                            runtime.services.onLocationAcquired(lat, lon)
                        }
                    }
                }

                "os.callback" -> {
                    val crossing = record.toCrossing(gate.clock.currentTimeSeconds(), gate.clock.elapsedRealtime())
                    crossing.latitude?.let { lat ->
                        crossing.longitude?.let { lon -> lastFix = lat to lon }
                    }
                    // On the geofence scope: the pipeline removes orphans inline, so on the runner's
                    // coroutine it would park the runner on a boundary only the runner can open.
                    val receivingProcess = runtime
                    receivingProcess.scope.launch { receivingProcess.pipeline.handle(crossing) }
                }

                // `triggeringFix` dates it from the recorded age, so the same cached fix the
                // callback carried keeps the same `elapsedRealtimeNanos`.
                "polygon.freshfix.received" ->
                    record.triggeringFix(gate.clock.elapsedRealtime())?.let { fix ->
                        if (!freshFix.deliver(fix)) unanswered.add(record.at)
                    }

                // A passively observed fix, on the geofence scope as `PolygonPassiveReceiver` runs it.
                "polygon.passive.received" ->
                    record.triggeringFix(gate.clock.elapsedRealtime())?.let { fix ->
                        runtime.scope.launch { PolygonPassiveReceiver().handleFix(fix) }
                    }

                // The re-check requests its own fix, so the fix it logs is an answer, not a stimulus.
                "polygon.recheck.ran" -> Unit

                else -> unsupported.add(Unsupported(record.ev, record.at))
            }
            pump()
        }

        // So decisions still in flight when the capture ended are graded rather than lost.
        gate.releaseAll { pump() }
        pump()
        return Result(unsupported, unanswered, assertionFailures)
    }

    /**
     * The gate advances [VirtualClock], but `runCurrent()` drains only what is due on the scheduler's
     * own clock, so the scheduler advances by the same amount; otherwise a `delay()` never resumes.
     */
    private fun pump() {
        // Suspended: nothing runs and the scheduler stands still (see [resumeRuntime]).
        if (gate.suspended) return
        val now = gate.virtualNow()
        val advanceMillis = ((now - pumpedThrough) * 1000).toLong()
        // `advanceTimeBy` stops short of the instant it lands on; `runCurrent` takes what is due there.
        // Whole milliseconds only, so sub-millisecond gaps accumulate instead of rounding to zero.
        if (advanceMillis > 0) {
            scheduler.advanceTimeBy(advanceMillis)
            pumpedThrough += advanceMillis / 1000.0
        }
        syncSystemClock()
        scheduler.runCurrent()
    }

    /**
     * Ends a suspension, clocks first, so answers that came due meanwhile read resume time.
     *
     * Narrow model: delays are monotonic, as in Android deep sleep, where Handler and coroutine
     * `delay` follow uptime/CLOCK_MONOTONIC while wall time and `elapsedRealtime` keep counting.
     * The scheduler skips the suspended gap: a pending delay keeps its remaining time, and any
     * delay scheduled from here starts at resume. Catching up with `advanceTimeBy` would run each
     * overdue task, and every retry it schedules, at pre-resume deadlines. Freezer-style overdue
     * firing, where uptime keeps counting, is not modeled.
     */
    private fun resumeRuntime() {
        gate.resumeExecution()
        pumpedThrough = gate.virtualNow()
        syncSystemClock()
    }

    /**
     * The SDK ages fixes and times polygon-approach sessions on SystemClock, not the injected `Clock`.
     * Left behind, every replayed fix would read hours old and the polygon path would drop it.
     */
    private fun syncSystemClock() {
        val target = gate.clock.elapsedRealtime()
        val now = SystemClock.elapsedRealtime()
        if (target > now) ShadowSystemClock.advanceBy(Duration.ofMillis(target - now))
    }

    /** The identity the host app would have set. */
    internal class MutableIdentity {
        var userId: String? = null
    }

    private companion object {
        // Not the recorded user: captures carry no identifier.
        const val REPLAY_USER_ID = "replay-user"

        // `GeofenceLogTail.FixSource` has no member for it: `GeofenceLogger` logs it as a literal.
        const val ARRIVAL_FIX_SOURCE = "bus"

        /** A suspended app takes only these: one resumes it, the other replaces its process. */
        val EXECUTION_STARTS = setOf("app.resume", "process.start")
    }
}
