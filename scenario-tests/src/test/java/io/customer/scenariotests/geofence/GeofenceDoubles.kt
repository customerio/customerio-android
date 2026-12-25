package io.customer.scenariotests.geofence

import android.location.Location
import io.customer.base.internal.InternalCustomerIOApi
import io.customer.geofence.GeofenceLocation
import io.customer.geofence.GeofenceRegion
import io.customer.geofence.GeofenceRegistrar
import io.customer.geofence.api.GeofenceApiEnclosingCircle
import io.customer.geofence.api.GeofenceApiGeometry
import io.customer.geofence.api.GeofenceApiRegion
import io.customer.geofence.api.GeofenceApiResponse
import io.customer.geofence.api.GeofenceApiService
import io.customer.geofence.polygon.PolygonFixPriority
import io.customer.geofence.polygon.PolygonFreshFixSource
import io.customer.location.LocationCoordinates
import io.customer.location.LocationServices
import io.customer.sdk.core.util.Clock
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray

/**
 * The SDK's clock, set by the runner to each step's `at` and read by the SDK's live threads. Ported
 * from geofence's replay (`VirtualClock`).
 */
internal class ReplayClock(private val epochMillisAtStart: Long = 1_756_000_000_000L) : Clock {
    /** Seconds since the drive's `t0`. */
    @Volatile
    var elapsedSeconds: Double = 0.0

    /** Well above zero: a stored registration uptime above "now" reads as a reboot. */
    @Volatile
    var uptimeBaseMillis = TimeUnit.HOURS.toMillis(6)

    override fun currentTimeMillis(): Long = epochMillisAtStart + (elapsedSeconds * 1000).toLong()

    override fun currentTimeSeconds(): Long = TimeUnit.MILLISECONDS.toSeconds(currentTimeMillis())

    override fun elapsedRealtime(): Long = uptimeBaseMillis + (elapsedSeconds * 1000).toLong()
}

/**
 * Holds a call into the network or Play Services until the drive's clock reaches the moment the
 * device got its answer, as geofence's replay does, but for live threads: a parked call is a
 * suspended coroutine (no thread, so the SDK's threads still settle), and the runner releases it at
 * the step whose `at` reaches its answer.
 */
internal class LiveBoundaryGate(val clock: ReplayClock) {
    private class Parked(val releaseAt: Double, val what: String, val gate: CompletableDeferred<Unit>)

    private val parked = mutableListOf<Parked>()

    /** Calls still parked when the drive ended, answered then. For the run's log. */
    var abandonedAtEnd: List<String> = emptyList()
        private set

    suspend fun awaitVirtual(releaseAt: Double, what: String) {
        val boundary = synchronized(parked) {
            if (releaseAt <= clock.elapsedSeconds) return
            Parked(releaseAt, what, CompletableDeferred()).also { parked += it }
        }
        try {
            boundary.gate.await()
        } finally {
            synchronized(parked) { parked.remove(boundary) }
        }
    }

    /**
     * Answers each call due before [target] at its own moment, settling after each, since one answer
     * often parks the next call. True when it answered any.
     */
    fun releaseBefore(target: Double, settle: () -> Unit): Boolean {
        repeat(MAX_RELEASE_ROUNDS) { round ->
            val next = synchronized(parked) {
                parked.filter { it.releaseAt < target }.minByOrNull { it.releaseAt }?.also { parked.remove(it) }
            } ?: return round > 0
            clock.elapsedSeconds = maxOf(clock.elapsedSeconds, next.releaseAt)
            next.gate.complete(Unit)
            settle()
        }
        error("replay: boundary releases did not settle after $MAX_RELEASE_ROUNDS rounds")
    }

    /**
     * The answers due by [until], in order, taken off the gate for the runner to give at their moment
     * alongside the step's inputs, with no settling between: on the device they arrived together.
     */
    fun takeDueBy(until: Double): List<Pair<Double, () -> Unit>> = synchronized(parked) {
        parked.filter { it.releaseAt <= until }.sortedBy { it.releaseAt }.onEach { parked.remove(it) }
            .map { boundary -> boundary.releaseAt to { boundary.gate.complete(Unit); Unit } }
    }

