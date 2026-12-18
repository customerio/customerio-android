package io.customer.scenariotests

import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException

/**
 * Segment's upload host in every run but parity's: a local socket that accepts each connection, puts
 * an upload attempt in the run's stream (`io=net`, after whatever was emitted before it) and resets
 * the connection before a byte is read. An upload fails as it did against the unreachable host (an
 * I/O error, so Segment keeps the batch for the next flush). The attempts are in the dump for reading a
 * run by hand; nothing grades them, since when Segment uploads is Segment's and the SDK's upload gate's
 * business (I5 grades the SDK's flush request, [FLUSH_REQUEST]). `REPLAY_UPLOADS=unreachable` goes back
 * to the unreachable host. The settings host stays unreachable.
 *
 * Relies on: Segment handling a reset connection as it handles a refused one (an I/O error, the batch
 * kept for the next flush), and the saved upload host's port being the only storage it changes
 * (`compare_builds.py` reads it as the unreachable host's 1).
 *
 * Verified against: the unreachable host, same build (467550b5), interleaved, 2026-10-31. 8 scenarios
 * x 20 runs per side: the same outcomes. The two races most sensitive to timing, 200 runs per side in
 * 8 alternating rounds: the same outcomes, no new stream or storage state, and no rate shift (cold-launch
 * tap order 8 of 200 unreachable, 10 with the listener, p = 0.41; stored user after back-to-back
 * switches 20 and 14, p = 0.19).
 */
internal class UploadListener(private val capture: HandOffCapture) {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    /** Host and path, as the builder takes them. */
    val host: String = "127.0.0.1:${server.localPort}/v1"

    init {
        Thread({
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        capture.uploadAttempt()
                        // A reset, as a refused connection is: nothing is read and nothing is answered
                        socket.setSoLinger(true, 0)
                    }
                } catch (_: SocketException) {
                    // Closed at the end of the run
                }
            }
        }, "upload-listener").apply { isDaemon = true }.start()
    }

    fun close() = server.close()

    companion object {
        const val MODE_ENV = "REPLAY_UPLOADS"
        const val LISTENER = "listener"
        const val UNREACHABLE = "unreachable"
        const val PARITY = "parity"

        fun fromEnvironment(capture: HandOffCapture): UploadListener? =
            if (System.getenv(MODE_ENV) == UNREACHABLE || ParityNetwork.isOn) null else UploadListener(capture)

        /** The run's upload mode, as its dump records it: [LISTENER], [PARITY] (the parity server) or [UNREACHABLE]. */
        fun modeOf(listener: UploadListener?): String = when {
            listener != null -> LISTENER
            ParityNetwork.isOn -> PARITY
            else -> UNREACHABLE
        }
    }
}
