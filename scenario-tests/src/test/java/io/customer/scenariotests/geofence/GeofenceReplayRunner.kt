package io.customer.scenariotests.geofence

import android.app.Application
import android.location.Location
import android.os.SystemClock
import io.customer.geofence.GeofenceBootReceiver
import io.customer.geofence.GeofenceBroadcastReceiver
import io.customer.geofence.GeofenceDiagnostics
import io.customer.geofence.GeofenceForegroundCoordinator
import io.customer.geofence.GeofenceLaunchReason
import io.customer.geofence.GeofenceLocationMode
import io.customer.geofence.GeofencePermissionChecker
import io.customer.geofence.GeofenceRegistrar
import io.customer.geofence.api.GeofenceApiService
import io.customer.geofence.di.geofenceApiService
import io.customer.geofence.di.geofenceLogger
import io.customer.geofence.di.geofenceManager
import io.customer.geofence.di.geofenceRegionStore
import io.customer.geofence.di.geofenceServices
import io.customer.geofence.di.geofenceTransitionEmitter
import io.customer.geofence.di.polygonGeofenceServiceController
import io.customer.geofence.polygon.PolygonFreshFixSource
import io.customer.geofence.polygon.PolygonPassiveReceiver
import io.customer.geofence.worker.GeofenceEventScheduler
import io.customer.scenariotests.Emitted
import io.customer.scenariotests.RunMode
import io.customer.scenariotests.SegmentThreads
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.di.clock
import io.customer.sdk.core.di.setupAndroidComponent
import io.customer.sdk.core.util.Clock
import io.customer.sdk.core.util.Logger
import io.customer.sdk.data.store.SecureUserStore
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import org.robolectric.shadows.ShadowSystemClock

internal class GeofenceRunResult(val emitted: List<Emitted>, val notes: List<String>, val stepCount: Int, val elapsedMs: Long)

/**
 * Runs a [GeofenceScenario] against the geofence module on Robolectric, on live threads: the SDK's
 * dispatchers are the live `IO` and `Default`, counted ([RunMode]), so every one of its five
 * scopes runs as in an app and time passing waits for them. Time is virtual: each step sets the
 * SDK's [Clock] (and SystemClock, which fix ages and the polygon dwell scheduler read) to its `at`,
 * answers the network and Play Services calls the recording answered by then ([LiveBoundaryGate]),
 * feeds the inputs through the doors production uses, and settles. Doubles stand in only for Play
 * Services, the network, the user store, permissions and event delivery, as in geofence's own
 * replay; the composition is the module's production DI.
 */
internal class GeofenceReplayRunner(private val application: Application) {
    private val capture = GeofenceCapture()
    private val notes = linkedSetOf<String>()
    private val clock = ReplayClock()
    private val gate = LiveBoundaryGate(clock)
    private val api = ReplayGeofenceApi(gate)
    private val registrar = ReplayGeofenceRegistrar(gate)
    private val locationServices = ReplayLocationServices()
    private val freshFix = ReplayFreshFixSource()
    private val mode = RunMode(application, SegmentThreads(), delayClock = { clock.elapsedRealtime() })

    // The identity the host app would have set: not the recorded user, captures carry none
    @Volatile
    private var userId: String? = null
    private val userStore: SecureUserStore = mockk(relaxed = true) { every { getUserId() } answers { userId } }

    // Delivery is out of scope, as in geofence's replay: detection and acceptance are graded
    private val scheduler: GeofenceEventScheduler = mockk(relaxed = true)

    // Every recorded drive was captured with permission granted
    private val permissionChecker: GeofencePermissionChecker = mockk(relaxed = true) {
        every { hasRequiredLocationPermissions() } returns true
        every { hasFineLocationPermission() } returns true
        every { isBackgroundDeliveryAvailable() } returns true
    }

    private var processStarted = false
    private var step: GeofenceStep? = null
    private lateinit var foreground: GeofenceForegroundCoordinator

