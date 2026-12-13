package io.customer.scenariotests

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import com.google.firebase.messaging.RemoteMessage
import io.customer.datapipelines.di.registerSegmentCoroutineConfiguration
import io.customer.datapipelines.di.registerSegmentRequestFactory
import io.customer.messagingpush.CustomerIOFirebaseMessagingService
import io.customer.messagingpush.ModuleMessagingPushFCM
import io.customer.sdk.CustomerIO
import io.customer.sdk.CustomerIOConfigBuilder
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.di.setupAndroidComponent
import io.customer.sdk.core.util.Clock
import io.customer.sdk.core.util.CioLogLevel
import io.customer.sdk.core.util.Logger
import io.customer.sdk.events.Metric
import io.customer.sdk.events.TrackMetric as SdkTrackMetric
import java.io.File
import java.time.Duration
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.util.ReflectionHelpers

class RunResult(
    /** Every record of the run, in emission order: the runner's input markers, the SDK's hand-off log, its HTTP requests. */
    val emitted: List<Emitted>,
    /** Inputs that couldn't be fed or threw, and lines that couldn't be read. */
    val notes: List<String>,
    /** Parity mode only: the requests Segment's uploads made to the run's server. */
    val network: List<ParityInterceptor.Request> = emptyList(),
    /** What the app's storage holds after the last step: each SharedPreferences file, normalized ([StorageSnapshot]). */
    val storage: Map<String, String> = emptyMap(),
    /** Where Segment's uploads went ([UploadListener.modeOf]), for the dump; the grader no longer reads it. */
    val uploadMode: String = UploadListener.UNREACHABLE
)

/**
 * Runs a [FileScenario] against the SDK on Robolectric, as an app with the push module (FCM). It
 * only feeds inputs and reads outputs: it puts a marker in the record stream for each input, feeds
 * it through the public API or, for the OS, through the entry points a device uses and the seams
 * the SDK reads ([OperatingSystem]), and lets time pass when the file's `at` moves on. The outputs
 * are the SDK's hand-off log lines and the HTTP requests it sends ([HandOffCapture]). Segment is
 * built as production builds it, except that its work runs on threads the runner controls
 * ([SegmentThreads]); it is never read.
 */
internal class ReplayRunner(private val application: Application, private val writeKey: String) {
    private val capture = HandOffCapture()
    private val notes = linkedSetOf<String>()
    private val os = OperatingSystem(capture)
    private val parity = ParityNetwork.fromEnvironment()
    private val segment = SegmentThreads()
    private val uploads = UploadListener.fromEnvironment(capture)
    private val clock = ReplayClock()
    private lateinit var mode: RunMode

    // Whether the scenario turns uploads into successes at some point ([UploadListener.answers])
    private var answersUploads = false

    // Whether the app initialized the SDK in the current process: the OS delivers a new token only then
    private var initialized = false
    private var everInitialized = false

    // The user the inputs so far leave identified, for the settled check; and the step being run
    private var expectedUser: String? = null
    private var step = 0

    // The options the scenario sets on top of the suite's config
    private var sdkConfig = SdkConfig()

    // The app's Activities on screen, and those the user left by going to the background
    private val onScreen = mutableListOf<ActivityController<Activity>>()
    private val left = mutableListOf<ActivityController<Activity>>()

    // Whether the current process has yet to open its launch Activity, at the end of its first step
    private var launchPending = false

