package io.customer.scenariotests

import java.io.File
import java.nio.file.Files
import org.amshove.kluent.shouldBeEmpty
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldContain
import org.amshove.kluent.shouldNotBeNull
import org.amshove.kluent.shouldNotContain
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The file suite must not be able to pass by accident: every way a scenario or a run can be wrong
 * has to show up, and an empty directory has to find nothing rather than pass.
 */
class ReplayFileSelfTest {

    private val header = """{"k":"scenario","v":1,"name":"self","platform":"any","module":"datapipelines","t0":"2026-01-01T00:00:00.000+00:00","source":{"kind":"authored"}}"""
    private val start = """{"k":"when","at":0.0,"ev":"process.start","session":1}"""
    private val init = """{"k":"when","at":0.0,"ev":"api.initialize"}"""
    private val identify = """{"k":"when","at":1.0,"ev":"api.identify","user":"A"}"""
    private val identified = """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","anon":"anon0"}"""
    private val track = """{"k":"when","at":2.0,"ev":"api.track","event":"e1"}"""
    private val tracked = """{"k":"then","at":2.0,"ev":"segment.track","event":"e1","user":"A","anon":"anon0"}"""

    /** A file of [lines] after the start and init every scenario opens with: steps i0, i1 in group 0. */
    private fun scenario(vararg lines: String) = FileScenario.from(ScenarioFileLoader.parse((listOf(header, start, init) + lines).joinToString("\n")))

    private fun load(vararg lines: String) = FileScenario.from(ScenarioFileLoader.parse((listOf(header) + lines).joinToString("\n")))

    /** A run's record stream, built in emission order. */
    private class Stream {
        val records = mutableListOf<Emitted>()

        fun marker(step: String, ev: String, group: Int) = apply {
            records += Emitted(records.size, ev, Emitted.MARKER, mapOf("step" to step, "group" to "$group"))
        }

        fun out(ev: String, vararg fields: Pair<String, String>) = apply { records += Emitted(records.size, ev, "out", fields.toMap()) }
    }

    private fun started() = Stream().marker("i0", "process.start", 0).marker("i1", "api.initialize", 0)

    // Loader

    @Test
    fun malformedLine_expectRejected() {
        assertThrows(IllegalArgumentException::class.java) { scenario(identify, "{not json") }
    }

    @Test
    fun unknownKind_expectRejectedByName() {
        val error = assertThrows(IllegalArgumentException::class.java) { scenario("""{"k":"note","at":2.0,"ev":"api.track","event":"e1"}""") }
        error.message.orEmpty() shouldContain "'note'"
    }

    @Test
    fun recordWithoutAt_expectRejected() {
        assertThrows(IllegalArgumentException::class.java) { scenario("""{"k":"when","ev":"api.track","event":"e1"}""") }
    }

    @Test
    fun unknownThenField_expectRejected() {
        // A typo would otherwise drop the check silently
        listOf(
            """{"k":"then","at":1.0,"ev":"segment.identify","usr":"A"}""",
            """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","may_lose":true}""",
            """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","only":"ios"}""",
            """{"k":"then","at":1.0,"ev":"segment.track","event":"e","p.":"x"}"""
        ).forEach { line ->
            val error = assertThrows(IllegalArgumentException::class.java) { scenario(identify, line) }
            error.message.orEmpty() shouldContain "unknown field"
        }
        scenario(identify, """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","anon":"anon0","token":"t","p.email":"x"}""")
    }

    @Test
    fun carriedList_expectOnlyDistinctDelegatedFieldsTheLineStates() {
        val carriedLine = """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","anon":"anon0","carried":["user","anon"]}"""
        ScenarioFileLoader.parse(listOf(header, start, init, identify, carriedLine).joinToString("\n"))
            .records.single { it.kind == ScenarioFileRecord.Kind.THEN }.carried shouldBeEqualTo setOf("user", "anon")
        scenario(identify, carriedLine)
        listOf(
            """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","carried":["event"]}""",
            """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","carried":["token"]}""",
            """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","carried":["user","user"]}""",
            """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","carried":"user"}""",
            """{"k":"then","at":1.0,"ev":"segment.identify","user":"A","carried":[1]}"""
        ).forEach { line -> assertThrows(IllegalArgumentException::class.java) { scenario(identify, line) } }
        // Only a `then` lists what it carries
        assertThrows(IllegalArgumentException::class.java) { scenario("""{"k":"when","at":1.0,"ev":"api.identify","user":"A","carried":["user"]}""") }
    }

