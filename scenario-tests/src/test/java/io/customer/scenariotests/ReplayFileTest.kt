package io.customer.scenariotests

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Replays the data pipelines scenario files ([ScenarioFiles]), every run (scenario × rep) in a JVM
 * of its own ([ReplayRunTest]), as a device runs each launch in a new process: nothing static
 * survives from one run into the next. Before any run starts it writes `manifest.json` (platform,
 * reps, the selected scenarios in run order), which the gate needs to tell what ran. Each run
 * process writes its own result row and dumps its stream; the harness repo's gate grades the dumps
 * and decides the verdict.
 * This fails only on harness health: a run that couldn't be read, threw, timed out, or ended
 * without a row (which then gets one here).
 *
 * Env: CIO_DATAPIPELINES_SCENARIOS, CIO_DATAPIPELINES_RESULTS (default build/datapipelines-replay),
 * REPLAY_REPS (default 1; the nightly runs 5), REPLAY_SCENARIOS (comma-separated names),
 * REPLAY_MUTATION ([OutputMutation]), REPLAY_PROCESSES (runs at once, default half the cores); for the manifest's `run` description,
 * REPLAY_RUN_SDK_COMMIT, REPLAY_RUN_SDK_DIRTY (true/false), REPLAY_RUN_HARNESS (the harness ref or
 * commit read) and REPLAY_RUN_GRADLE (the Gradle version), which the scripts set. Each run's console output goes to
 * `logs/<scenario>-<rep>.log`.
 */
class ReplayFileTest {

    @Test
    fun replay() {
        val selected = System.getenv("REPLAY_SCENARIOS")?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        val files = ScenarioFiles.discover().filter { selected == null || ScenarioFiles.nameOf(it) in selected }
        val scenarios = files.map(ScenarioFiles::nameOf)
        val runs = files.flatMap { file ->
            (1..REPS).map { rep -> ScenarioRun(ScenarioFiles.nameOf(file), rep, ScenarioFiles.runTimeoutSeconds(file)) }
        }
        assumeTrue("no data pipelines scenario files: set ${ScenarioFiles.OVERRIDE} to mobile-replay-harness/scenarios/datapipelines", runs.isNotEmpty())

        writeManifest(scenarios)

        val problems = RunProcesses(PROCESSES).runAll(runs)
        if (problems.isNotEmpty()) fail(problems.joinToString("\n"))
    }

    /**
     * What this run is about to replay, for the gate: each scenario named needs one row per rep. `run`
     * says what ran, for the report: the SDK and harness commits, the toolchain and the settings. A
     * value nobody passed in is null.
     */
    private fun writeManifest(scenarios: List<String>) {
        val manifest = buildJsonObject {
            put("platform", ScenarioFiles.PLATFORM)
            put("reps", REPS)
            put("scenarios", JsonArray(scenarios.map(::JsonPrimitive)))
            putJsonObject("run") {
                put("sdk_commit", env("REPLAY_RUN_SDK_COMMIT"))
                put("sdk_dirty", env("REPLAY_RUN_SDK_DIRTY")?.toBooleanStrictOrNull())
                put("harness", env("REPLAY_RUN_HARNESS"))
                putJsonObject("toolchain") {
                    put("java", "${System.getProperty("java.vendor")} ${System.getProperty("java.version")}")
                    put("gradle", env("REPLAY_RUN_GRADLE"))
                    put("robolectric_sdk", ReplayRunTest::class.java.getAnnotation(Config::class.java)?.sdk?.joinToString(","))
                }
                putJsonObject("settings") {
                    put("reps", REPS)
                    put("processes", PROCESSES)
                    put("mutation", env("REPLAY_MUTATION"))
                    put("network", env(ParityNetwork.MODE_ENV))
                }
            }
        }
        ResultRows.dir.mkdirs()
        File(ResultRows.dir, "manifest.json").writeText("$manifest\n")
    }

    private companion object {
        fun env(name: String): String? = System.getenv(name)?.takeIf { it.isNotBlank() }

        val REPS = System.getenv("REPLAY_REPS")?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        val PROCESSES = System.getenv("REPLAY_PROCESSES")?.toIntOrNull() ?: (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1)
    }
}

/** One run of [scenario]; [timeoutSeconds], when its file sets one, replaces the suite's. */
data class ScenarioRun(val scenario: String, val rep: Int, val timeoutSeconds: Long? = null) {
    override fun toString(): String = "$scenario rep $rep"
}

/**
 * Starts each run as a JVM of its own, [parallel] at a time, with this JVM's classpath and options:
 * the test runtime Gradle set up, plus C1-only compilation ([JIT]). [extraEnvironment] adds to what
 * the run inherits.
 */
internal class RunProcesses(
    private val parallel: Int,
    private val extraEnvironment: Map<String, String> = emptyMap(),
    private val timeoutSeconds: Long = 300
) {
    private val java = File(System.getProperty("java.home"), "bin/java").path
    private val classpath = System.getProperty("java.class.path")
    private val workingDirectory = File(System.getProperty("user.dir"))

    // The options Gradle started this JVM with (heap, --add-opens); android.jar has no java.lang.management to compile against
    private val options: List<String> = runCatching {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getRuntimeMXBean").invoke(null)
        @Suppress("UNCHECKED_CAST")
        Class.forName("java.lang.management.RuntimeMXBean").getMethod("getInputArguments").invoke(bean) as List<String>
    }.getOrDefault(emptyList()).filterNot { it.startsWith(JIT_OPTION_PREFIX) } + JIT

    /** Problems by run, empty when every run ended normally with its row. */
    fun runAll(runs: List<ScenarioRun>): List<String> {
        val pool = Executors.newFixedThreadPool(parallel)
        try {
            return runs.map { run -> pool.submit(Callable { launch(run) }) }.mapNotNull { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun launch(run: ScenarioRun): String? {
        val resultsDir = extraEnvironment["CIO_DATAPIPELINES_RESULTS"]?.let(::File) ?: ResultRows.dir
        val log = File(resultsDir, "logs/${run.scenario}-${run.rep}.log").apply { parentFile?.mkdirs() }
        val process = ProcessBuilder(listOf(java) + options + listOf("-cp", classpath, OneRun::class.java.name))
            .directory(workingDirectory)
            .redirectErrorStream(true)
            .redirectOutput(log)
            .apply {
                environment().putAll(extraEnvironment)
                environment()[ReplayRunTest.RUN_SCENARIO] = run.scenario
                environment()[ReplayRunTest.RUN_REP] = run.rep.toString()
            }
            .start()
        val timeout = run.timeoutSeconds ?: timeoutSeconds
        val finished = process.waitFor(timeout, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly().waitFor()
        val ended = if (finished) "exited with ${process.exitValue()}" else "timed out after $timeout s"

        val row = File(resultsDir, ResultRows.runFile(run.scenario, run.rep).name)
        if (!row.exists()) {
            // The gate still sees the run, as failed
            ResultRows.appendTo(row, run.scenario, run.rep, listOf("run process $ended without a result row"))
            return "$run: $ended without a result row (log: $log)"
        }
        return if (finished && process.exitValue() == 0) null else "$run: $ended (log: $log)"
    }

    private companion object {
        // A run lives about half a second: C2 compiling for it costs more CPU than it ever saves
        const val JIT_OPTION_PREFIX = "-XX:TieredStopAtLevel="
        const val JIT = "${JIT_OPTION_PREFIX}1"
    }
}