    fun run(scenario: FileScenario): RunResult {
        sdkConfig = scenario.sdkConfig
        answersUploads = uploads != null && scenario.inputs.any { it.input == Input.UploadsSucceed }
        try {
            scenario.groups.forEachIndexed { index, group ->
                step = index
                if (index > 0) {
                    timePasses()
                    // Parity mode: Segment gets time too, as it would between steps on a phone
                    parity?.let { network -> notes += network.awaitStep(::uploadedSoFar, index - 1) }
                }
                // Calls in one step come back to back: Segment applies them only once time passes
                segment.hold()
                group.inputs.forEach(::feed)
                if (launchPending) launch()
            }
            timePasses()
            // Parity mode: Segment uploads what the SDK handed it, on its own threads
            parity?.let { network -> notes += network.drain(::uploadedSoFar) }
            capture.malformedLines().forEach { notes += "unparsed hand-off line: $it" }
            // A Segment the runner doesn't control would make every timing result meaningless
            if (everInitialized && segment.instancesBuilt == 0) notes += "Segment coroutine hook never used: Segment ran on its own threads"
            // The SDK's stored user lands on a thread time passing doesn't count: wait for it to reach disk
            StoredUserWrites.settle()
            val storage = StorageSnapshot.of(application, writeKey)
            return RunResult(capture.emittedSnapshot(), notes.toList(), parity?.requests().orEmpty(), storage, UploadListener.modeOf(uploads))
        } finally {
            CustomerIO.clearInstance()
            uploads?.close()
        }
    }

    /** Hand-offs so far that Segment turns into an uploaded event. */
    private fun uploadedSoFar(): Int = capture.emittedSnapshot().count { it.isOutput && it.ev in UPLOADED }

    private fun feed(input: FileInput) {
        val fed = input.input
        capture.mark(input, fed = fed != null)
        when (fed) {
            null -> notes += "unsupported input: ${input.ev}"
            is Input.ProcessStart -> startProcess(fed.session)
            Input.Initialize -> attempt(input) {
                CustomerIO.initialize(config())
                initialized = true
                everInitialized = true
            }
            is Input.PushPermission -> os.pushGranted = fed.granted
            is Input.KeystoreHung -> HungKeystore.install()
            is Input.TokenFetchHung -> os.tokenFetchHung = true
            is Input.DiskHung -> HungDisk.hang()
            is Input.PushToken -> attempt(input) { givePushToken(fed.token) }
            is Input.PushDelivered -> attempt(input) {
                CustomerIOFirebaseMessagingService.onMessageReceived(application, RemoteMessage(pushPayload(fed.deliveryId, fed.token)))
            }
            is Input.PushOpened -> attempt(input) { tap(fed.deliveryId, fed.token) }
            is Input.SilentPush -> attempt(input) {
                CustomerIOFirebaseMessagingService.onMessageReceived(application, RemoteMessage(silentPushPayload(fed.deliveryId, fed.token)))
            }
            Input.AppBackgrounded -> attempt(input) { leaveApp() }
            Input.AppForegrounded -> attempt(input) { returnToApp() }
            is Input.Network -> mode.networkConnected = fed.connected
            is Input.TimePasses -> clock.advance(fed.seconds)
            Input.UploadsSucceed -> uploads?.takeIf { answersUploads }?.succeedFromNow()
                ?: run { notes += "os.uploads_succeed: no upload listener in this run (${UploadListener.modeOf(uploads)})" }
            else -> attempt(input) { call(CustomerIO.instance(), fed) }
        }
    }

    /** A call that throws is the SDK's answer to it; the run notes it and goes on. */
    private fun attempt(input: FileInput, block: () -> Unit) {
        runCatching(block).onFailure { error -> notes += "${input.describe()} threw ${error.javaClass.simpleName}: ${error.message}" }
    }

    private fun call(sdk: CustomerIO, input: Input) {
        when (input) {
            is Input.Identify -> {
                sdk.identify(input.userId)
                expectedUser = input.userId
            }
            is Input.Track -> sdk.track(input.name)
            is Input.Screen -> sdk.screen(input.title)
            is Input.SetProfileAttributes -> sdk.setProfileAttributes(input.attributes)
            is Input.SetDeviceAttributes -> sdk.setDeviceAttributes(input.attributes)
            Input.ClearIdentify -> {
                sdk.clearIdentify()
                expectedUser = null
            }
            is Input.RegisterDeviceToken -> sdk.registerDeviceToken(input.token)
            Input.DeleteDeviceToken -> sdk.deleteDeviceToken()
            is Input.TrackMetric -> sdk.trackMetric(
                SdkTrackMetric.Push(metric = metricOf(input.metric), deliveryId = input.deliveryId, deviceToken = input.token)
            )
            // All four are read before any is recorded: a getter that throws leaves no record
            Input.ReadIdentity -> {
                val userId = sdk.userId
                val isUserIdentified = sdk.isUserIdentified
                val anonymousId = sdk.anonymousId
                val registeredDeviceToken = sdk.registeredDeviceToken
                capture.identity(userId, isUserIdentified, anonymousId, registeredDeviceToken)
            }
            else -> error("not an API call: $input")
        }
    }