    @Test
    fun relaunchSharingAStep_expectRejected() {
        val relaunch = """{"k":"when","at":2.0,"ev":"process.start","session":2}"""
        val error = assertThrows(IllegalArgumentException::class.java) { scenario(identify, track, relaunch) }
        error.message.orEmpty() shouldContain "relaunch"
        // Its own step, followed by inputs at the same `at`, is fine
        scenario(identify, relaunch.replace("2.0", "1.5"), """{"k":"when","at":1.5,"ev":"api.initialize"}""").groups.size shouldBeEqualTo 3
    }

    @Test
    fun inputOrOutputOutsideTheVocabulary_expectRejected() {
        listOf(
            """{"k":"when","at":1.0,"ev":"bus.push_metric","delivery":"d1","metric":"opened"}""",
            """{"k":"when","at":1.0,"ev":"harness.kill"}""",
            """{"k":"then","at":0.0,"ev":"getters","user":"A"}""",
            """{"k":"when","at":1.0,"ev":"api.identify","user":"A","traits":2}""",
            """{"k":"when","at":1.0,"ev":"api.identify"}"""
        ).forEach { line -> assertThrows(IllegalArgumentException::class.java) { scenario(line) } }
    }

    @Test
    fun malformedTimeline_expectRejected() {
        // Inputs out of `at` order, a `then` no input group owns, a file that doesn't open with a fresh start, a skipped session
        assertThrows(IllegalArgumentException::class.java) { scenario(track, identify) }
        assertThrows(IllegalArgumentException::class.java) { scenario(identify, """{"k":"then","at":1.5,"ev":"segment.identify","user":"A"}""") }
        assertThrows(IllegalArgumentException::class.java) { load(init, start) }
        assertThrows(IllegalArgumentException::class.java) { scenario("""{"k":"when","at":1.0,"ev":"process.start","session":3}""") }
    }

    @Test
    fun noImplicitInit_expectOnlyTheFilesInputs() {
        val fileScenario = load(start, identify, """{"k":"when","at":3.0,"ev":"process.start","session":2}""")
        fileScenario.inputs.map { it.input } shouldBeEqualTo listOf(Input.ProcessStart(1), Input.Identify("A"), Input.ProcessStart(2))
    }

    @Test
    fun inputsWithTheSameAt_expectOneGroupEachThenFallsIn() {
        val fileScenario = scenario(identify, identified, track, tracked)
        fileScenario.groups.map { group -> group.inputs.map { it.stepId } } shouldBeEqualTo listOf(listOf("i0", "i1"), listOf("i2"), listOf("i3"))
        val error = assertThrows(IllegalArgumentException::class.java) {
            scenario(identify, """{"k":"then","at":1.5,"ev":"segment.identify","user":"A"}""")
        }
        error.message.orEmpty() shouldContain "matches no input's `at`"
    }

    @Test
    fun pushInputs_expectEachFedThroughItsOwnDoor() {
        val fileScenario = scenario(
            """{"k":"when","at":1.0,"ev":"os.push_token","token":"a1a1a1a1"}""",
            """{"k":"when","at":2.0,"ev":"os.push_delivered","delivery":"d1","token":"a1a1a1a1"}""",
            """{"k":"then","at":2.0,"ev":"http.post","path":"/track","event":"Report Delivery Event","p.deliveryId":"d1"}""",
            """{"k":"when","at":3.0,"ev":"os.push_opened","delivery":"d1","token":"a1a1a1a1"}""",
            """{"k":"when","at":4.0,"ev":"os.silent_push","delivery":"d2","token":"a1a1a1a1"}"""
        )
        fileScenario.unsupported.shouldBeEmpty()
        fileScenario.inputs.drop(2).map { it.input } shouldBeEqualTo listOf(
            Input.PushToken("a1a1a1a1"),
            Input.PushDelivered("d1", "a1a1a1a1"),
            Input.PushOpened("d1", "a1a1a1a1"),
            Input.SilentPush("d2", "a1a1a1a1")
        )
    }

    @Test
    fun hungOsServices_expectFedAsOsInputs() {
        val fileScenario = scenario(
            """{"k":"when","at":1.0,"ev":"os.keystore_hung"}""",
            """{"k":"when","at":2.0,"ev":"os.token_fetch_hung"}"""
        )
        fileScenario.unsupported.shouldBeEmpty()
        fileScenario.inputs.drop(2).map { it.input } shouldBeEqualTo listOf(Input.KeystoreHung, Input.TokenFetchHung)
    }