    fun run(scenario: GeofenceScenario): GeofenceRunResult {
        val started = System.nanoTime()
        try {
            scenario.given.filter { it.ev == "fixture.api.fetch" }.sortedBy { it.at }.forEach(api::enqueue)
            fun answers(ev: String) = scenario.records.filter { it.ev == ev }.map { it.at }
            registrar.loadAnswerTimes(answers("registration.added"), answers("registration.removed"), answers("registration.cleared"))

            val steps = scenario.steps
            steps.forEach { current ->
                step = current
                // Answers due before the step, each at its own moment
                val releasedBefore = gate.releaseBefore(current.at) { settle() }
                // Jobs whose delay comes due before the step, each at its own moment, so they don't see its inputs
                val delaysBefore = settleDelaysBefore(current.at)
                // The step's own moment: answers due by its end and its inputs, together and in recorded order
                val answers = gate.takeDueBy(current.end)
                val events = (
                    answers.map { (at, give) -> Triple(at, 0, give) } +
                        current.inputs.map { input -> Triple(input.at, 1) { feed(current, input) } }
                    ).sortedWith(compareBy({ it.first }, { it.second }))
                events.forEach { (at, _, give) ->
                    clock.elapsedSeconds = maxOf(clock.elapsedSeconds, at)
                    syncSystemClock()
                    give()
                }
                clock.elapsedSeconds = maxOf(clock.elapsedSeconds, current.end)
                // An idle step settles only when something came due: an answer, or a job's delay on the replay clock
                when {
                    current.inputs.isNotEmpty() -> settleStep(current)
                    releasedBefore || delaysBefore || answers.isNotEmpty() || mode.delayDueBy(clock.elapsedRealtime()) -> settle()
                }
            }
            // So decisions in flight when the capture ended are graded rather than lost
            gate.releaseAll { settle() }
            settleStep(null)
            gate.abandonedAtEnd.takeIf { it.isNotEmpty() }?.let { println("boundaries still parked at the end: $it") }
            api.fetchAccounting()?.let { notes += it }
            capture.uncaught().forEach { notes += "uncaught: $it" }
            return GeofenceRunResult(capture.emittedSnapshot(), notes.toList(), steps.size, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
        } finally {
            GeofenceDiagnostics.setEnabledForTesting(null)
        }
    }

    private fun feed(step: GeofenceStep, input: GeofenceRecord) {
        val fed = input.ev in FED
        capture.mark(step, input, fed)
        if (!fed) {
            notes += "unsupported input: ${input.ev}"
            return
        }
        runCatching { feedSupported(input) }.onFailure { error -> notes += "s${step.index} ${input.ev} threw ${error.javaClass.simpleName}: ${error.message}" }
    }

    private fun feedSupported(input: GeofenceRecord) {
        when (input.ev) {
            "process.start" -> startProcess()
            "module.init" -> if (input.string("launch") in listOf(null, "app_start")) initializeModule() else notes += "unsupported input: module.init launch=${input.string("launch")}"
            "module.wake" -> if (input.string("launch") == "boot_restore") {
                SDKComponent.geofenceLogger.logModuleWoke(GeofenceLaunchReason.BOOT_RESTORE)
                SDKComponent.scopeProvider.geofenceScope.launch { GeofenceBootReceiver().restore() }
            } else {
                notes += "unsupported input: module.wake launch=${input.string("launch")}"
            }
            // External facts this composition doesn't model, as in geofence's replay
            "permission.changed", "os.error", "app.background", "polygon.recheck.ran" -> Unit
            // As ModuleGeofence's lifecycle observer: off the main thread, on the geofence scope
            "app.foreground" -> SDKComponent.scopeProvider.geofenceScope.launch { foreground.onForeground() }
            "identity.changed" -> if (input.boolean("ok") != false) identify() else signOut()
            "location.fix" -> {
                val lat = input.double("lat")
                val lon = input.double("lon")
                // Only `prov=bus` is a fix the location module delivered; other sources are reads the SDK made
                if (lat != null && lon != null && input.string("prov") == ARRIVAL_FIX_SOURCE) {
                    // As the location module: the fix becomes its last known location before it publishes
                    // the fix (LocationTracker), which is what geofence's anchor reads. Geofence's own replay
                    // never sets it, which leaves identify no anchor however late it runs.
                    locationServices.setLastKnownLocation(lat, lon)
                    // As ModuleGeofence's LocationFixAcquired subscription: on the event bus scope
                    SDKComponent.scopeProvider.eventBusScope.launch { SDKComponent.android().geofenceServices.onLocationAcquired(lat, lon) }
                }
            }
            "os.callback" -> receiveCrossing(input)
            "polygon.freshfix.received" -> input.triggeringFix(clock.elapsedRealtime())?.let { fix ->
                if (!freshFix.deliver(fix)) notes += "recorded fresh fix at ${input.at} answered no open request"
            }
            "polygon.passive.received" -> input.triggeringFix(clock.elapsedRealtime())?.let { fix ->
                SDKComponent.scopeProvider.geofenceScope.launch { PolygonPassiveReceiver().handleFix(fix) }
            }
        }
    }

    /**
     * The OS delivers a crossing: through [GeofenceBroadcastReceiver]'s dispatch (its test seam past
     * `GeofencingEvent`, which can't be built without GMS internals), on a geofence scope of its own
     * as `onReceive` does, so its dispatch budget (`withTimeoutOrNull`, real time on live threads)
     * applies. A dispatch that takes the whole budget is noted.
     */
    private fun receiveCrossing(input: GeofenceRecord) {
        val fix = input.triggeringFix(clock.elapsedRealtime())
        val transition = when (input.string("t")?.lowercase()) {
            "enter" -> GMS_TRANSITION_ENTER
            "exit" -> GMS_TRANSITION_EXIT
            "dwell" -> GMS_TRANSITION_DWELL
            else -> UNSUPPORTED_TRANSITION
        }
        val at = input.at
        SDKComponent.scopeProvider.geofenceScope.launch {
            val startedNs = System.nanoTime()
            GeofenceBroadcastReceiver().dispatchTransition(transition, input.geofenceIds(), input.double("lat"), input.double("lon"), fix)
            val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)
            println("receiver dispatch at $at took $tookMs ms")
            if (tookMs >= DISPATCH_WAIT_BUDGET_MS) notes += "receiver dispatch at $at used its whole budget ($tookMs ms)"
        }
    }

