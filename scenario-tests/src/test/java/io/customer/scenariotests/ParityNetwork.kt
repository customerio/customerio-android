package io.customer.scenariotests

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.RequestFactory
import com.segment.analytics.kotlin.core.platform.policies.CountBasedFlushPolicy
import com.segment.analytics.kotlin.core.platform.policies.FlushPolicy
import io.customer.datapipelines.di.registerSegmentRequestFactory
import io.customer.sdk.CustomerIOConfigBuilder
import io.customer.sdk.core.di.SDKComponent
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Parity mode (`REPLAY_NETWORK=parity`): every request Segment makes is answered inside the
 * run's process instead of failing at a closed port, and each upload is recorded, so a run says what
 * the SDK and Segment put on the wire. Two builds' records of the same scenario are compared by the
 * harness repo's `tools/parity_diff.py`; nothing here grades them.
 *
 * Segment builds its requests with a `RequestFactory`; the SDK's test seam
 * ([registerSegmentRequestFactory]) hands it [ParityInterceptor], whose connections never open a
 * socket. iOS answers the same requests with a `URLProtocol` (`ParityInterceptor.swift`): same
 * records, same flow.
 *
 * Unlike the replay suite, parity gives Segment time: after each step the runner flushes and waits
 * until that step's events were uploaded ([awaitStep]), as seconds pass between steps on a phone.
 * Android's Segment processes each call on a thread pool and stamps identity there, so without the
 * wait a call's identity depends on how far Segment got with the previous step's calls.
 */
internal class ParityNetwork private constructor() {
    private val interceptor = ParityInterceptor()
    private val flush = RunnerFlush()

    /** Points both hosts at the interceptor's host and hands Segment the runner's flush policy. */
    fun configure(builder: CustomerIOConfigBuilder): CustomerIOConfigBuilder =
        builder.apiHost(ParityInterceptor.API_HOST).cdnHost(ParityInterceptor.API_HOST).flushPolicies(flush.policies())

    /** In each process, before the SDK builds Segment: the SDK's DI is reset with the process. */
    fun installForProcess() {
        SDKComponent.registerSegmentRequestFactory(interceptor)
    }

    /** At the end: what [awaitStep] does, then one more flush and [GRACE_MS] for any extra copy. */
    fun drain(expectedEvents: () -> Int): List<String> {
        val notes = awaitEvents(expectedEvents, "the end").toMutableList()
        flush.flushNow()
        Thread.sleep(GRACE_MS)
        return notes
    }

    /** Between steps: every event handed off so far is uploaded before the next step starts. */
    fun awaitStep(expectedEvents: () -> Int, step: Int): List<String> {
        val notes = awaitEvents(expectedEvents, "step $step")
        interceptor.nextStep()
        return notes
    }

    /**
     * Flushes every [REFLUSH_MS] until the interceptor has [expectedEvents] (read again each round) or
     * time runs out: events still on their way through Segment's plugins miss a flush.
     */
    private fun awaitEvents(expectedEvents: () -> Int, at: String): List<String> {
        if (QUIET_WAIT) return awaitQuiet()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S)
        var nextFlush = 0L
        while (interceptor.eventCount() < expectedEvents() && System.nanoTime() < deadline) {
            if (System.nanoTime() >= nextFlush) {
                flush.flushNow()
                nextFlush = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REFLUSH_MS)
            }
            Thread.sleep(POLL_MS)
        }
        val expected = expectedEvents()
        val received = interceptor.eventCount()
        return if (received < expected) listOf("network: received $received of $expected events by $at") else emptyList()
    }

    /**
     * `REPLAY_PARITY_WAIT=quiet`: flushes every [REFLUSH_MS] until no new event has arrived for
     * [QUIET_MS], whatever the hand-off log says. For comparing a build with no hand-off log (nothing
     * to count) against one with it: both then wait the same way.
     */
    private fun awaitQuiet(): List<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_S)
        var lastCount = -1
        var lastChange = System.nanoTime()
        while (System.nanoTime() < deadline) {
            flush.flushNow()
            Thread.sleep(REFLUSH_MS)
            val count = interceptor.eventCount()
            if (count != lastCount) {
                lastCount = count
                lastChange = System.nanoTime()
            } else if (System.nanoTime() - lastChange >= TimeUnit.MILLISECONDS.toNanos(QUIET_MS)) {
                return emptyList()
            }
        }
        return listOf("network: uploads never went quiet")
    }

    fun requests(): List<ParityInterceptor.Request> = interceptor.requests()

    companion object {
        const val MODE_ENV = "REPLAY_NETWORK"

        private const val TIMEOUT_S = 20L
        private const val REFLUSH_MS = 250L
        private const val POLL_MS = 10L
        private const val GRACE_MS = 500L
        private const val QUIET_MS = 1_000L
        private val QUIET_WAIT = System.getenv("REPLAY_PARITY_WAIT") == "quiet"

        val isOn: Boolean get() = System.getenv(MODE_ENV) == "parity"

        /** The run's network in parity mode, null otherwise. */
        fun fromEnvironment(): ParityNetwork? = if (isOn) ParityNetwork() else null
    }
}

/**
 * The flush policies the runner gives Segment: its count-based default (20 events), and one that
 * only remembers the [Analytics] instance it was scheduled on, so the runner can flush it.
 */
private class RunnerFlush {
    @Volatile
    private var analytics: Analytics? = null

