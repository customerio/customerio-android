package io.customer.scenariotests

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * One `.scenario.ndjson` file: a header line, then `when` (inputs) and `then` (expected hand-offs)
 * records in the suite's vocabulary ([ScenarioVocabulary]). Anything else is rejected by line, so
 * a typo can't silently drop an input or a check.
 */
data class ScenarioFile(
    val name: String,
    val platform: String,
    val module: String?,
    /** `authored`, or `unknown` when absent. */
    val sourceKind: String,
    /** The instant `at` counts from. */
    val t0: String?,
    val records: List<ScenarioFileRecord>,
    /** The header's `sdk_config`: the builder options this scenario sets on top of the suite's config. */
    val sdkConfig: SdkConfig = SdkConfig()
)

/** Builder options a scenario may set (`sdk_config` in its header); anything else is rejected. */
data class SdkConfig(val trackApplicationLifecycleEvents: Boolean = false) {
    companion object {
        private val KEYS = setOf("track_application_lifecycle_events")

        fun from(obj: JsonObject?, fileName: String): SdkConfig {
            obj ?: return SdkConfig()
            val unknown = obj.keys - KEYS
            require(unknown.isEmpty()) { "$fileName: unknown sdk_config key(s) $unknown" }
            val lifecycle = obj["track_application_lifecycle_events"]?.jsonPrimitive
            return SdkConfig(
                trackApplicationLifecycleEvents = lifecycle?.let {
                    requireNotNull(it.booleanOrNull) { "$fileName: track_application_lifecycle_events is not true or false" }
                } ?: false
            )
        }
    }
}

data class ScenarioFileRecord(
    val kind: Kind,
    /** Seconds since the header's `t0`. */
    val at: Double,
    val ev: String,
    val fields: Map<String, Any?>,
    val line: Int = 0,
    /** A `then`'s delegated fields the output must carry anyway ([ScenarioVocabulary.DELEGATED_FIELDS]). */
    val carried: Set<String> = emptySet()
) {
    enum class Kind { WHEN, THEN }

    fun string(key: String): String? = fields[key]?.toString()
}

/** The inputs and outputs a data-pipelines scenario can name, exactly. */
object ScenarioVocabulary {
    /** Each input with the fields it takes; every one is required. */
    val inputs: Map<String, Set<String>> = mapOf(
        "process.start" to setOf("session"),
        "api.initialize" to emptySet(),
        "api.identify" to setOf("user"),
        "api.track" to setOf("event"),
        "api.screen" to setOf("event"),
        "api.profile_attributes" to setOf("attrs"),
        "api.device_attributes" to setOf("attrs"),
        "api.clear_identify" to emptySet(),
        "api.register_token" to setOf("token"),
        "api.delete_token" to emptySet(),
        "api.track_metric" to setOf("delivery", "metric", "token"),
        "os.push_permission" to setOf("granted"),
        "os.push_token" to setOf("token"),
        "os.push_delivered" to setOf("delivery", "token"),
        "os.push_opened" to setOf("delivery", "token"),
        "os.silent_push" to setOf("delivery", "token"),
        "os.keystore_hung" to emptySet(),
        "os.token_fetch_hung" to emptySet(),
        "os.disk_hung" to emptySet(),
        "os.app_backgrounded" to emptySet(),
        "os.app_foregrounded" to emptySet(),
        "os.network" to setOf("connected"),
        "os.time_passes" to setOf("seconds"),
        "os.uploads_succeed" to emptySet(),
        "api.read_identity" to emptySet()
    )

    /**
     * The SDK decisions a `then` can state, each with the fields it may state (`why` always): the
     * upload gate's verdict ([UPLOAD_GATE]). Not outputs: the harness grades them by a rule of their own.
     */
    val decisions: Map<String, Set<String>> = mapOf(UPLOAD_GATE to setOf("why", "queued", "allowed"))

    /** The verdicts the SDK's upload gate gives (`CustomerIOEventPipeline`): a file stating another has a typo. */
    val gateWhys: Set<String> = setOf("healthy", "backoff", "retry", "empty")

    /** The calls the SDK makes into Segment, the HTTP requests it sends itself, and an identity read's record. */
    val outputs: Set<String> = setOf("segment.identify", "segment.track", "segment.screen", "segment.reset", "segment.alias", "http.get", "http.post", IDENTITY)

    /** The values an output can state, besides `p.<key>` for a top-level property, trait or body property. */
    val outputFields: Set<String> = setOf("event", "user", "anon", "token", "path")