    @Test
    fun timeAndUploadInputs_expectFedAsOsInputs() {
        val fileScenario = scenario(
            """{"k":"when","at":1.0,"ev":"os.time_passes","seconds":25}""",
            """{"k":"when","at":1.0,"ev":"os.uploads_succeed"}"""
        )
        fileScenario.unsupported.shouldBeEmpty()
        fileScenario.inputs.drop(2).map { it.input } shouldBeEqualTo listOf(Input.TimePasses(25), Input.UploadsSucceed)
        listOf(
            """{"k":"when","at":1.0,"ev":"os.time_passes"}""",
            """{"k":"when","at":1.0,"ev":"os.time_passes","seconds":0}""",
            """{"k":"when","at":1.0,"ev":"os.time_passes","seconds":"soon"}"""
        ).forEach { line -> assertThrows(IllegalArgumentException::class.java) { scenario(line) } }
    }

    @Test
    fun storedUserWrites_expectSettledOnlyOnceTheStoresThreadIsIdle() {
        // A thread named and run as the SDK's store runs its writes
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, StoredUserWrites.THREAD_NAME) }
        try {
            val release = java.util.concurrent.CountDownLatch(1)
            executor.execute { release.await() }
            StoredUserWrites.settle(timeoutMs = 200) shouldBeEqualTo false
            release.countDown()
            StoredUserWrites.settle(timeoutMs = 2_000) shouldBeEqualTo true
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun uploadGateThen_expectAWhyAndOnlyTheVerdictsFields() {
        val background = """{"k":"when","at":1.0,"ev":"os.app_backgrounded"}"""
        scenario(background, """{"k":"then","at":1.0,"ev":"upload.gate","why":"retry","queued":4,"allowed":1}""")
        scenario(background, """{"k":"then","at":1.0,"ev":"upload.gate","why":"healthy"}""")
        listOf(
            """{"k":"then","at":1.0,"ev":"upload.gate","allowed":1}""",
            """{"k":"then","at":1.0,"ev":"upload.gate","why":"retry","event":"e1"}""",
            """{"k":"then","at":1.0,"ev":"upload.gate","why":"retry","carried":[]}""",
            """{"k":"then","at":1.0,"ev":"upload.gate","why":"backof"}""",
            """{"k":"then","at":1.0,"ev":"upload.gate","why":"retry","allowed":1.0}""",
            """{"k":"then","at":1.0,"ev":"upload.gate","why":"retry","queued":"one"}""",
            """{"k":"then","at":1.0,"ev":"upload.gate","why":"retry","allowed":-1}""",
            """{"k":"then","at":1.0,"ev":"sdk.flush","why":"app_backgrounded"}"""
        ).forEach { line -> assertThrows(IllegalArgumentException::class.java) { scenario(background, line) } }
    }

    @Test
    fun inputThisSuiteCannotFeed_expectKeptUnsupportedInItsGroup() {
        val osToken = """{"k":"when","at":1.0,"ev":"os.push_token","token":"a1a1a1a1"}"""
        val registered = """{"k":"then","at":1.0,"ev":"segment.track","event":"Device Created or Updated","token":"a1a1a1a1"}"""
        val fileScenario = FileScenario.from(
            ScenarioFileLoader.parse(listOf(header, start, init, osToken, registered).joinToString("\n")),
            unsupported = setOf("os.push_token")
        )
        fileScenario.unsupported shouldBeEqualTo listOf("os.push_token")
        fileScenario.groups[1].inputs.single().input shouldBeEqualTo null
        // Its `then` still loads: the harness grades it as missing, since nothing feeds the input that makes it
        fileScenario.groups[1].stepId shouldBeEqualTo "i2"
    }

    // Mutations

    @Test
    fun outputMutations_expectTheFirstTrackBroken() {
        fun shape(records: List<Emitted>) = records.joinToString(" ") { if (it.isMarker) it.fields.getValue("step") else "${it.fields["event"] ?: it.ev}${it.fields["user"]?.let { user -> "@$user" }.orEmpty()}" }
        val stream = started()
            .marker("i2", "api.track", 1).out("segment.track", "event" to "e1").out("segment.identify")
            .marker("i3", "api.track", 2).out("segment.track", "event" to "e2")
            .records
        shape(OutputMutation("drop").apply(stream)) shouldBeEqualTo "i0 i1 i2 segment.identify i3 e2"
        shape(OutputMutation("duplicate").apply(stream)) shouldBeEqualTo "i0 i1 i2 e1 e1 segment.identify i3 e2"
        shape(OutputMutation("swap").apply(stream)) shouldBeEqualTo "i0 i1 i2 segment.identify e1 i3 e2"
        OutputMutation("swap").apply(stream).map { it.index } shouldBeEqualTo stream.indices.toList()
        assertThrows(IllegalArgumentException::class.java) { OutputMutation("garble") }
    }

    @Test
    fun wrongUserMutation_expectTheFirstOutputCarryingANonEmptyUserBroken() {
        fun users(records: List<Emitted>) = records.filter { it.isOutput }.map { "${it.ev}:${it.fields["user"]}" }
        val stream = started()
            .marker("i2", "api.identify", 1).out("segment.track", "event" to "e1").out("segment.track", "event" to "e2", "user" to "")
            .out("segment.identify", "user" to "A").out("segment.track", "event" to "e3", "user" to "A")
            .records
        users(OutputMutation("wrong_user").apply(stream)) shouldBeEqualTo
            listOf("segment.track:null", "segment.track:", "segment.identify:mallory", "segment.track:A")
        // Nothing carries a user: the stream stays as it was
        val anonymous = started().marker("i2", "api.track", 1).out("segment.track", "event" to "e1", "user" to "").records
        OutputMutation("wrong_user").apply(anonymous) shouldBeEqualTo anonymous
    }

    @Test
    fun payloadMutations_expectTheFirstOutputCarryingTheFieldBroken() {
        val stream = started()
            .marker("i2", "api.track", 1).out("segment.track", "event" to "e1", "user" to "A")
            .out("http.post", "path" to "/track", "event" to "Report Delivery Event", "p.deliveryId" to "d1", "p.metric" to "delivered")
            .out("segment.track", "event" to "Report Delivery Event", "p.deliveryId" to "d2", "p.metric" to "opened")
            .records
        fun fields(records: List<Emitted>) = records.filter { it.isOutput }.map { it.fields }

        fields(OutputMutation("missing_field").apply(stream)) shouldBeEqualTo listOf(
            mapOf("event" to "e1", "user" to "A"),
            mapOf("event" to "Report Delivery Event"),
            mapOf("event" to "Report Delivery Event", "p.deliveryId" to "d2", "p.metric" to "opened")
        )
        fields(OutputMutation("wrong_delivery").apply(stream)).map { it["p.deliveryId"] } shouldBeEqualTo listOf(null, "d9", "d2")
        // Nothing carries the field: the stream stays as it was
        val plain = started().marker("i2", "api.track", 1).out("segment.track", "event" to "e1").records
        OutputMutation("missing_field").apply(plain) shouldBeEqualTo plain
        OutputMutation("wrong_delivery").apply(plain) shouldBeEqualTo plain
    }

    // The log tail

    @Test
    fun logTail_expectEachPairSplitAtItsFirstEqualsAndPercentDecoded() {
        val parsed = LogTail.parse(
            "[CIO] handed off to Segment || ev=segment.track io=out call=3 event=Device%20Created%20or%20Updated " +
                "user= token=dGVzdA%3AAPA91b%3Dx p.device%20os=35 p.city=Z%C3%BCrich%2C%20%7C%25 p.raw=a=b"
        )
        parsed.shouldNotBeNull()
        parsed.ev shouldBeEqualTo "segment.track"
        parsed.fields shouldBeEqualTo mapOf(
            "call" to "3",
            "event" to "Device Created or Updated",
            "user" to "",
            "token" to "dGVzdA:APA91b=x",
            "p.device os" to "35",
            "p.city" to "Zürich, |%",
            // Split at the first `=`: an unencoded one later stays in the value
            "p.raw" to "a=b"
        )
        LogTail.decode("%f0%9f%98%80") shouldBeEqualTo "\uD83D\uDE00"
        LogTail.parse("not a tail line") shouldBeEqualTo null
        LogTail.parse("x || ev=segment.track io=out broken") shouldBeEqualTo null
    }

    @Test
    fun logTailMalformedEscape_expectNotParsed() {
        // A harness error: the capture notes the line and the run is unexpected
        listOf("event=a%2", "event=a%zz", "event=%", "event=%C3", "event=%+1").forEach { pair ->
            LogTail.parse("x || ev=segment.track io=out $pair") shouldBeEqualTo null
        }
    }

    // Discovery

    @Test
    fun emptyDirectory_expectNothingDiscovered() {
        val dir = Files.createTempDirectory("replay-empty").toFile().apply { deleteOnExit() }
        ScenarioFiles.discover(dir).shouldBeEmpty()
    }

    @Test
    fun scenariosUnset_expectNoDirectory() {
        ScenarioFiles.resolve(override = null) shouldBeEqualTo null
        ScenarioFiles.resolve(override = " ") shouldBeEqualTo null
    }

    @Test
    fun overrideThatIsNotADirectory_expectRejected() {
        assertThrows(IllegalStateException::class.java) { ScenarioFiles.resolve(override = "/no/such/dir") }
    }

    @Test
    fun otherModulesOrPlatformsFile_expectNotDiscovered() {
        val dir = Files.createTempDirectory("replay-mixed").toFile().apply { deleteOnExit() }
        File(dir, "drive${ScenarioFiles.SUFFIX}").writeText("""{"k":"scenario","name":"drive","platform":"android","source":{"kind":"recorded"}}""" + "\n")
        File(dir, "fence${ScenarioFiles.SUFFIX}").writeText("""{"k":"scenario","name":"fence","module":"geofence","platform":"any","source":{"kind":"authored"}}""" + "\n")
        File(dir, "ios${ScenarioFiles.SUFFIX}").writeText("""{"k":"scenario","name":"ios","module":"datapipelines","platform":"ios","source":{"kind":"recorded"}}""" + "\n")
        File(dir, "ours${ScenarioFiles.SUFFIX}").writeText(header + "\n")

        // Each module finds only its own file in the same directory, whichever module this run replays
        ScenarioFiles.discover(dir, module = ScenarioFiles.MODULE).map { it.name } shouldBeEqualTo listOf("ours${ScenarioFiles.SUFFIX}")
        ScenarioFiles.discover(dir, module = "geofence").map { it.name } shouldBeEqualTo listOf("fence${ScenarioFiles.SUFFIX}")
    }

    @Test
    fun unreadableHeader_expectKeptSoTheRunFailsOnIt() {
        val dir = Files.createTempDirectory("replay-broken").toFile().apply { deleteOnExit() }
        File(dir, "broken${ScenarioFiles.SUFFIX}").writeText("not json\n")

        ScenarioFiles.discover(dir).map { it.name } shouldBeEqualTo listOf("broken${ScenarioFiles.SUFFIX}")
        assertThrows(IllegalArgumentException::class.java) { ScenarioFileLoader.load(File(dir, "broken${ScenarioFiles.SUFFIX}")) }
    }

    @Test
    fun sdkConfigInHeader_expectLifecycleEventsOnForThatScenarioOnly() {
        val withLifecycle = header.replace("}}", """},"sdk_config":{"track_application_lifecycle_events":true}}""")

        FileScenario.from(ScenarioFileLoader.parse(listOf(withLifecycle, start, init).joinToString("\n"))).sdkConfig.trackApplicationLifecycleEvents shouldBeEqualTo true
        scenario().sdkConfig.trackApplicationLifecycleEvents shouldBeEqualTo false
    }

    @Test
    fun unknownSdkConfigKey_expectRejected() {
        val typo = header.replace("}}", """},"sdk_config":{"track_lifecycle":true}}""")

        assertThrows(IllegalArgumentException::class.java) { ScenarioFileLoader.parse(listOf(typo, start, init).joinToString("\n")) }
    }
}

