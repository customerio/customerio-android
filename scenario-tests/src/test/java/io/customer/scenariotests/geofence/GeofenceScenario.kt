package io.customer.scenariotests.geofence

import io.customer.geofence.polygon.PolygonCoordinate
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * A geofence scenario (header `module: geofence`): the drive format geofence's own replay reads
 * (`given`, `when`, `then`, `note`), ported here so this suite's per-run processes and gate can run
 * it. Each distinct `at` is a step: the runner sets the clock to it, answers what the recording
 * answered by then, feeds that `at`'s inputs and lets the SDK's threads settle. A recorded drive's
 * inputs within [RECORDED_STEP_WINDOW] of a step's first input join that step: on the device they
 * arrived together, so the replay feeds them back to back.
 */
internal data class GeofenceScenario(val name: String, val records: List<GeofenceRecord>, val recorded: Boolean = false) {
    val given: List<GeofenceRecord> get() = records.filter { it.kind == GeofenceRecord.Kind.GIVEN }

    /** The steps in order, each with the inputs it feeds (often none). */
    val steps: List<GeofenceStep>
        get() {
            val window = if (recorded) RECORDED_STEP_WINDOW else 0.0
            val steps = mutableListOf<GeofenceStep>()
            for (at in records.map { it.at }.distinct().sorted()) {
                val open = steps.lastOrNull()
                if (open != null && open.inputs.isNotEmpty() && at - open.at <= window) {
                    steps[steps.lastIndex] = GeofenceStep(open.index, open.at, open.inputs + inputsAt(at), at)
                } else {
                    steps += GeofenceStep(steps.size, at, inputsAt(at), at)
                }
            }
            return steps
        }

    private fun inputsAt(at: Double) = records.filter { it.kind == GeofenceRecord.Kind.WHEN && it.at == at }

    companion object {
        /** Inputs a recorded drive logged within 50 ms of each other, on the device's clock, make one step. */
        const val RECORDED_STEP_WINDOW = 0.050
    }
}

/** A step from [at] to [end] (the same for all but a recorded drive's grouped inputs), with its inputs in recorded order. */
internal class GeofenceStep(val index: Int, val at: Double, val inputs: List<GeofenceRecord>, val end: Double = at)

internal data class GeofenceRecord(
    val kind: Kind,
    /** Seconds since the drive's `t0`. */
    val at: Double,
    val ev: String,
    val fields: Map<String, Any?>,
    /** Only on `fixture.api.fetch`: the fences the response carried. */
    val body: List<GeofenceFixtureFence> = emptyList()
) {
    enum class Kind { GIVEN, WHEN, THEN, NOTE }

    fun string(key: String): String? = fields[key]?.toString()

    fun double(key: String): Double? = when (val v = fields[key]) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull()
        else -> null
    }

    fun boolean(key: String): Boolean? = fields[key] as? Boolean

    /** `ids` (one GMS broadcast can carry several) or a single `id`. */
    fun geofenceIds(): List<String> =
        string("ids")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: listOfNotNull(string("id"))
}

internal data class GeofenceFixtureFence(
    val id: String,
    val name: String?,
    val latitude: Double,
    val longitude: Double,
    val radius: Double,
    val geosetIds: List<String>,
    val transitionTypes: List<String>,
    /** Polygon only: the outer ring; latitude/longitude/radius are then its enclosing wake circle. */
    val vertices: List<PolygonCoordinate>? = null,
    val dwellThresholdSeconds: Long? = null
)

