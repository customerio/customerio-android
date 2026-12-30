package io.customer.scenariotests

import io.customer.sdk.core.util.CioLogLevel
import io.customer.sdk.core.util.Logger

/**
 * One record of the run, in emission order: a marker the runner put in before feeding an input
 * (`io=marker`), a line of the SDK's hand-off log (`io=in`, `io=out`), an HTTP request the SDK
 * sent (`io=out`, `http.<method>`), an identity read's record (`io=out`, [IDENTITY]), a decision the
 * SDK logged that isn't a hand-off (`io=decision`: [FLUSH_REQUEST], [UPLOAD_GATE]), or an upload
 * attempt the runner's listener reset (`io=net`). Decisions and upload attempts are neither outputs
 * nor part of the stream's hash.
 */
data class Emitted(val index: Int, val ev: String, val io: String, val fields: Map<String, String>) {
    /** What the SDK sends out or answers: a call into Segment, an HTTP request, an identity read. */
    val isOutput: Boolean get() = io == "out" && (ev.startsWith(SEGMENT_PREFIX) || ev.startsWith(HTTP_PREFIX) || ev == IDENTITY)
    val isMarker: Boolean get() = io == MARKER

    /** For a marker, the group of the input it marks. */
    val group: Int? get() = fields["group"]?.toIntOrNull()

    companion object {
        const val MARKER = "marker"
        const val NET = "net"
        const val DECISION = "decision"
    }
}

const val SEGMENT_PREFIX = "segment."
const val HTTP_PREFIX = "http."

/** An identity read's record: the getters as the caller read them, a null one written as empty. */
const val IDENTITY = "sdk.identity"

/**
 * The SDK's decision to flush Segment's queue because the app went to the background
 * (`ApplicationLifecyclePlugin`: on Application Backgrounded with lifecycle events on, on the process
 * lifecycle's stop with them off): the hand-off log's `ev=sdk.flush io=decision why=app_backgrounded`.
 * The grader's I5 checks it. With lifecycle events on the plugin runs inside Segment's event
 * processing, so the record can come just after the runner saw time settle; it isn't reported as late
 * output.
 */
const val FLUSH_REQUEST = "sdk.flush"

/**
 * The upload gate's verdict each time Segment's flush reads the queue: the hand-off log's
 * `ev=upload.gate io=decision queued=<n> allowed=<n> why=healthy|backoff|retry|empty`. It runs on
 * Segment's threads, whenever Segment flushes, so it isn't reported as late output either. The
 * harness's I6 grades it in the steps whose `then` lines state a verdict ([ScenarioVocabulary.decisions]).
 */
const val UPLOAD_GATE = "upload.gate"

/**
 * The SDK logger for the run, and the run's record stream: the runner's input markers, the hand-off
 * log's lines ([LogTail]: inputs, hand-offs and decisions) and the requests the network stand-in
 * received, in the order they happen. Other log lines are dropped.
 */
class HandOffCapture : Logger {
    override var logLevel: CioLogLevel = CioLogLevel.DEBUG
    private val lock = Object()
    private val emitted = mutableListOf<Emitted>()
    private val malformed = mutableListOf<String>()

    override fun setLogDispatcher(dispatcher: ((CioLogLevel, String) -> Unit)?) = Unit
    override fun info(message: String, tag: String?) = Unit
    override fun error(message: String, tag: String?, throwable: Throwable?) = Unit

    override fun debug(message: String, tag: String?) {
        if (!message.contains(LogTail.DELIMITER + "ev=")) return
        val parsed = LogTail.parse(message)
        synchronized(lock) {
            if (parsed == null) {
                malformed += message
            } else {
                emitted += Emitted(emitted.size, parsed.ev, parsed.io, parsed.fields)
            }
        }
    }

    /** Puts [input] in the stream, right before the runner feeds it (or would, when it can't: [fed] false). */
    fun mark(input: FileInput, fed: Boolean) = synchronized(lock) {
        val fields = linkedMapOf("step" to input.stepId, "group" to input.group.toString())
        if (!fed) fields["fed"] = "no"
        emitted += Emitted(emitted.size, input.ev, Emitted.MARKER, fields)
    }

    /** An HTTP request the SDK sent, as an output: `http.<method>` with its plain values, as a decoded log line holds them. */
    fun request(method: String, fields: List<Pair<String, String>>) = synchronized(lock) {
        emitted += Emitted(emitted.size, HTTP_PREFIX + method.lowercase(), "out", fields.toMap())
    }

    /** What the identity getters returned to the caller ([Input.ReadIdentity]); a null value is written as empty. */
    fun identity(userId: String?, isUserIdentified: Boolean, anonymousId: String?, registeredDeviceToken: String?) = synchronized(lock) {
        val fields = linkedMapOf(
            "p.userId" to userId.orEmpty(),
            "p.isUserIdentified" to isUserIdentified.toString(),
            "anon" to anonymousId.orEmpty(),
            "p.registeredDeviceToken" to registeredDeviceToken.orEmpty()
        )
        emitted += Emitted(emitted.size, IDENTITY, "out", fields)
    }

    /** An upload attempt Segment made: reset by the listener, or with [answered] the status it got ([UploadListener.answers]). */
    fun uploadAttempt(answered: Int? = null) = synchronized(lock) {
        emitted += Emitted(emitted.size, "upload.attempt", Emitted.NET, answered?.let { mapOf("answered" to it.toString()) } ?: emptyMap())
    }

    fun emittedSnapshot(): List<Emitted> = synchronized(lock) { emitted.toList() }
    fun malformedLines(): List<String> = synchronized(lock) { malformed.toList() }
}