    /** The same launch consumers ModuleGeofence runs, on the geofence scope, without a live location module (as geofence's replay). */
    private fun initializeModule() {
        val android = SDKComponent.android()
        SDKComponent.geofenceLogger.logModuleInitialized(GeofenceLaunchReason.APP_START)
        SDKComponent.scopeProvider.geofenceScope.launch {
            android.geofenceTransitionEmitter.recoverPendingTransitions()
            if (!userStore.getUserId().isNullOrEmpty()) {
                android.polygonGeofenceServiceController.beginUserSessionForCurrentUser()
                val anchor = foreground.anchor()
                android.geofenceServices.onAppLaunch(anchor?.latitude, anchor?.longitude)
                foreground.autoAcquireIfNeeded(anchor)
            }
        }
    }

    /** As ModuleGeofence's UserChangedEvent subscription, on the event bus scope. */
    private fun identify() {
        userId = REPLAY_USER_ID
        val android = SDKComponent.android()
        SDKComponent.scopeProvider.eventBusScope.launch {
            val user = userStore.getUserId()?.takeIf { it.isNotEmpty() } ?: return@launch
            android.polygonGeofenceServiceController.beginUserSession(user)
            val anchor = foreground.anchor()
            android.geofenceServices.onUserIdentified(anchor?.latitude, anchor?.longitude)
            foreground.autoAcquireIfNeeded(anchor)
        }
    }

    /** As ModuleGeofence's ResetEvent subscription, on the event bus scope. */
    private fun signOut() {
        userId = null
        // As the location module's resetContext, which runs before ResetEvent is published
        locationServices.lastKnown = null
        SDKComponent.scopeProvider.eventBusScope.launch { SDKComponent.android().geofenceServices.onUserSignedOut() }
    }

    /**
     * A process starts. The first is a fresh install: a wiped data directory and the OS's WorkManager
     * set up. A later one replaces the process: the SDK's graph is reset and composed again over the
     * same disk.
     */
    private fun startProcess() {
        if (!processStarted) {
            wipeAppData()
            mode.installOs()
            // The SDK ages fixes on SystemClock and this clock stamps them: one origin for both
            clock.uptimeBaseMillis = maxOf(clock.uptimeBaseMillis, SystemClock.elapsedRealtime())
        } else {
            SDKComponent.reset()
        }
        processStarted = true
        compose()
    }

    private fun compose() {
        SDKComponent.overrideDependency<Logger>(capture)
        SDKComponent.overrideDependency<Clock>(clock)
        SDKComponent.overrideDependency<GeofenceApiService>(api)
        mode.installDispatchers()
        val android = SDKComponent.setupAndroidComponent(application)
        android.overrideDependency<GeofenceRegistrar>(registrar)
        android.overrideDependency<GeofenceEventScheduler>(scheduler)
        android.overrideDependency<GeofencePermissionChecker>(permissionChecker)
        android.overrideDependency<SecureUserStore>(userStore)
        android.overrideDependency<PolygonFreshFixSource>(freshFix)
        GeofenceDiagnostics.setEnabledForTesting(true)
        val wrong = listOf(
            "Logger" to (SDKComponent.logger to capture),
            "Clock" to (SDKComponent.clock to clock),
            "GeofenceApiService" to (SDKComponent.geofenceApiService to api),
            "GeofenceRegistrar" to (android.geofenceManager to registrar),
            "SecureUserStore" to (android.secureUserStore to userStore)
        ).filter { (_, pair) -> pair.first !== pair.second }.map { it.first }
        if (wrong.isNotEmpty()) notes += "composition not wired to its doubles: $wrong"
        foreground = GeofenceForegroundCoordinator(
            services = android.geofenceServices,
            secureUserStore = userStore,
            locationServices = locationServices,
            regionStore = android.geofenceRegionStore,
            lastKnownLocation = { locationServices.lastKnown },
            locationMode = GeofenceLocationMode.AUTOMATIC,
            logger = SDKComponent.geofenceLogger,
            dispatchers = SDKComponent.dispatchersProvider
        )
    }