/** The runner against the SDK, as an app with the push module: an OS token arrives, an unfed input is noted. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReplayRunnerSelfTest {

    @Test
    fun osTokenFedAndInputThisSuiteCannotFeedNoted() {
        val fileScenario = FileScenario.from(
            ScenarioFileLoader.parse(
                listOf(
                    """{"k":"scenario","v":1,"name":"self","platform":"any","module":"datapipelines","t0":"2026-01-01T00:00:00.000+00:00","source":{"kind":"authored"}}""",
                    """{"k":"when","at":0.0,"ev":"process.start","session":1}""",
                    """{"k":"when","at":0.0,"ev":"api.initialize"}""",
                    """{"k":"when","at":1.0,"ev":"os.push_token","token":"a1a1a1a1"}""",
                    """{"k":"then","at":1.0,"ev":"segment.track","event":"Device Created or Updated","token":"a1a1a1a1"}""",
                    """{"k":"when","at":2.0,"ev":"api.screen","event":"home"}""",
                    """{"k":"then","at":2.0,"ev":"segment.screen","event":"home"}"""
                ).joinToString("\n")
            ),
            unsupported = setOf("api.screen")
        )
        val result = ReplayRunner(RuntimeEnvironment.getApplication(), writeKey = "replay-self-test").run(fileScenario)

        result.notes shouldBeEqualTo listOf("unsupported input: api.screen")
        result.emitted.filter { it.isMarker }.map { "${it.fields["step"]} ${it.ev} ${it.fields["fed"] ?: "yes"}" } shouldBeEqualTo
            listOf("i0 process.start yes", "i1 api.initialize yes", "i2 os.push_token yes", "i3 api.screen no")
        result.emitted.filter { it.isOutput }.map { it.ev } shouldNotContain "segment.screen"
    }

    @Test
    fun identify_expectTheStoreThreadTheSnapshotWaitsFor() {
        val fileScenario = FileScenario.from(
            ScenarioFileLoader.parse(
                listOf(
                    """{"k":"scenario","v":1,"name":"self","platform":"any","module":"datapipelines","t0":"2026-01-01T00:00:00.000+00:00","source":{"kind":"authored"}}""",
                    """{"k":"when","at":0.0,"ev":"process.start","session":1}""",
                    """{"k":"when","at":0.0,"ev":"api.initialize"}""",
                    """{"k":"when","at":1.0,"ev":"api.identify","user":"A"}""",
                    """{"k":"then","at":1.0,"ev":"segment.identify","user":"A"}"""
                ).joinToString("\n")
            )
        )
        val result = ReplayRunner(RuntimeEnvironment.getApplication(), writeKey = "replay-self-test").run(fileScenario)

        // The SDK's store thread is named as StoredUserWrites expects: renamed, the wait would find no
        // thread and the snapshot would race the write
        Thread.getAllStackTraces().keys.map { it.name } shouldContain StoredUserWrites.THREAD_NAME
        result.storage.values.any { it.contains("""<string name="cio_secure_user_id">A</string>""") } shouldBeEqualTo true
    }
}

/** Runs in processes of their own: one row per run, and a row for a run that ended without one. */
class RunProcessesSelfTest {

