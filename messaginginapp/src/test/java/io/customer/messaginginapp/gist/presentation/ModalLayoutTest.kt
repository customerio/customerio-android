package io.customer.messaginginapp.gist.presentation

import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import com.google.gson.JsonObject
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.messaginginapp.MessagingInAppModuleConfig
import io.customer.messaginginapp.ModuleMessagingInApp
import io.customer.messaginginapp.databinding.ActivityGistBinding
import io.customer.messaginginapp.gist.data.listeners.GistQueue
import io.customer.messaginginapp.gist.data.model.MessagePosition
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.mockk.mockk
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModalLayoutTest : IntegrationTest() {
    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<GistQueue>(mockk(relaxed = true))
                    }
                }
            }
        )
        ModuleMessagingInApp(MessagingInAppModuleConfig.Builder(siteId = "test-site-id").build()).attachToSDKComponent()
    }

    private fun binding(fullScreen: Boolean): ActivityGistBinding {
        val binding = ActivityGistBinding.inflate(LayoutInflater.from(ApplicationProvider.getApplicationContext()))
        binding.applySystemBarInsets(fullScreen = fullScreen)
        return binding
    }

    private fun ActivityGistBinding.layoutAt(width: Int, height: Int) {
        modalGistViewLayout.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        modalGistViewLayout.layout(0, 0, width, height)
    }

    private fun ActivityGistBinding.dispatch(top: Int, bottom: Int, ime: Int = 0, cutoutLeft: Int = 0) {
        val insets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.systemBars(), Insets.of(0, top, 0, bottom))
            .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(cutoutLeft, 0, 0, 0))
            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, ime))
            .setVisible(WindowInsetsCompat.Type.ime(), ime > 0)
            .build()
        ViewCompat.dispatchApplyWindowInsets(modalGistViewLayout, insets)
    }

    private fun ActivityGistBinding.recordMessageViewInsets(): List<WindowInsetsCompat> {
        val received = mutableListOf<WindowInsetsCompat>()
        ViewCompat.setOnApplyWindowInsetsListener(gistView) { _, insets ->
            received += insets
            insets
        }
        return received
    }

    private val ActivityGistBinding.padding: List<Int>
        get() = modalGistViewLayout.run { listOf(paddingLeft, paddingTop, paddingRight, paddingBottom) }

    private val ActivityGistBinding.messageSize: Pair<Int, Int>
        get() = gistView.layoutParams.run { width to height }

    private fun View.findWebView(): WebView? = when (this) {
        is WebView -> this
        is ViewGroup -> (0 until childCount).firstNotNullOfOrNull { getChildAt(it).findWebView() }
        else -> null
    }

    /** The last safe-area insets the renderer was sent, as top, right, bottom, left. */
    private val ActivityGistBinding.sentSafeAreaInsets: List<Int>?
        get() {
            val script = gistView.findWebView()?.let { Shadows.shadowOf(it).lastEvaluatedJavascript } ?: return null
            if (!script.contains("updateSafeAreaInsets")) return null
            val data = Gson().fromJson(script.substringAfter("data: ").substringBeforeLast(" })"), JsonObject::class.java)
            val insets = data.getAsJsonObject("safeAreaInsets")
            return listOf("top", "right", "bottom", "left").map { insets.get(it).asInt }
        }

    @Test
    fun applySystemBarInsets_givenNormalModal_expectOverlayPaddedClearOfBarsAndKeyboard() {
        val binding = binding(fullScreen = false)

        binding.dispatch(top = 100, bottom = 50, ime = 300)

        binding.padding shouldBeEqualTo listOf(0, 100, 0, 300)
        binding.sentSafeAreaInsets.shouldBeNull()
    }

    @Test
    fun applySystemBarInsets_givenFullScreenOnPhone_expectMessageFillsWindowAndRendererGetsBars() {
        val binding = binding(fullScreen = true)

        binding.dispatch(top = 100, bottom = 50, cutoutLeft = 40)
        binding.layoutAt(320, 470)

        binding.padding shouldBeEqualTo listOf(0, 0, 0, 0)
        binding.messageSize shouldBeEqualTo (ViewGroup.LayoutParams.MATCH_PARENT to ViewGroup.LayoutParams.MATCH_PARENT)
        binding.sentSafeAreaInsets shouldBeEqualTo listOf(100, 0, 50, 40)
    }

    @Test
    fun applySystemBarInsets_givenFullScreenOnPhoneWithKeyboard_expectFrameKeptAndKeyboardSentAsBottom() {
        val binding = binding(fullScreen = true)
        binding.layoutAt(320, 470)

        binding.dispatch(top = 100, bottom = 50, ime = 300)

        binding.padding shouldBeEqualTo listOf(0, 0, 0, 0)
        binding.messageSize shouldBeEqualTo (ViewGroup.LayoutParams.MATCH_PARENT to ViewGroup.LayoutParams.MATCH_PARENT)
        binding.sentSafeAreaInsets shouldBeEqualTo listOf(100, 0, 300, 0)
    }

    @Test
    fun applySystemBarInsets_givenFullScreenWithKeyboard_expectMessageViewGetsBarsAndCutoutButNoKeyboard() {
        val binding = binding(fullScreen = true)
        val received = binding.recordMessageViewInsets()

        binding.dispatch(top = 100, bottom = 50, ime = 300, cutoutLeft = 40)

        received.last().getInsets(WindowInsetsCompat.Type.ime()) shouldBeEqualTo Insets.NONE
        received.last().getInsets(WindowInsetsCompat.Type.systemBars()) shouldBeEqualTo Insets.of(0, 100, 0, 50)
        received.last().getInsets(WindowInsetsCompat.Type.displayCutout()) shouldBeEqualTo Insets.of(40, 0, 0, 0)
    }

    @Test
    fun applySystemBarInsets_givenNormalModalWithKeyboard_expectMessageViewGetsAllInsets() {
        val binding = binding(fullScreen = false)
        val received = binding.recordMessageViewInsets()

        binding.dispatch(top = 100, bottom = 50, ime = 300, cutoutLeft = 40)

        received.last().getInsets(WindowInsetsCompat.Type.ime()) shouldBeEqualTo Insets.of(0, 0, 0, 300)
        received.last().getInsets(WindowInsetsCompat.Type.systemBars()) shouldBeEqualTo Insets.of(0, 100, 0, 50)
        received.last().getInsets(WindowInsetsCompat.Type.displayCutout()) shouldBeEqualTo Insets.of(40, 0, 0, 0)
    }

    @Test
    @Config(qualifiers = "w320dp-h470dp-xhdpi")
    fun applySystemBarInsets_givenFullScreenOnDenseScreen_expectInsetsSentInDp() {
        val binding = binding(fullScreen = true)

        binding.dispatch(top = 101, bottom = 48)
        binding.layoutAt(640, 940)

        // Rounded up so content never sits under a bar.
        binding.sentSafeAreaInsets shouldBeEqualTo listOf(51, 0, 24, 0)
    }

    @Test
    @Config(qualifiers = "sw800dp-w800dp-h1280dp-mdpi")
    fun applySystemBarInsets_givenFullScreenOnTablet_expectCenteredBoxClearOfBars() {
        val binding = binding(fullScreen = true)
        binding.applyMessagePosition(MessagePosition.TOP, fullScreen = true)

        binding.dispatch(top = 24, bottom = 48)
        binding.layoutAt(800, 1280)

        binding.padding shouldBeEqualTo listOf(0, 0, 0, 0)
        // Width: 80% of 800, capped at 640. Height: 80% of 1280.
        binding.messageSize shouldBeEqualTo (640 to 1024)
        binding.modalGistViewLayout.gravity shouldBeEqualTo Gravity.CENTER
        // The box starts 128 from the top and bottom edges, past both bars.
        binding.sentSafeAreaInsets shouldBeEqualTo listOf(0, 0, 0, 0)
    }

    @Test
    @Config(qualifiers = "sw800dp-w800dp-h1280dp-mdpi")
    fun applySystemBarInsets_givenFullScreenOnTabletWithKeyboard_expectBoxKeptAndOverlapSentAsBottom() {
        val binding = binding(fullScreen = true)
        binding.layoutAt(800, 1280)

        binding.dispatch(top = 24, bottom = 48, ime = 400)

        binding.messageSize shouldBeEqualTo (640 to 1024)
        // The keyboard reaches 400 - 128 into the box.
        binding.sentSafeAreaInsets shouldBeEqualTo listOf(0, 0, 272, 0)
    }

    @Test
    @Config(qualifiers = "sw800dp-w800dp-h1280dp-mdpi")
    fun applySystemBarInsets_givenFullScreenOnTabletRotated_expectBoxResized() {
        val binding = binding(fullScreen = true)
        binding.dispatch(top = 24, bottom = 48)
        binding.layoutAt(800, 1280)

        binding.layoutAt(1280, 800)

        // Width: 80% of 1280 capped at 640. Height: 80% of 800.
        binding.messageSize shouldBeEqualTo (640 to 640)
    }
}
