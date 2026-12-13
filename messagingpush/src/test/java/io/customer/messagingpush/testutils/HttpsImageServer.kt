package io.customer.messagingpush.testutils

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.rules.ExternalResource

/**
 * Serves images over HTTPS on localhost, since push carousel cards must be https URLs. The certificate in
 * `tls/localhost.p12` is self-signed for localhost and trusted only while this rule runs.
 */
class HttpsImageServer : ExternalResource() {
    private val server = MockWebServer()
    private val responses = ConcurrentHashMap<String, () -> MockResponse>()
    private val requestedPaths = ConcurrentLinkedQueue<String>()
    private lateinit var previousSocketFactory: SSLSocketFactory

    override fun before() {
        val password = "test-only".toCharArray()
        val keyStore = KeyStore.getInstance("PKCS12").apply {
            HttpsImageServer::class.java.getResourceAsStream("/tls/localhost.p12").use { load(it, password) }
        }
        val keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keyStore, password) }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keyStore) }
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        server.useHttps(tls.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                request.path?.let(requestedPaths::add)
                return responses[request.path]?.invoke() ?: MockResponse().setResponseCode(404)
            }
        }
        server.start()
        previousSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
    }

    override fun after() {
        HttpsURLConnection.setDefaultSSLSocketFactory(previousSocketFactory)
        server.shutdown()
    }

    /** An https URL for a PNG filled with [color], 2:1 by default. [Bitmap.Config.RGBA_F16] makes it 16 bits a channel. */
    fun image(color: Int, config: Bitmap.Config = Bitmap.Config.ARGB_8888, width: Int = 200, height: Int = 100): String {
        val png = png(color, config, width, height)
        return serve { MockResponse().setBody(Buffer().write(png)) }
    }

    /** An https URL for a PNG whose header reads but whose compressed pixel data is broken. */
    fun undecodableImage(): String {
        val png = png(0)
        val pixels = png.indexOfChunk("IDAT")
        val length = ByteBuffer.wrap(png, pixels - 4, 4).int
        png.fill(0xFF.toByte(), fromIndex = pixels + 4, toIndex = pixels + 4 + length)
        return serve { MockResponse().setBody(Buffer().write(png)) }
    }

    /**
     * An https URL for an image whose first byte arrives after 7 s and each next one 4 s later, so a read that
     * starts before an 8 s deadline ends after it. Short enough for the server to stop when the test ends.
     */
    fun stalledImage(): String {
        val png = png(0)
        return serve {
            MockResponse().setBody(Buffer().write(png)).setBodyDelay(7, TimeUnit.SECONDS).throttleBody(1, 4, TimeUnit.SECONDS)
        }
    }

    /** An https URL that answers 404. */
    fun missingImage(): String = server.url("/missing.png").toString()

    fun requestCount(url: String): Int = requestedPaths.count { path -> server.url(path).toString() == url }

    private fun png(color: Int, config: Bitmap.Config = Bitmap.Config.ARGB_8888, width: Int = 200, height: Int = 100): ByteArray {
        val png = ByteArrayOutputStream()
        Bitmap.createBitmap(width, height, config).apply { eraseColor(color) }
            .compress(Bitmap.CompressFormat.PNG, 100, png)
        return png.toByteArray()
    }

    private fun ByteArray.indexOfChunk(type: String): Int =
        (0..size - type.length).first { start -> type.indices.all { this[start + it] == type[it].code.toByte() } }

    private fun serve(response: () -> MockResponse): String {
        val path = "/image-${responses.size}.png"
        responses[path] = response
        return server.url(path).toString()
    }
}