    /**
     * The OS holds [token] from now on. A running SDK hears about a changed token through the
     * messaging service's `onNewToken`; otherwise the push module's fetch reads it at launch.
     */
    private fun givePushToken(token: String) {
        val previous = os.pushToken
        os.pushToken = token
        if (initialized && token != previous) CustomerIOFirebaseMessagingService.onNewToken(application, token)
    }

    /** A Customer.io push's data payload, as FCM hands it over. */
    private fun pushPayload(deliveryId: String, token: String) = Bundle().apply {
        putString(DELIVERY_ID_KEY, deliveryId)
        putString(DELIVERY_TOKEN_KEY, token)
        putString("title", "Scenario push")
        putString("body", "Delivery $deliveryId")
    }

    /** A Customer.io silent push's data payload, as FCM hands it over: the background delivery keys only. */
    private fun silentPushPayload(deliveryId: String, token: String) = Bundle().apply {
        putString(BACKGROUND_DELIVERY_ID_KEY, deliveryId)
        putString(BACKGROUND_DELIVERY_TOKEN_KEY, token)
    }

    /**
     * The user taps the push: the tray notification FCM shows launches the app's launcher activity
     * with the push's data as extras.
     */
    private fun tap(deliveryId: String, token: String) {
        onScreen += Robolectric.buildActivity(Activity::class.java, launcherIntent().putExtras(pushPayload(deliveryId, token))).setup()
        // A tap in a process's first step is what launched it: the tapped Activity is its launch Activity
        launchPending = false
    }

    /**
     * The app's launch Activity opens, as the launcher opens it on a device once the app's
     * `Application.onCreate` (where the SDK is initialized) has returned: created, started and
     * resumed at the end of the process's first step. Scenarios that call the SDK before
     * initializing it stand for an app that initializes late, after its Activity is up.
     */
    private fun launch() {
        launchPending = false
        runCatching { onScreen += launcherActivity().setup() }
            .onFailure { error -> notes += "the launch Activity threw ${error.javaClass.simpleName}: ${error.message}" }
    }

    /**
     * The user leaves the app: each Activity on screen pauses and stops. The process lifecycle
     * reports the stop [PROCESS_STOP_DELAY] after the last Activity stopped, which the main looper's
     * clock passes here.
     */
    private fun leaveApp() {
        onScreen.forEach { it.pause().stop() }
        left += onScreen
        onScreen.clear()
        shadowOf(Looper.getMainLooper()).idleFor(PROCESS_STOP_DELAY)
        logProcessState("the user left the app")
    }

    /**
     * The user returns to the app: the Activities left restart and resume, as a device brings a
     * stopped Activity back (`onRestart`, then `onStart`), or the launcher Activity opens. A stopped
     * Activity has to go through restart: the framework clears its stopped flag only there, and with
     * the flag still set its next stop is skipped, so leaving the app a second time would never reach
     * the process lifecycle.
     */
    private fun returnToApp() {
        if (left.isEmpty()) {
            onScreen += launcherActivity().create().start().resume()
        } else {
            left.forEach { it.restart().resume() }
        }
        onScreen += left
        left.clear()
        logProcessState("the user returned to the app")
    }

    /**
     * The process lifecycle, as androidx.startup attaches it when a process starts on a device,
     * before `Application.onCreate`: Robolectric runs no startup initializer, so it would stay
     * INITIALIZED. Attached once per run, at the first process start: each run is a JVM of its own,
     * and the process lifecycle lives as long as the JVM ([processDies] brings it back to created
     * for a relaunch). Through reflection, as the SDK's dependency isn't on this module's compile path.
     */
    private fun attachProcessLifecycle() {
        // What ProcessLifecycleInitializer does, which refuses to run outside startup; the owner's
        // init is internal, its name suffixed per build
        runCatching {
            Class.forName("androidx.lifecycle.LifecycleDispatcher").getMethod("init", Context::class.java).invoke(null, application)
            val companion = Class.forName("androidx.lifecycle.ProcessLifecycleOwner").getField("Companion").get(null)
            companion.javaClass.methods.single { it.name.startsWith("init") && it.parameterTypes.contentEquals(arrayOf(Context::class.java)) }
                .invoke(companion, application)
        }.onFailure { error -> notes += "os.app_backgrounded: the process lifecycle could not be attached (${(error.cause ?: error).javaClass.simpleName})" }
    }

