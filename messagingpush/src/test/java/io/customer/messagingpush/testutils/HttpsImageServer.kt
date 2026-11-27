package io.customer.messagingpush.testutils

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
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
 * Serves images over HTTPS on localhost, since push story pages must be https URLs. The certificate in
 * `tls/localhost.p12` is self-signed for localhost and trusted only while this rule runs.
 */
class HttpsImageServer : ExternalResource() {
    private val server = MockWebServer()
    private val images = ConcurrentHashMap<String, ByteArray>()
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
            override fun dispatch(request: RecordedRequest): MockResponse =
                images[request.path]?.let { MockResponse().setBody(Buffer().write(it)) } ?: MockResponse().setResponseCode(404)
        }
        server.start()
        previousSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
    }

    override fun after() {
        HttpsURLConnection.setDefaultSSLSocketFactory(previousSocketFactory)
        server.shutdown()
    }

    /** An https URL for a 2:1 PNG filled with [color]. */
    fun image(color: Int): String {
        val png = ByteArrayOutputStream()
        Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
            .compress(Bitmap.CompressFormat.PNG, 100, png)
        val path = "/image-${images.size}.png"
        images[path] = png.toByteArray()
        return server.url(path).toString()
    }

    /** An https URL that answers 404. */
    fun missingImage(): String = server.url("/missing.png").toString()
}