    /** Answers whatever is still parked, so decisions in flight when the capture ended are graded. */
    fun releaseAll(settle: () -> Unit) {
        val abandoned = mutableListOf<String>()
        repeat(MAX_RELEASE_ROUNDS) {
            val next = synchronized(parked) { parked.minByOrNull { it.releaseAt }?.also { parked.remove(it) } } ?: run {
                abandonedAtEnd = abandoned
                return
            }
            abandoned += next.what
            clock.elapsedSeconds = maxOf(clock.elapsedSeconds, next.releaseAt)
            next.gate.complete(Unit)
            settle()
        }
        error("replay: boundary releases did not settle at the end of the drive")
    }

    companion object {
        /** Fallback Play Services round trip, when no recorded answer is left. */
        const val REGISTRAR_LATENCY_SECONDS: Double = 0.040

        private const val MAX_RELEASE_ROUNDS = 64
    }
}

/** Serves the drive's recorded fetch responses in order, each parked until the moment it arrived. Ported from geofence's replay. */
internal class ReplayGeofenceApi(private val gate: LiveBoundaryGate) : GeofenceApiService {
    private class Fixture(val answeredAt: Double, val result: Result<GeofenceApiResponse>)

    private val queued = ArrayDeque<Fixture>()
    private var fetchCount = 0
    private var starvedFetchCount = 0

    /** Null when the replay fetched exactly as often as the drive. */
    @Synchronized
    fun fetchAccounting(): String? = when {
        starvedFetchCount > 0 -> "$fetchCount fetches, $starvedFetchCount unanswered: replay synced more often than the drive"
        queued.isNotEmpty() -> "$fetchCount fetches, ${queued.size} fixture(s) unused: replay synced less often than the drive"
        else -> null
    }

    /** A recorded `ok=false` becomes a failure, not an empty success, which would unregister every fence. */
    @Synchronized
    fun enqueue(record: GeofenceRecord) {
        val result = if (record.boolean("ok") == false) {
            Result.failure(IllegalStateException("replay: recorded fetch failure"))
        } else {
            Result.success(GeofenceApiResponse(config = null, geofences = record.body.map { it.toApiRegion() }))
        }
        queued.addLast(Fixture(record.at, result))
    }

    override suspend fun fetchGeofences(location: GeofenceLocation): Result<GeofenceApiResponse> {
        val next = synchronized(this) {
            fetchCount++
            queued.removeFirstOrNull().also { if (it == null) starvedFetchCount++ }
        } ?: return Result.failure(IllegalStateException("replay: no fetch fixture left to serve"))
        gate.awaitVirtual(next.answeredAt, "api.fetch")
        return next.result
    }
}

private fun GeofenceFixtureFence.toApiRegion(): GeofenceApiRegion {
    val ring = vertices ?: return GeofenceApiRegion(
        id = id,
        name = name,
        latitude = latitude,
        longitude = longitude,
        radius = radius,
        transitionTypes = transitionTypes.ifEmpty { null },
        geosetIds = geosetIds,
        dwellThresholdSeconds = dwellThresholdSeconds?.let(::JsonPrimitive)
    )
    val coordinates = buildJsonArray {
        add(buildJsonArray { ring.forEach { vertex -> add(buildJsonArray { add(vertex.longitude); add(vertex.latitude) }) } })
    }
    return GeofenceApiRegion(
        id = id,
        name = name,
        shape = "polygon",
        geometry = GeofenceApiGeometry(type = "Polygon", coordinates = coordinates),
        enclosingCircle = GeofenceApiEnclosingCircle(latitude = latitude, longitude = longitude, baseRadiusMeters = radius),
        transitionTypes = transitionTypes.ifEmpty { null },
        geosetIds = geosetIds,
        dwellThresholdSeconds = dwellThresholdSeconds?.let(::JsonPrimitive)
    )
}

/**
 * Play Services stand-in that always succeeds. Each call parks until the capture's recorded answer
 * and changes [registeredIds] only after, so a crossing landing mid-call sees the old set. Ported
 * from geofence's replay.
 */
internal class ReplayGeofenceRegistrar(private val gate: LiveBoundaryGate) : GeofenceRegistrar {
    private val lock = Any()
    private val registeredIds = linkedSetOf<String>()
    private val addAnswers = ArrayDeque<Double>()
    private val removeAnswers = ArrayDeque<Double>()
    private val clearAnswers = ArrayDeque<Double>()