    /**
     * For the run's log: the process lifecycle is what the push module watches to hand off deliveries
     * on return. Read through reflection, as the SDK's dependency isn't on this module's compile path.
     */
    private fun logProcessState(moment: String) {
        val state = runCatching {
            val owner = Class.forName("androidx.lifecycle.ProcessLifecycleOwner").getMethod("get").invoke(null)
            val lifecycle = owner.javaClass.getMethod("getLifecycle").invoke(owner)
            lifecycle.javaClass.getMethod("getCurrentState").invoke(lifecycle)
        }.getOrElse { error -> "unreadable (${error.javaClass.simpleName})" }
        // With the SDK's clock, to read a run's upload backoff timing by hand
        println("process lifecycle after $moment: $state (SDK clock elapsedRealtime=${clock.elapsedRealtime()} ms)")
    }

    private fun launcherActivity(): ActivityController<Activity> = Robolectric.buildActivity(Activity::class.java, launcherIntent())

    /** What the launcher sends to open the app. */
    private fun launcherIntent(): Intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setClass(application, Activity::class.java)

    /** Files spell metrics in lowercase, as the backend does; the API takes the enum. */
    private fun metricOf(name: String): Metric = Metric.values().firstOrNull { it.name.equals(name, ignoreCase = true) }
        ?: throw IllegalArgumentException("no metric '$name'")

    /**
     * The suite's fixed config: public builder options only, and the push module with its defaults.
     * Lifecycle events are off unless the scenario turns them on (`sdk_config`): every other
     * scenario would have to list them.
     */
    private fun config() = CustomerIOConfigBuilder(application, writeKey)
        // The hand-off log is written at debug level only, as on a device
        .logLevel(CioLogLevel.DEBUG)
        // Nothing leaves the process: Segment's settings fetch and uploads fail on the spot, uploads at
        // the runner's listener, which notes each attempt
        .apiHost(uploads?.host ?: UNREACHABLE_HOST)
        .cdnHost(UNREACHABLE_HOST)
        .trackApplicationLifecycleEvents(sdkConfig.trackApplicationLifecycleEvents)
        .addCustomerIOModule(ModuleMessagingPushFCM())
        .let { builder -> parity?.configure(builder) ?: builder }
        .build()

    /**
     * The OS starts the app process. Session 1 is a fresh install: a wiped data directory, and the
     * OS's scheduler and WorkManager set up for the run. A later session is a relaunch in this same
     * process: the SDK's own test reset stops the running instance (Segment shut down, the SDK's
     * state cleared), and the new process starts over the same disk with the OS's state kept.
     */
    private fun startProcess(session: Int) {
        if (session == 1) {
            wipeAppData()
            mode = RunMode(application, segment).also { it.installOs() }
            attachProcessLifecycle()
        } else {
            CustomerIO.clearInstance()
            processDies()
        }
        initialized = false
        launchPending = true
        // The seams a process has before the app touches the SDK: its log, its clock, its dispatchers, the OS
        SDKComponent.overrideDependency<Logger>(capture)
        SDKComponent.overrideDependency<Clock>(clock)
        parity?.installForProcess()
        if (answersUploads) uploads?.let { SDKComponent.registerSegmentRequestFactory(it.answers) }
        SDKComponent.registerSegmentCoroutineConfiguration(segment::coroutineConfiguration)
        mode.installDispatchers()
        os.install(SDKComponent.setupAndroidComponent(application))
    }