internal object GeofenceScenarioLoader {
    const val MODULE = "geofence"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun load(file: File): GeofenceScenario {
        val lines = file.readLines().withIndex().map { (index, line) -> index + 1 to line.trim() }.filter { it.second.isNotEmpty() }
        require(lines.isNotEmpty()) { "${file.name}: empty scenario" }
        val header = json.parseToJsonElement(lines.first().second).jsonObject
        require(header["k"]?.jsonPrimitive?.content == "scenario") { "${file.name}: first line is not a scenario header" }
        require((header["module"] as? JsonPrimitive)?.content == MODULE) { "${file.name}: module is not $MODULE" }
        val records = lines.drop(1).map { (lineNumber, line) ->
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrElse {
                throw IllegalArgumentException("${file.name}: line $lineNumber is not valid JSON", it)
            }
            parseRecord(obj, "${file.name}: line $lineNumber")
        }
        records.zipWithNext().firstOrNull { (a, b) -> b.at < a.at }?.let { (a, b) ->
            throw IllegalArgumentException("${file.name}: ${b.ev} at ${b.at} comes after ${a.ev} at ${a.at}")
        }
        val recorded = (header["source"] as? JsonObject)?.get("kind")?.jsonPrimitive?.content == "recorded"
        return GeofenceScenario(header["name"]?.jsonPrimitive?.content ?: file.name.removeSuffix(".scenario.ndjson"), records, recorded)
    }

    private fun parseRecord(obj: JsonObject, where: String): GeofenceRecord {
        val kind = when (val k = obj["k"]?.jsonPrimitive?.content) {
            "given" -> GeofenceRecord.Kind.GIVEN
            "when" -> GeofenceRecord.Kind.WHEN
            "then" -> GeofenceRecord.Kind.THEN
            "note" -> GeofenceRecord.Kind.NOTE
            // Rejected, not dropped: a misspelled `k` would silently remove an input or a check
            else -> throw IllegalArgumentException("$where has unknown k '$k'")
        }
        val ev = obj["ev"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("$where has no ev")
        val at = obj["at"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: throw IllegalArgumentException("$where ($ev) has no usable `at`")
        val fields = obj.filterKeys { it !in setOf("k", "at", "ev", "body") }.mapValues { (_, value) -> scalar(value) }
        return GeofenceRecord(kind, at, ev, fields, parseBody(obj["body"]))
    }

    private fun parseBody(element: JsonElement?): List<GeofenceFixtureFence> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { entry ->
            val o = entry as? JsonObject ?: return@mapNotNull null
            val id = o["id"]?.jsonPrimitive?.contentOrNullSafe() ?: return@mapNotNull null
            val enclosing = o["enclosingCircle"] as? JsonObject
            val circle = enclosing ?: o
            val radiusKey = if (enclosing != null) "baseRadiusM" else "radius"
            GeofenceFixtureFence(
                id = id,
                name = o["name"]?.jsonPrimitive?.contentOrNullSafe(),
                latitude = circle["latitude"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null,
                longitude = circle["longitude"]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null,
                radius = circle[radiusKey]?.jsonPrimitive?.content?.toDoubleOrNull() ?: return@mapNotNull null,
                geosetIds = (o["geosetIds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNullSafe() }.orEmpty(),
                transitionTypes = (o["transitionTypes"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNullSafe() }.orEmpty(),
                vertices = (o["geometry"] as? JsonObject)?.let(::parseRing),
                dwellThresholdSeconds = (o["dwellThresholdSeconds"] as? JsonPrimitive)?.longOrNull
            )
        }
    }

    private fun parseRing(geometry: JsonObject): List<PolygonCoordinate>? {
        val outer = (geometry["coordinates"] as? JsonArray)?.firstOrNull() as? JsonArray ?: return null
        return outer.mapNotNull { position ->
            val pair = position as? JsonArray ?: return@mapNotNull null
            if (pair.size < 2) return@mapNotNull null
            val longitude = pair[0].jsonPrimitive.content.toDoubleOrNull() ?: return@mapNotNull null
            val latitude = pair[1].jsonPrimitive.content.toDoubleOrNull() ?: return@mapNotNull null
            PolygonCoordinate(latitude, longitude)
        }.ifEmpty { null }
    }

    private fun scalar(element: JsonElement): Any? {
        val primitive = element as? JsonPrimitive ?: return element.toString()
        if (primitive is JsonNull) return null
        primitive.booleanOrNull?.let { return it }
        if (primitive.isString) return primitive.content
        primitive.content.toLongOrNull()?.let { return it }
        primitive.content.toDoubleOrNull()?.let { return it }
        return primitive.content
    }

    private fun JsonPrimitive.contentOrNullSafe(): String? = if (this is JsonNull) null else content
}
