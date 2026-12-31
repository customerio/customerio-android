package io.customer.messaginginapp.gist.presentation.engine

import android.content.Context
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.google.gson.JsonObject
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.random
import io.customer.messaginginapp.gist.data.model.engine.EngineWebConfiguration
import io.customer.messaginginapp.gist.data.model.engine.RendererSafeAreaInsets
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.state.InAppMessagingState
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.mockk.every
import io.mockk.mockk
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeFalse
import org.amshove.kluent.shouldBeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

/** Pins the message the SDK posts to the renderer page once it loads. */
@RunWith(RobolectricTestRunner::class)
class EngineWebViewRendererPayloadTest : IntegrationTest() {
    private val inAppMessagingManager: InAppMessagingManager = mockk(relaxed = true)

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency(inAppMessagingManager)
                    }
                }
            }
        )
        every { inAppMessagingManager.getCurrentState() } returns InAppMessagingState()
    }

    private fun engineWebView(capabilities: List<String> = emptyList()): EngineWebView {
        val engineWebView = EngineWebView(ApplicationProvider.getApplicationContext<Context>())
        engineWebView.setup(
            EngineWebConfiguration(
                siteId = String.random,
                dataCenter = String.random,
                messageId = String.random,
                instanceId = String.random,
                endpoint = "https://${String.random}",
                capabilities = capabilities
            )
        )
        return engineWebView
    }

    private val EngineWebView.webView: WebView get() = getChildAt(0) as WebView

    private fun EngineWebView.finishPageLoad() {
        val shadow = Shadows.shadowOf(webView)
        shadow.webViewClient.onPageFinished(webView, shadow.lastLoadedUrl)
    }

    private val EngineWebView.lastScript: String get() = Shadows.shadowOf(webView).lastEvaluatedJavascript

    private fun postedPayload(capabilities: List<String>): JsonObject {
        val engineWebView = engineWebView(capabilities)
        engineWebView.finishPageLoad()
        val json = engineWebView.lastScript.substringAfter("window.postMessage(").substringBefore(", '*');")
        engineWebView.releaseResources()
        return Gson().fromJson(json, JsonObject::class.java)
    }

    private fun String.dispatchedData(): JsonObject =
        Gson().fromJson(substringAfter("data: ").substringBeforeLast(" })"), JsonObject::class.java)

    @Test
    fun setup_givenCapabilities_expectSentNextToOptionsNotInsideThem() {
        val payload = postedPayload(capabilities = listOf("FullScreen"))

        payload.getAsJsonArray("capabilities").map { it.asString } shouldBeEqualTo listOf("FullScreen")
        payload.getAsJsonObject("options").has("capabilities").shouldBeFalse()
        payload.getAsJsonObject("options").has("messageId").shouldBeTrue()
    }

    @Test
    fun setup_givenNoCapabilities_expectNoCapabilitiesKey() {
        val payload = postedPayload(capabilities = emptyList())

        payload.has("capabilities").shouldBeFalse()
        payload.getAsJsonObject("options").has("capabilities").shouldBeFalse()
    }

    @Test
    fun updateSafeAreaInsets_givenLoadedPage_expectActionDispatchedWithAllFourEdges() {
        val engineWebView = engineWebView()
        engineWebView.finishPageLoad()

        engineWebView.updateSafeAreaInsets(RendererSafeAreaInsets(top = 52, right = 0, bottom = 24, left = 52))

        val data = engineWebView.lastScript.dispatchedData()
        data.get("action").asString shouldBeEqualTo "updateSafeAreaInsets"
        val insets = data.getAsJsonObject("safeAreaInsets")
        listOf("top", "right", "bottom", "left").map { insets.get(it).asInt } shouldBeEqualTo listOf(52, 0, 24, 52)
        engineWebView.releaseResources()
    }

    @Test
    fun updateSafeAreaInsets_givenSentBeforePageLoaded_expectResentOncePageLoads() {
        val engineWebView = engineWebView()
        engineWebView.updateSafeAreaInsets(RendererSafeAreaInsets(top = 52, right = 0, bottom = 24, left = 0))

        engineWebView.finishPageLoad()

        engineWebView.lastScript.dispatchedData().getAsJsonObject("safeAreaInsets").get("top").asInt shouldBeEqualTo 52
        engineWebView.releaseResources()
    }

    @Test
    fun updateSafeAreaInsets_givenUnchangedValue_expectNotDispatchedAgain() {
        val engineWebView = engineWebView()
        engineWebView.finishPageLoad()
        val insets = RendererSafeAreaInsets(top = 52, right = 0, bottom = 24, left = 0)
        engineWebView.updateSafeAreaInsets(insets)
        engineWebView.updateColorScheme("dark")

        engineWebView.updateSafeAreaInsets(insets.copy())

        engineWebView.lastScript.dispatchedData().get("action").asString shouldBeEqualTo "updateColorScheme"
        engineWebView.releaseResources()
    }
}
