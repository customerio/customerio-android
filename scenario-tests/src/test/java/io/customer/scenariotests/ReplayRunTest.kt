package io.customer.scenariotests

import io.customer.scenariotests.geofence.GeofenceReplayRunner
import io.customer.scenariotests.geofence.GeofenceScenarioLoader
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.system.exitProcess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.JUnitCore
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * One run of one scenario file, in a process of its own: [ReplayFileTest] starts this process
 * ([OneRun]) and names the run in its environment ([RUN_SCENARIO], [RUN_REP]). Anywhere else it
 * skips. The run writes one result row (its notes and record-stream hash) and dumps its record stream
 * beside it; the harness repo's gate (`tools/datapipelines_gate.py`) grades each dump against the
 * file's `then` lines and decides the verdict with this platform's known-failure list. It fails only
 * when its file can't be read or its run throws.
 *
 * The app is Robolectric's own application, with this module's manifest (which turns the hand-off
 * log on); nothing about it is mocked.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [35], shadows = [HungDiskPreferences::class, HungDiskEditor::class])
class ReplayRunTest(private val scenarioName: String, private val rep: Int, private val file: File?) {

    @Test
    fun replay() {
        assumeTrue("runs only in a process of its own, started by ReplayFileTest", file != null)
        if (ScenarioFiles.module == GeofenceScenarioLoader.MODULE) return replayGeofence(checkNotNull(file))
        val fileScenario = runCatching { ScenarioFiles.load(checkNotNull(file)) }.getOrElse { error ->
            ResultRows.append(scenarioName, rep, listOf("unreadable: ${error.message}"), "none")
            throw error
        }

        val result = try {
            ReplayRunner(RuntimeEnvironment.getApplication(), writeKey = "replay-$scenarioName-$rep").run(fileScenario)
        } catch (error: Throwable) {
            // A run that throws still gets a result row, so the gate sees the scenario ran and failed
            ResultRows.append(scenarioName, rep, listOf("run threw ${error.javaClass.simpleName}: ${error.message}"), "none")
            throw error
        }
        // A mutation breaks one output of the stream on purpose, to show the grade changes
        val emitted = OutputMutation.fromEnvironment()?.apply(result.emitted) ?: result.emitted
        ResultRows.append(scenarioName, rep, result.notes, streamHash(emitted))
        ResultRows.dump(scenarioName, rep, emitted, result.uploadMode)
        ResultRows.storage(scenarioName, rep, result.storage)
        if (ParityNetwork.isOn) ParityRecords.write(scenarioName, rep, result.network, result.emitted)
    }

    /** A geofence scenario (`REPLAY_MODULE=geofence`): the same row and dump, from [GeofenceReplayRunner]; the hash covers the markers and the SDK's `io=out` records. */
    private fun replayGeofence(file: File) {
        val scenario = runCatching { GeofenceScenarioLoader.load(file) }.getOrElse { error ->
            ResultRows.append(scenarioName, rep, listOf("unreadable: ${error.message}"), "none")
            throw error
        }
        val result = try {
            GeofenceReplayRunner(RuntimeEnvironment.getApplication()).run(scenario)
        } catch (error: Throwable) {
            ResultRows.append(scenarioName, rep, listOf("run threw ${error.javaClass.simpleName}: ${error.message}"), "none")
            throw error
        }
        println("geofence run: ${result.stepCount} steps in ${result.elapsedMs} ms")
        val emitted = OutputMutation.fromEnvironment()?.apply(result.emitted) ?: result.emitted
        val text = emitted.filter { it.isMarker || it.io == "out" }.joinToString("\n") { record ->
            "${record.ev}|${record.io}|" + record.fields.toSortedMap().entries.joinToString(" ") { "${it.key}=${it.value}" }
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
        ResultRows.append(scenarioName, rep, result.notes, hash)
        ResultRows.dump(scenarioName, rep, emitted, "none")
    }

    /**
     * The run's markers and outputs, with anonymous ids replaced by first-appearance aliases and
     * the log's call ids and SDK instances left out, hashed: how many distinct streams a scenario
     * gives over its reps.
     */
    private fun streamHash(emitted: List<Emitted>): String {
        val anonymous = mutableMapOf<String, Int>()
        val text = emitted.filter { it.isMarker || it.isOutput }.joinToString("\n") { record ->
            val fields = record.fields.filterKeys { it !in UNSTABLE }.toSortedMap().map { (key, value) ->
                if (key == "anon") "anon=#" + anonymous.getOrPut(value) { anonymous.size } else "$key=$value"
            }
            "${record.ev}|${record.io}|${fields.joinToString(" ")}"
        }
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }.take(16)
    }

