package io.customer.scenariotests

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * Data pipelines scenarios live in the private `mobile-replay-harness` checkout, one copy for both
 * platforms, so never commit them here. Point `CIO_DATAPIPELINES_SCENARIOS` at its
 * `scenarios/datapipelines` directory (the scripts in `scripts/datapipelines-replay` do). Unset, the
 * suite finds nothing and reports skipped, not passed.
 */
object ScenarioFiles {
    const val MODULE = "datapipelines"
    const val SUFFIX = ".scenario.ndjson"
    const val PLATFORM = "android"
    private const val ANY = "any"
    internal const val OVERRIDE = "CIO_DATAPIPELINES_SCENARIOS"

    val root: File? by lazy { resolve(System.getenv(OVERRIDE)) }

    /**
     * A set value that is not a directory throws, since null would read as "no scenarios" and every
     * test would skip. Blank counts as unset.
     */
    internal fun resolve(override: String?): File? {
        val path = override?.takeIf { it.isNotBlank() } ?: return null
        val dir = File(path)
        check(dir.isDirectory) {
            "$OVERRIDE is set to \"$path\", which is not a directory. Point it at mobile-replay-harness/scenarios/datapipelines."
        }
        return dir
    }

    /**
     * This suite's files in [dir]: module `datapipelines`, platform `android` or `any`. A file whose
     * header can't be read is kept, so the run fails on it by name instead of dropping it.
     */
    fun discover(dir: File? = root): List<File> {
        val files = dir?.listFiles { file: File -> file.name.endsWith(SUFFIX) }?.sortedBy { it.name }.orEmpty()
        return files.filter { file ->
            val header = runCatching { header(file) }.getOrNull() ?: return@filter true
            val module = (header["module"] as? JsonPrimitive)?.contentOrNull
            val platform = (header["platform"] as? JsonPrimitive)?.contentOrNull
            module == MODULE && platform in setOf(PLATFORM, ANY)
        }
    }

    fun nameOf(file: File): String = file.name.removeSuffix(SUFFIX)

    /**
     * The header's `run_timeout_s`: how long a run of this scenario may take before it counts as hung.
     * Null when the file doesn't say, or its header can't be read.
     */
    fun runTimeoutSeconds(file: File): Long? = runCatching { header(file) }.getOrNull()
        ?.get("run_timeout_s")?.jsonPrimitive?.longOrNull

    private fun header(file: File): JsonObject? {
        val line = file.useLines { lines -> lines.firstOrNull { it.isNotBlank() } } ?: return null
        return Json.parseToJsonElement(line).jsonObject.takeIf { it["k"]?.jsonPrimitive?.contentOrNull == "scenario" }
    }

    fun load(file: File): FileScenario = FileScenario.from(ScenarioFileLoader.load(file))
}

/** A `when` of the file: its step id, its group, and what to feed (null when this suite can't feed it). */
class FileInput(val stepId: String, val group: Int, val ev: String, val input: Input?) {
    fun describe() = "$stepId $ev"
}

/** Inputs with the same `at`: fed back to back, and owning the hand-offs made until the next group starts. */
class InputGroup(val index: Int, val at: Double, val inputs: List<FileInput>) {
    /** How a violation names the group: its first input's step. */
    val stepId: String get() = inputs.first().stepId
}

/**
 * A `then`: the hand-off the file expects in [group]'s window. [rank] is its place in the file's
 * order among ordered hand-offs; null for a delivery metric, which may come in any order.
 */
class ExpectedHandOff(val group: Int, val stepId: String, val record: ScenarioFileRecord, val rank: Int?) {
    val ev: String get() = record.ev
    val isDeliveryMetric: Boolean get() = rank == null

    /** `i3 Device Deleted`, `i3 identify`; a metric with its identity, `i3 Report Delivery Event (d1 opened)`. */
    fun describe() = "$stepId ${record.string("event") ?: ev.removePrefix(SEGMENT_PREFIX)}" +
        if (isDeliveryMetric) " (${record.string("p.deliveryId") ?: "?"} ${record.string("p.metric") ?: "?"})" else ""
}

/**
 * A file as the runner and grader need it: the input groups in order, and the hand-offs each group
 * owns. An input this suite can't feed stays in its group, with no [FileInput.input].
 */