    /**
     * The previous process dies, and nothing in it hears about its Activities going away. The
     * Activity callbacks it registered die with it: the SDK's own were unregistered by its reset, and
     * the rest (the SDK's Segment plugins for lifecycle events and screens, which outlive a reset)
     * are dropped here, all but the process lifecycle's, which belongs to this JVM. Its Activities are then destroyed, so the process lifecycle reports the app
     * stopped and the new process starts as one does: created, not started.
     */
    private fun processDies() {
        val callbacks = ReflectionHelpers.getField<MutableList<Application.ActivityLifecycleCallbacks>>(application, "mActivityLifecycleCallbacks")
        synchronized(callbacks) {
            callbacks.filterNot { it.javaClass.name.startsWith(PROCESS_LIFECYCLE_PACKAGE) }.forEach { dropped ->
                callbacks.remove(dropped)
                println("relaunch: dropped the old process's Activity callbacks ${dropped.javaClass.name}")
            }
        }
        onScreen.forEach { it.pause().stop() }
        (onScreen + left).forEach { it.destroy() }
        onScreen.clear()
        left.clear()
        shadowOf(Looper.getMainLooper()).idleFor(PROCESS_STOP_DELAY)
        logProcessState("the old process died")
    }

    /** A fresh install: the app's data directory as the OS leaves it for a new app. */
    private fun wipeAppData() {
        val dataDir = application.dataDir
        File(dataDir, "shared_prefs").listFiles()?.forEach { prefs -> application.deleteSharedPreferences(prefs.name.removeSuffix(".xml")) }
        dataDir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun timePasses() {
        if (!mode.timePasses()) notes += "time never settled: the SDK's threads, Segment's, the scheduler, the main looper or WorkManager kept working"
        // Late output: anything the SDK hands off after time passed came from work the runner didn't
        // wait for, and would be graded in the wrong step
        val settled = capture.emittedSnapshot().size
        Thread.sleep(LATE_MS)
        // Upload attempts aren't hand-offs: Segment makes them on its own threads, whenever it flushes.
        // Nor are decisions: the flush request comes from a plugin inside Segment's event processing,
        // which can pass through Segment's state store, on threads the runner can't count, and the
        // upload gate's verdict from Segment's flush, so either can land just after time settled.
        // The grader bounds the flush request by the step's markers instead.
        val late = capture.emittedSnapshot().drop(settled).filter { it.io != Emitted.MARKER && it.io != Emitted.NET && it.io != Emitted.DECISION }
        if (late.isNotEmpty()) notes += "late output after step $step: " + late.joinToString(", ") { it.ev }
        // Settled check, for the run's log only (a note would fail runs where the SDK itself is right):
        // whether Segment has applied the user the inputs so far leave identified
        if (everInitialized && segment.instancesBuilt > 0) {
            val stored = segment.storedUserId()
            if (stored != expectedUser) println("segment unsettled after step $step: its store has user $stored, the inputs give $expectedUser")
        }
    }

    companion object {
        /** Host and path, as the builder takes them; nothing listens on port 1. The settings host, and the upload host with `REPLAY_UPLOADS=unreachable`. */
        const val UNREACHABLE_HOST = "127.0.0.1:1/v1"

        const val PROCESS_LIFECYCLE_PACKAGE = "androidx.lifecycle."

        /** More than the 700 ms the process lifecycle waits after the last Activity stops before it reports the app stopped. */
        val PROCESS_STOP_DELAY: Duration = Duration.ofSeconds(1)

        /** How long the SDK has to show it still had work going after time passed. */
        const val LATE_MS = 100L

        // A Customer.io push's own keys, from its payload
        const val DELIVERY_ID_KEY = "CIO-Delivery-ID"
        const val DELIVERY_TOKEN_KEY = "CIO-Delivery-Token"

        // A Customer.io silent push's keys, from its payload
        const val BACKGROUND_DELIVERY_ID_KEY = "CIO-Background-Delivery-ID"
        const val BACKGROUND_DELIVERY_TOKEN_KEY = "CIO-Background-Delivery-Token"

        // Hand-offs Segment turns into an uploaded event; a reset uploads nothing
        val UPLOADED = setOf("segment.identify", "segment.track", "segment.screen", "segment.alias", "segment.group")
    }
}
