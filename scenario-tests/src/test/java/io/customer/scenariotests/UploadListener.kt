package io.customer.scenariotests

import com.segment.analytics.kotlin.core.RequestFactory
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URL

/**
 * Segment's upload host in every run but parity's: a local socket that accepts each connection, puts
 * an upload attempt in the run's stream (`io=net`, after whatever was emitted before it) and resets
 * the connection before a byte is read. An upload fails as it did against the unreachable host (an
 * I/O error, so Segment keeps the batch for the next flush). The attempts are in the dump for reading a
 * run by hand; nothing grades them, since when Segment uploads is Segment's and the SDK's upload gate's
 * business (I5 grades the SDK's flush request, [FLUSH_REQUEST], and I6 the upload gate's verdicts where
 * a file states them). A file with `os.uploads_succeed` turns later uploads into successes ([answers]).
 * `REPLAY_UPLOADS=unreachable` goes back to the unreachable host. The settings host stays unreachable.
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

    /**
     * For a scenario with `os.uploads_succeed`, registered for each process before the SDK builds
     * Segment (the same test seam parity mode uses). Until the input, every connection is Segment's
     * own (`super`), so uploads reach this listener and fail as in any other run. From the input on, an
     * upload is answered in memory: the body Segment writes is read in full, the attempt goes in the
     * stream with `answered=200` and Segment gets 200, as from a server that took the batch. The
     * listener's socket only resets, and Segment's uploads are HTTPS, so a 200 can't come from it. The
     * settings fetch is never answered: it stays unreachable.
     */
    val answers: RequestFactory = object : RequestFactory() {
        override fun openConnection(url: String): HttpURLConnection =
            if (succeed && !URL(url).path.endsWith("/settings")) {
                InterceptedConnection(URL(url)) { _, _, _, _ ->
                    capture.uploadAttempt(answered = HttpURLConnection.HTTP_OK)
                    HttpURLConnection.HTTP_OK
                }
            } else {
                super.openConnection(url)
            }
    }

    @Volatile
    private var succeed = false

    /** Uploads succeed from now on ([answers]). */
    fun succeedFromNow() {
        succeed = true
    }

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