    private fun wipeAppData() {
        val dataDir = application.dataDir
        File(dataDir, "shared_prefs").listFiles()?.forEach { prefs -> application.deleteSharedPreferences(prefs.name.removeSuffix(".xml")) }
        dataDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    /**
     * Settles at each moment a job's initial delay comes due before [at] (replay seconds), so the job
     * runs before the inputs recorded at [at], as on a device. True when one came due.
     */
    private fun settleDelaysBefore(at: Double): Boolean {
        var any = false
        repeat(MAX_DELAY_SETTLES) {
            val due = mode.nextDelayDue() ?: return any
            val dueSeconds = (due - clock.uptimeBaseMillis) / 1000.0
            if (dueSeconds >= at) return any
            clock.elapsedSeconds = maxOf(clock.elapsedSeconds, dueSeconds)
            settle()
            any = true
        }
        notes += "delays still due before $at after $MAX_DELAY_SETTLES settles"
        return any
    }

    private fun settle() {
        syncSystemClock()
        if (!mode.timePasses()) notes += "time never settled in step ${step?.index}"
    }

    /**
     * Settles, then gives the SDK [LATE_MS] to show it still had work going: output after that came
     * from work the runner didn't wait for. After every step with input, and at the end ([current] null).
     */
    private fun settleStep(current: GeofenceStep?) {
        settle()
        val settled = capture.emittedSnapshot().size
        Thread.sleep(LATE_MS)
        val late = capture.emittedSnapshot().drop(settled).filter { !it.isMarker }
        val where = current?.let { "step ${it.index} (at ${it.at})" } ?: "the end"
        if (late.isNotEmpty()) notes += "late output after $where: " + late.joinToString(", ") { it.ev }
    }

    /** SystemClock follows the replay clock: fix ages and the polygon dwell scheduler read it, not the SDK's Clock. */
    private fun syncSystemClock() {
        val target = clock.elapsedRealtime()
        val now = SystemClock.elapsedRealtime()
        if (target > now) ShadowSystemClock.advanceBy(Duration.ofMillis(target - now))
    }

    companion object {
        const val LATE_MS = 100L
        const val MAX_DELAY_SETTLES = 100
        const val REPLAY_USER_ID = "replay-user"
        const val ARRIVAL_FIX_SOURCE = "bus"
        const val UNSUPPORTED_TRANSITION = -1

        // Play Services' `Geofence.GEOFENCE_TRANSITION_*`: geofence keeps the GMS library off its consumers' compile path
        const val GMS_TRANSITION_ENTER = 1
        const val GMS_TRANSITION_EXIT = 2
        const val GMS_TRANSITION_DWELL = 4

        /** GeofenceBroadcastReceiver's DISPATCH_WAIT_BUDGET_MS. */
        const val DISPATCH_WAIT_BUDGET_MS = 8_000L

        val FED = setOf(
            "process.start", "module.init", "module.wake", "permission.changed", "os.error", "app.background", "polygon.recheck.ran",
            "app.foreground", "identity.changed", "location.fix", "os.callback", "polygon.freshfix.received", "polygon.passive.received"
        )
    }
}

/**
 * Built whenever the record has a position. `elapsedRealtimeNanos` is dated `age` before the input,
 * as in geofence's replay.
 */
internal fun GeofenceRecord.triggeringFix(elapsedRealtimeMillis: Long): Location? {
    val lat = double("lat") ?: return null
    val lon = double("lon") ?: return null
    return Location("replay").also { fix ->
        fix.latitude = lat
        fix.longitude = lon
        double("acc")?.let { fix.accuracy = it.toFloat() }
        val ageMillis = ((double("age") ?: 0.0) * 1000).toLong()
        fix.elapsedRealtimeNanos = TimeUnit.MILLISECONDS.toNanos((elapsedRealtimeMillis - ageMillis).coerceAtLeast(1L))
    }
}
