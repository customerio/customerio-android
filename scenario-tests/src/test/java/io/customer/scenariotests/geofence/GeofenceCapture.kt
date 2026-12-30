package io.customer.scenariotests.geofence

import io.customer.geofence.GeofenceLogTail
import io.customer.scenariotests.Emitted
import io.customer.sdk.core.util.CioLogLevel
import io.customer.sdk.core.util.Logger

/**
 * The SDK logger for a geofence run, and its record stream: the runner's step and input markers and
 * every geofence log tail (`ev=… io=…`, at any level, as geofence's replay reads them), in the order
 * they happen. The harness grades the decisions among them (`tools/grade_geofence.py`).
 */
internal class GeofenceCapture : Logger {
    override var logLevel: CioLogLevel = CioLogLevel.DEBUG
    private val lock = Object()
    private val emitted = mutableListOf<Emitted>()
    private val uncaught = mutableListOf<String>()

    override fun setLogDispatcher(dispatcher: ((CioLogLevel, String) -> Unit)?) = Unit
    override fun info(message: String, tag: String?) = record(message)
    override fun debug(message: String, tag: String?) = record(message)
    override fun error(message: String, tag: String?, throwable: Throwable?) = record(message)

    private fun record(message: String) {
        // The scope provider's last-resort handler: a coroutine on an SDK scope threw
        if (message.startsWith(UNCAUGHT)) synchronized(lock) { uncaught += message.removePrefix(UNCAUGHT).trim() }
        val index = message.lastIndexOf(GeofenceLogTail.DELIMITER)
        if (index < 0) return
        val fields = linkedMapOf<String, String>()
        for (token in message.substring(index + GeofenceLogTail.DELIMITER.length).split(" ")) {
            val parts = token.split("=", limit = 2)
            if (parts.size != 2) return
            fields[parts[0]] = parts[1]
        }
        val ev = fields.remove("ev") ?: return
        val io = fields.remove("io") ?: return
        synchronized(lock) { emitted += Emitted(emitted.size, ev, io, fields) }
    }

    /** Puts an input in the stream right before the runner feeds it ([fed] false when it can't). */
    fun mark(step: GeofenceStep, input: GeofenceRecord, fed: Boolean) = synchronized(lock) {
        val fields = linkedMapOf("step" to "s${step.index}", "at" to step.at.toString())
        if (!fed) fields["fed"] = "no"
        emitted += Emitted(emitted.size, input.ev, Emitted.MARKER, fields)
    }

    fun emittedSnapshot(): List<Emitted> = synchronized(lock) { emitted.toList() }

    fun uncaught(): List<String> = synchronized(lock) { uncaught.toList() }

    private companion object {
        const val UNCAUGHT = "Uncaught exception in SDK coroutine:"
    }
}