    fun loadAnswerTimes(added: List<Double>, removed: List<Double>, cleared: List<Double>) = synchronized(lock) {
        addAnswers.addAll(added.sorted())
        removeAnswers.addAll(removed.sorted())
        clearAnswers.addAll(cleared.sorted())
    }

    private suspend fun roundTrip(call: String, answers: ArrayDeque<Double>?) {
        gate.awaitVirtual(nextAnswer(answers), "registrar.$call")
    }

    /** Answers behind the clock belong to an earlier call, and honouring one would return in the past. */
    private fun nextAnswer(answers: ArrayDeque<Double>?): Double = synchronized(lock) {
        val now = gate.clock.elapsedSeconds
        while (answers != null && answers.isNotEmpty() && answers.first() < now) answers.removeFirst()
        answers?.removeFirstOrNull() ?: (now + LiveBoundaryGate.REGISTRAR_LATENCY_SECONDS)
    }

    override suspend fun replaceGeofences(regions: List<GeofenceRegion>, existingBusinessIds: Set<String>): Result<Unit> {
        // As production: an empty list leaves existing registrations in place
        if (regions.isEmpty()) return Result.success(Unit)
        roundTrip("replace(${regions.size})", addAnswers)
        synchronized(lock) {
            registeredIds.clear()
            registeredIds.addAll(regions.map { it.id })
        }
        return Result.success(Unit)
    }

    override suspend fun replaceGeofencesForBootRestore(regions: List<GeofenceRegion>): Result<Unit> = replaceGeofences(regions, emptySet())

    override suspend fun removeGeofencesByIds(ids: List<String>): Result<Unit> {
        if (ids.isEmpty()) return Result.success(Unit)
        roundTrip("remove(${ids.joinToString(",")})", removeAnswers)
        synchronized(lock) { registeredIds.removeAll(ids.toSet()) }
        return Result.success(Unit)
    }

    override suspend fun replaceMovementTrigger(region: GeofenceRegion): Result<Unit> {
        // Production logs no `registration.added` for it, so it takes no recorded add answer
        roundTrip("replaceMovementTrigger", null)
        synchronized(lock) { registeredIds.add(region.id) }
        return Result.success(Unit)
    }

    override suspend fun clearAll(): Result<Unit> {
        roundTrip("clearAll", clearAnswers)
        synchronized(lock) { registeredIds.clear() }
        return Result.success(Unit)
    }
}

/** A requested fix arrives later as a `location.fix` input, so requests are only counted. Ported from geofence's replay; the runner sets [lastKnown] from each delivered fix, as the location module does. */
internal class ReplayLocationServices : LocationServices {
    @Volatile
    var lastKnown: LocationCoordinates? = null

    @OptIn(InternalCustomerIOApi::class)
    override fun requestLocationUpdateSilently() = Unit

    override fun getLastKnownLocation(): LocationCoordinates? = lastKnown

    override fun setLastKnownLocation(latitude: Double, longitude: Double) {
        lastKnown = LocationCoordinates(latitude = latitude, longitude = longitude)
    }

    override fun setLastKnownLocation(location: Location) = setLastKnownLocation(location.latitude, location.longitude)

    override fun requestLocationUpdate() = Unit
}

/**
 * Answers the polygon controller's fresh-fix request from a later `polygon.freshfix.received` input.
 * Its timeout is real time on the live threads (geofence's replay runs it on the replay clock).
 */
internal class ReplayFreshFixSource : PolygonFreshFixSource {
    private val waiters = ArrayDeque<CompletableDeferred<Location?>>()

    override suspend fun awaitFreshFix(timeoutMs: Long, priority: PolygonFixPriority): Location? {
        val deferred = CompletableDeferred<Location?>()
        synchronized(waiters) { waiters.addLast(deferred) }
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            synchronized(waiters) { waiters.remove(deferred) }
        }
    }

    /** Answers the oldest open request; false when none is waiting. */
    fun deliver(fix: Location): Boolean = synchronized(waiters) { waiters.removeFirstOrNull() }?.complete(fix) ?: false
}