class FileScenario(
    val name: String,
    val groups: List<InputGroup>,
    val expected: List<ExpectedHandOff>,
    val sdkConfig: SdkConfig = SdkConfig()
) {
    val inputs: List<FileInput> get() = groups.flatMap { it.inputs }

    /** The inputs this suite can't feed, by name, once each. */
    val unsupported: List<String> get() = inputs.filter { it.input == null }.map { it.ev }.distinct()

    companion object {
        /** The inputs in the vocabulary this suite can't feed: none today. */
        val UNSUPPORTED: Set<String> = emptySet()

        fun from(file: ScenarioFile, unsupported: Set<String> = UNSUPPORTED): FileScenario {
            val whens = file.records.filter { it.kind == ScenarioFileRecord.Kind.WHEN }
            require(whens.isNotEmpty()) { "${file.name}: no inputs" }
            whens.zipWithNext().firstOrNull { (a, b) -> b.at < a.at }?.let { (a, b) ->
                throw IllegalArgumentException("${file.name}: line ${b.line} (${b.ev}) at ${b.at} comes after line ${a.line} at ${a.at}")
            }
            checkSessions(file.name, whens)

            val groups = mutableListOf<InputGroup>()
            var current = mutableListOf<FileInput>()
            whens.forEachIndexed { index, record ->
                if (current.isNotEmpty() && whens[index - 1].at != record.at) {
                    groups += InputGroup(groups.size, whens[index - 1].at, current)
                    current = mutableListOf()
                }
                current += FileInput("i$index", groups.size, record.ev, record.takeUnless { it.ev in unsupported }?.toInput())
            }
            groups += InputGroup(groups.size, whens.last().at, current)

            var rank = 0
            val expected = file.records.filter { it.kind == ScenarioFileRecord.Kind.THEN }.map { record ->
                val group = groups.firstOrNull { it.at == record.at }
                    ?: throw IllegalArgumentException("${file.name}: line ${record.line} (${record.ev}) at ${record.at} matches no input's `at`")
                val isMetric = record.string("event") == ScenarioVocabulary.DELIVERY_METRIC
                ExpectedHandOff(group.index, group.stepId, record, if (isMetric) null else rank++)
            }
            return FileScenario(file.name, groups, expected, file.sdkConfig)
        }

        /**
         * The first input starts session 1, and each later start the next session. A relaunch opens
         * its own step: an earlier input at its `at` would still be running in the old process.
         */
        private fun checkSessions(name: String, whens: List<ScenarioFileRecord>) {
            val first = whens.first()
            require(first.ev == "process.start" && first.string("session") == "1") {
                "$name: the first input must be process.start session 1, not line ${first.line} (${first.ev})"
            }
            whens.filter { it.ev == "process.start" }.forEachIndexed { index, start ->
                require(start.string("session") == "${index + 1}") { "$name: line ${start.line} starts session ${start.string("session")}, expected ${index + 1}" }
            }
            whens.zipWithNext().firstOrNull { (before, start) -> start.ev == "process.start" && before.at == start.at }?.let { (before, start) ->
                throw IllegalArgumentException(
                    "$name: line ${start.line} relaunches at ${start.at}, the same `at` as line ${before.line} (${before.ev}): a relaunch opens its own step"
                )
            }
        }

        /** What to feed for a `when`. */
        private fun ScenarioFileRecord.toInput(): Input = when (ev) {
            "process.start" -> Input.ProcessStart(checkNotNull(string("session")).toInt())
            "api.initialize" -> Input.Initialize
            "api.identify" -> Input.Identify(checkNotNull(string("user")))
            "api.track" -> Input.Track(checkNotNull(string("event")))
            "api.screen" -> Input.Screen(checkNotNull(string("event")))
            "api.profile_attributes" -> Input.SetProfileAttributes(synthetic(count("attrs")))
            "api.device_attributes" -> Input.SetDeviceAttributes(synthetic(count("attrs")))
            "api.clear_identify" -> Input.ClearIdentify
            "api.register_token" -> Input.RegisterDeviceToken(checkNotNull(string("token")))
            "api.delete_token" -> Input.DeleteDeviceToken
            "api.track_metric" -> Input.TrackMetric(checkNotNull(string("delivery")), checkNotNull(string("metric")), checkNotNull(string("token")))
            "api.read_identity" -> Input.ReadIdentity
            "os.push_permission" -> Input.PushPermission(
                fields["granted"] as? Boolean ?: throw IllegalArgumentException("line $line: os.push_permission granted must be true or false")
            )
            "os.push_token" -> Input.PushToken(checkNotNull(string("token")))
            "os.push_delivered" -> Input.PushDelivered(checkNotNull(string("delivery")), checkNotNull(string("token")))
            "os.push_opened" -> Input.PushOpened(checkNotNull(string("delivery")), checkNotNull(string("token")))
            "os.silent_push" -> Input.SilentPush(checkNotNull(string("delivery")), checkNotNull(string("token")))
            "os.keystore_hung" -> Input.KeystoreHung
            "os.token_fetch_hung" -> Input.TokenFetchHung
            "os.disk_hung" -> Input.DiskHung
            "os.app_backgrounded" -> Input.AppBackgrounded
            "os.app_foregrounded" -> Input.AppForegrounded
            "os.network" -> Input.Network(
                fields["connected"] as? Boolean ?: throw IllegalArgumentException("line $line: os.network connected must be true or false")
            )
            else -> throw IllegalArgumentException("line $line: no input for '$ev'")
        }

        private fun ScenarioFileRecord.count(key: String): Int =
            string(key)?.toIntOrNull() ?: throw IllegalArgumentException("line $line: $ev $key must be a count")

        /** Attribute values aren't graded unless a file names them; only how many there are. */
        private fun synthetic(count: Int): Map<String, String> = (1..count).associate { "attr$it" to "v$it" }
    }
}