    companion object {
        /** The scenario and rep a run process replays; set only by [ReplayFileTest]. */
        const val RUN_SCENARIO = "REPLAY_RUN_SCENARIO"
        const val RUN_REP = "REPLAY_RUN_REP"

        // The log's JVM-wide counters, which differ between runs of the same scenario
        private val UNSTABLE = setOf("call", "sdk")

        /** The one run this process's environment names, or a skipping placeholder: a parameterised class with none errors. */
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} rep {1}")
        fun parameters(): List<Array<Any?>> {
            val name = System.getenv(RUN_SCENARIO)
            val rep = System.getenv(RUN_REP)?.toIntOrNull()
            val file = ScenarioFiles.discover().firstOrNull { ScenarioFiles.nameOf(it) == name }
            if (name == null || rep == null || file == null) return listOf(arrayOf("no run named", 0, null))
            return listOf(arrayOf(name, rep, file))
        }
    }
}

/** A run process's entry point: replays the run its environment names, then exits as a process does. */
object OneRun {
    @JvmStatic
    fun main(args: Array<String>) {
        val result = JUnitCore().run(ReplayRunTest::class.java)
        result.failures.forEach { System.err.println(it.trace) }
        // Segment's threads would keep the JVM alive; a process that is done ends
        exitProcess(if (result.wasSuccessful()) 0 else 1)
    }
}

/** Result rows, the format the harness gate reads: one file per process. */
internal object ResultRows {
    val dir: File = System.getenv("CIO_DATAPIPELINES_RESULTS")?.takeIf { it.isNotBlank() }?.let(::File)
        ?: File("build/datapipelines-replay")

    // A run process writes its run's file, which ReplayFileTest checks for; any other process, a file of its own
    private val file = run {
        val name = System.getenv(ReplayRunTest.RUN_SCENARIO)
        val rep = System.getenv(ReplayRunTest.RUN_REP)
        if (name != null && rep != null) runFile(name, rep.toInt()) else File(dir, "results-${ScenarioFiles.PLATFORM}-${UUID.randomUUID()}.ndjson")
    }

    fun runFile(scenario: String, rep: Int) = File(dir, "results-${ScenarioFiles.PLATFORM}-$scenario-rep$rep.ndjson")

    @Synchronized
    fun append(scenario: String, rep: Int, notes: List<String>, hash: String) {
        dir.mkdirs()
        file.appendText("${row(scenario, rep, notes, hash)}\n")
    }

    /** A row with no stream, for a run that ended without writing its own. */
    @Synchronized
    fun appendTo(target: File, scenario: String, rep: Int, notes: List<String>) {
        target.parentFile?.mkdirs()
        target.appendText("${row(scenario, rep, notes, "none")}\n")
    }

    private fun row(scenario: String, rep: Int, notes: List<String>, hash: String) = buildJsonObject {
        put("platform", ScenarioFiles.PLATFORM)
        put("scenario", scenario)
        put("rep", rep)
        put("mode", "basic")
        put("notes", JsonArray(notes.map(::JsonPrimitive)))
        put("hash", hash)
    }

    /** What the app's storage held after the run (normalized), for comparing builds: `storage/<scenario>-rep<rep>.json`. */
    @Synchronized
    fun storage(scenario: String, rep: Int, files: Map<String, String>) {
        val storageDir = File(dir, "storage").apply { mkdirs() }
        File(storageDir, "$scenario-rep$rep.json").writeText(
            buildJsonObject { files.forEach { (name, content) -> put(name, content) } }.toString() + "\n"
        )
    }

    /**
     * Raw records, in emission order, what the harness grades: `dump/<scenario>-<rep>.txt`. The first
     * two lines describe the run, not its stream: `-1 run uploads mode=<mode>`, where Segment's uploads
     * went, and `-1 run decisions recorded=flush,gate`, the SDK decisions the stream records
     * ([FLUSH_REQUEST], [UPLOAD_GATE]), which the grader needs before it grades I5.
     */
    @Synchronized
    fun dump(scenario: String, rep: Int, emitted: List<Emitted>, uploadMode: String) {
        val dumpDir = File(dir, "dump").apply { mkdirs() }
        File(dumpDir, "$scenario-$rep.txt").writeText(
            "-1 run uploads mode=$uploadMode\n-1 run decisions recorded=flush,gate\n" + emitted.joinToString("\n", postfix = "\n") { record ->
                "${record.index} ${record.io} ${record.ev} " + record.fields.entries.joinToString(" ") { "${it.key}=${it.value}" }
            }
        )
    }
}