    const val PROPERTY_PREFIX = "p."

    /** Stamped after the hand-off (Segment: `user`, `anon`; the SDK's context plugin: `token`): graded only when carried, unless a `then` lists them under `carried`. */
    val DELEGATED_FIELDS: Set<String> = setOf("user", "anon", "token")

    /** A `then`'s list of the delegated fields that output must carry. */
    const val CARRIED = "carried"
}

object ScenarioFileLoader {

    private val json = Json { isLenient = true }

    fun load(file: File): ScenarioFile = parse(file.readText(), file.name)

    fun parse(text: String, fileName: String = "scenario"): ScenarioFile {
        val lines = text.lines().withIndex().map { (index, line) -> index + 1 to line.trim() }.filter { it.second.isNotEmpty() }
        require(lines.isNotEmpty()) { "$fileName: empty scenario" }

        val header = runCatching { json.parseToJsonElement(lines.first().second).jsonObject }.getOrElse {
            throw IllegalArgumentException("$fileName: line ${lines.first().first} is not valid JSON", it)
        }
        require(header["k"]?.jsonPrimitive?.content == "scenario") { "$fileName: first line is not a scenario header" }

        val records = lines.drop(1).map { (lineNumber, line) ->
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrElse {
                throw IllegalArgumentException("$fileName: line $lineNumber is not valid JSON", it)
            }
            parseRecord(obj, fileName, lineNumber)
        }

        return ScenarioFile(
            name = header["name"]?.jsonPrimitive?.content ?: fileName.removeSuffix(ScenarioFiles.SUFFIX),
            platform = header["platform"]?.jsonPrimitive?.content ?: "unknown",
            module = (header["module"] as? JsonPrimitive)?.contentOrNullSafe(),
            sourceKind = header["source"]?.jsonObject?.get("kind")?.jsonPrimitive?.content ?: "unknown",
            t0 = (header["t0"] as? JsonPrimitive)?.contentOrNullSafe(),
            records = records,
            sdkConfig = SdkConfig.from(header["sdk_config"]?.jsonObject, fileName)
        )
    }

    private fun parseRecord(obj: JsonObject, fileName: String, lineNumber: Int): ScenarioFileRecord {
        val where = "$fileName: line $lineNumber"
        val kind = when (val k = obj["k"]?.jsonPrimitive?.content) {
            "when" -> ScenarioFileRecord.Kind.WHEN
            "then" -> ScenarioFileRecord.Kind.THEN
            else -> throw IllegalArgumentException("$where has unknown k '$k'")
        }
        val ev = obj["ev"]?.jsonPrimitive?.content ?: throw IllegalArgumentException("$where has no ev")
        // Rejected, not defaulted to 0, which would reorder the scenario
        val at = obj["at"]?.jsonPrimitive?.content?.toDoubleOrNull()
            ?: throw IllegalArgumentException("$where ($ev) has no usable `at`")

        val structural = if (kind == ScenarioFileRecord.Kind.THEN) setOf("k", "at", "ev", ScenarioVocabulary.CARRIED) else setOf("k", "at", "ev")
        val fields = obj.filterKeys { it !in structural }.mapValues { (_, value) -> scalar(value) }
        var carried = emptySet<String>()
        when (kind) {
            ScenarioFileRecord.Kind.WHEN -> {
                val expected = ScenarioVocabulary.inputs[ev] ?: throw IllegalArgumentException("$where has unknown input '$ev'")
                val unknown = fields.keys - expected
                require(unknown.isEmpty()) { "$where ($ev) has unknown field(s) ${unknown.sorted()}" }
                val missing = expected.filter { fields[it] == null }
                require(missing.isEmpty()) { "$where ($ev) lacks ${missing.sorted()}" }
            }
            ScenarioFileRecord.Kind.THEN -> ScenarioVocabulary.decisions[ev]?.let { allowed ->
                require(ScenarioVocabulary.CARRIED !in obj) { "$where ($ev) is a decision: `carried` is for outputs" }
                val unknown = fields.keys - allowed
                require(unknown.isEmpty()) { "$where ($ev) has unknown field(s) ${unknown.sorted()}" }
                require(fields["why"] != null) { "$where ($ev) lacks [why]" }
                if (ev == UPLOAD_GATE) {
                    // A typo here would grade as the SDK's verdict changing, on every run
                    require((fields["why"] as? String) in ScenarioVocabulary.gateWhys) {
                        "$where ($ev) has why '${fields["why"]}', expected one of ${ScenarioVocabulary.gateWhys.sorted()}"
                    }
                    // A whole number as JSON gives it (a Long), or its digits as text; 1.0 never equals what the runner records
                    val notCounts = listOf("queued", "allowed").filter { key ->
                        fields[key]?.let { ((it as? Long) ?: (it as? String)?.toLongOrNull() ?: -1L) < 0L } == true
                    }
                    require(notCounts.isEmpty()) { "$where ($ev) $notCounts must be file counts (whole numbers, 0 or more)" }
                }
            } ?: run {
                require(ev in ScenarioVocabulary.outputs) { "$where has unknown output '$ev'" }
                val unknown = fields.keys.filterNot { it in ScenarioVocabulary.outputFields || it.isProperty() }
                require(unknown.isEmpty()) { "$where ($ev) has unknown field(s) ${unknown.sorted()}" }
                obj[ScenarioVocabulary.CARRIED]?.let { carried = carried(it, fields, "$where ($ev)") }
            }
        }
        return ScenarioFileRecord(kind, at, ev, fields, lineNumber, carried)
    }