    @Test
    fun eachRunInAProcessOfItsOwn_expectOneRowPerRunAndMissingRowsWritten() {
        val scenarios = Files.createTempDirectory("replay-runs-scenarios").toFile().apply { deleteOnExit() }
        File(scenarios, "self${ScenarioFiles.SUFFIX}").writeText(
            listOf(
                """{"k":"scenario","v":1,"name":"self","platform":"any","module":"datapipelines","t0":"2026-01-01T00:00:00.000+00:00","source":{"kind":"authored"}}""",
                """{"k":"when","at":0.0,"ev":"process.start","session":1}""",
                """{"k":"when","at":0.0,"ev":"api.initialize"}""",
                """{"k":"when","at":1.0,"ev":"api.track","event":"e1"}""",
                """{"k":"then","at":1.0,"ev":"segment.track","event":"e1"}"""
            ).joinToString("\n")
        )
        val results = Files.createTempDirectory("replay-runs-results").toFile().apply { deleteOnExit() }
        val environment = mapOf(ScenarioFiles.OVERRIDE to scenarios.path, "CIO_DATAPIPELINES_RESULTS" to results.path, "REPLAY_MUTATION" to "")

        val problems = RunProcesses(parallel = 2, extraEnvironment = environment)
            .runAll(listOf(ScenarioRun("self", 1), ScenarioRun("self", 2), ScenarioRun("absent", 1)))

        problems.map { it.substringBefore(" (log:") } shouldBeEqualTo listOf("absent rep 1: exited with 0 without a result row")
        val rows = results.listFiles { file -> file.name.startsWith("results-") }.orEmpty().sortedBy { it.name }
            .flatMap { it.readLines() }
            .map { line -> Regex(""""scenario":"([^"]+)","rep":(\d+).*"notes":\[([^\]]*)\]""").find(line)?.destructured?.toList() }
        rows shouldBeEqualTo listOf(
            listOf("absent", "1", "\"run process exited with 0 without a result row\""),
            listOf("self", "1", ""),
            listOf("self", "2", "")
        )
        // Each run's stream is dumped for the harness to grade; a run that ended without a row has none
        File(results, "dump").list().orEmpty().sorted() shouldBeEqualTo listOf("self-1.txt", "self-2.txt")
    }
}