    fun policies(): List<FlushPolicy> = listOf(
        CountBasedFlushPolicy(DEFAULT_FLUSH_AT),
        object : FlushPolicy {
            override fun schedule(analytics: Analytics) {
                this@RunnerFlush.analytics = analytics
            }

            override fun shouldFlush(): Boolean = false
        }
    )

    /** Segment's public `Analytics.flush()` on the instance initialized last. */
    fun flushNow() {
        analytics?.flush()
    }

    private companion object {
        const val DEFAULT_FLUSH_AT = 20
    }
}

/**
 * Answers every request Segment builds, in memory: uploads get 200 and are recorded (gzip decoded);
 * the settings fetch gets 404, so Segment keeps the SDK's default settings, as when the CDN can't be
 * reached, and is not recorded (iOS's Segment skips it under tests).
 */
class ParityInterceptor : RequestFactory() {
    /** [step]: how many steps the runner had finished when the request was answered. */
    data class Request(val index: Int, val step: Int, val method: String, val host: String, val path: String, val body: String)

    private val lock = Any()
    private val received = mutableListOf<Request>()
    private var events = 0
    private var step = 0

    fun eventCount(): Int = synchronized(lock) { events }
    fun nextStep() = synchronized(lock) { step++ }
    fun requests(): List<Request> = synchronized(lock) { received.toList() }

    override fun openConnection(url: String): HttpURLConnection = InterceptedConnection(URL(url), ::answer)

    /** The status for one request, recording it unless it's the settings fetch. */
    private fun answer(method: String, url: URL, body: ByteArray, gzip: Boolean): Int {
        if (url.path.endsWith("/settings")) return HttpURLConnection.HTTP_NOT_FOUND
        val text = (if (gzip && body.isNotEmpty()) GZIPInputStream(body.inputStream()).readBytes() else body).toString(Charsets.UTF_8)
        synchronized(lock) {
            received += Request(received.size, step, method, url.host, url.path, text)
            events += batchSize(text)
        }
        return HttpURLConnection.HTTP_OK
    }

    private fun batchSize(body: String): Int =
        runCatching { (Json.parseToJsonElement(body) as JsonObject)["batch"] as JsonArray }.getOrNull()?.size ?: 0

    companion object {
        const val HOST = "parity.invalid"

        /** `host/path` without a scheme, as the config builder takes both hosts. */
        const val API_HOST = "$HOST/v1"
    }
}

/**
 * A connection that never opens a socket: the body Segment writes is kept, and the first look at
 * the response hands the request to [answer].
 */
internal class InterceptedConnection(
    url: URL,
    private val answer: (method: String, url: URL, body: ByteArray, gzip: Boolean) -> Int
) : HttpURLConnection(url) {
    private val body = ByteArrayOutputStream()
    private var status: Int? = null

    override fun connect() = Unit
    override fun disconnect() = Unit
    override fun usingProxy(): Boolean = false

    override fun getOutputStream(): OutputStream = body

    @Synchronized
    override fun getResponseCode(): Int = status ?: run {
        val gzip = getRequestProperty("Content-Encoding")?.contains("gzip") == true
        answer(if (doOutput) "POST" else requestMethod, url, body.toByteArray(), gzip).also { status = it }
    }

    override fun getResponseMessage(): String = if (responseCode == HTTP_OK) "OK" else "Not Found"

    override fun getInputStream(): InputStream {
        if (responseCode >= HTTP_BAD_REQUEST) throw FileNotFoundException(url.toString())
        return "{}".byteInputStream()
    }

    override fun getErrorStream(): InputStream? = if (responseCode >= HTTP_BAD_REQUEST) ByteArray(0).inputStream() else null
}

/**
 * A parity run's record: `network/<scenario>-rep<rep>.ndjson`, one line per uploaded event (a batch
 * is split into one line per event, in batch order), then one per request the SDK sent through its
 * own HTTP client. Values are as received; normalizing is the diff tool's job. iOS writes the same
 * shape.
 */
internal object ParityRecords {
    fun write(scenario: String, rep: Int, requests: List<ParityInterceptor.Request>, emitted: List<Emitted>) {
        val dir = java.io.File(ResultRows.dir, "network").apply { mkdirs() }
        val lines = mutableListOf<String>()
        requests.forEach { request ->
            val parsed = runCatching { Json.parseToJsonElement(request.body) as? JsonObject }.getOrNull()
            val batch = parsed?.get("batch") as? JsonArray
            if (batch == null) {
                lines += line("segment", request) { put("body", request.body) }
            } else {
                val envelope = JsonObject(parsed.filterKeys { it != "batch" })
                batch.forEachIndexed { position, event ->
                    lines += line("segment", request) {
                        put("position", position)
                        put("envelope", envelope)
                        put("event", event)
                    }
                }
            }
        }
        emitted.filter { it.isOutput && it.ev.startsWith(HTTP_PREFIX) }.forEach { record ->
            lines += buildJsonObject {
                put("source", "sdk")
                put("ev", record.ev)
                put("fields", JsonObject(record.fields.mapValues { JsonPrimitive(it.value) }))
            }.toString()
        }
        java.io.File(dir, "$scenario-rep$rep.ndjson").writeText(lines.joinToString("\n", postfix = "\n"))
    }

    private fun line(source: String, request: ParityInterceptor.Request, extra: JsonObjectBuilder.() -> Unit) =
        buildJsonObject {
            put("source", source)
            put("request", request.index)
            put("step", request.step)
            put("method", request.method)
            put("host", request.host)
            put("path", request.path)
            extra()
        }.toString()
}