    /** `carried`: distinct names of delegated fields, each one the line also states. */
    private fun carried(element: JsonElement, fields: Map<String, Any?>, where: String): Set<String> {
        val names = (element as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { name -> name.isString }?.content }
        require(names != null && names.all { it != null }) { "$where: `carried` must be a list of field names" }
        val list = names.filterNotNull()
        require(list.size == list.toSet().size) { "$where: `carried` names a field twice: $list" }
        val notDelegated = list.filterNot { it in ScenarioVocabulary.DELEGATED_FIELDS }
        require(notDelegated.isEmpty()) { "$where: `carried` may name only ${ScenarioVocabulary.DELEGATED_FIELDS.sorted()}, not $notDelegated" }
        val unstated = list.filter { fields[it] == null }
        require(unstated.isEmpty()) { "$where: `carried` names $unstated, which the line doesn't state" }
        return list.toSet()
    }

    private fun String.isProperty() = startsWith(ScenarioVocabulary.PROPERTY_PREFIX) && length > ScenarioVocabulary.PROPERTY_PREFIX.length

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

/** A record parsed from a log line's machine tail ([LogTail]), its keys and values decoded. */
data class LogTailRecord(val ev: String, val io: String, val fields: Map<String, String>)

/**
 * The data pipelines hand-off log's machine tail, as the module documents it: a debug line ending in
 * ` || ev=… io=… key=value…`. Keys and values are percent-encoded per UTF-8 byte (`%XX`) for `%`,
 * whitespace, `=`, `,`, `:`, `|` and control characters, everything else literal; an empty or null
 * value prints as `key=` and an absent field not at all. This suite's own reading of that format; the
 * module's code isn't reachable.
 */
object LogTail {
    const val DELIMITER = " || "

    /**
     * Splits on the **last** delimiter, each pair at its first `=`, and decodes both sides. Null
     * unless the remainder is all `key=value` with well-formed escapes: a harness error the run notes.
     */
    fun parse(message: String): LogTailRecord? {
        val index = message.lastIndexOf(DELIMITER)
        if (index < 0) return null
        val tail = message.substring(index + DELIMITER.length)
        val fields = linkedMapOf<String, String>()
        for (token in tail.split(" ")) {
            val parts = token.split("=", limit = 2)
            if (parts.size != 2) return null
            fields[decode(parts[0]) ?: return null] = decode(parts[1]) ?: return null
        }
        val ev = fields.remove("ev") ?: return null
        val io = fields.remove("io") ?: return null
        return LogTailRecord(ev, io, fields)
    }

    /** [text] with each `%XX` read as one UTF-8 byte; null for a malformed escape or bytes that aren't UTF-8. */
    fun decode(text: String): String? {
        if ('%' !in text) return text
        val bytes = ByteArrayOutputStream(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] != '%') {
                val next = text.indexOf('%', i).let { if (it < 0) text.length else it }
                bytes.write(text.substring(i, next).toByteArray(Charsets.UTF_8))
                i = next
                continue
            }
            if (i + 2 >= text.length || !text[i + 1].isHexDigit() || !text[i + 2].isHexDigit()) return null
            bytes.write(text.substring(i + 1, i + 3).toInt(16))
            i += 3
        }
        return runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes.toByteArray()))
                .toString()
        }.getOrNull()
    }

    private fun Char.isHexDigit() = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
