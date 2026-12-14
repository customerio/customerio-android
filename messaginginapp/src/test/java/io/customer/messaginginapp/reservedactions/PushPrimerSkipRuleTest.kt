package io.customer.messaginginapp.reservedactions

import io.customer.messaginginapp.gist.data.model.Message
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.jupiter.api.Test

/** Primer detection from the queued HTML and the skip rule per permission status. */
class PushPrimerSkipRuleTest {
    private val jvmBase64: (String) -> ByteArray = { Base64.getDecoder().decode(it) }

    private val primerHtml = """<a href="customerio://request-push-permission">Allow notifications</a>"""
    private val winBackHtml = """<a href="customerio://open-notification-settings">Open settings</a>"""
    private val plainHtml = """<a href="gist://close">Got it</a>"""

    private fun zlibBase64(html: String): String {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(html.toByteArray()) }
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    private fun gzipBase64(html: String): String {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(html.toByteArray()) }
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    private fun message(encodedHtml: String?) = Message(
        queueId = "queue-id",
        properties = mapOf("gist" to mapOf("position" to "center", "encodedMessageHtml" to encodedHtml))
    )

    private fun isPrimer(html: String) = PushPrimerDetector.isPrimer(message(zlibBase64(html)), jvmBase64)

    @Test
    fun isPrimer_givenRequestPermissionLink_expectPrimer() {
        isPrimer(primerHtml) shouldBeEqualTo PushPrimerKind.PRIMER
        PushPrimerDetector.isPrimer(message(gzipBase64(primerHtml)), jvmBase64) shouldBeEqualTo PushPrimerKind.PRIMER
    }

    @Test
    fun isPrimer_givenPercentEncodedLoadPageLink_expectDetected() {
        isPrimer("""<a href="gist://loadPage?url=customerio%3A%2F%2Frequest-push-permission">Allow</a>""") shouldBeEqualTo PushPrimerKind.PRIMER
        isPrimer("""<a href="gist://loadPage?url=customerio%3A%2F%2Fopen-notification-settings">Settings</a>""") shouldBeEqualTo PushPrimerKind.WIN_BACK
    }

    @Test
    fun isPrimer_givenSettingsLinkOnly_expectWinBack() {
        isPrimer(winBackHtml) shouldBeEqualTo PushPrimerKind.WIN_BACK
    }

    @Test
    fun isPrimer_givenBothLinks_expectPrimer() {
        isPrimer(primerHtml + winBackHtml) shouldBeEqualTo PushPrimerKind.PRIMER
    }

    @Test
    fun isPrimer_givenOrdinaryMessageGarbageOrNoHtml_expectNull() {
        isPrimer(plainHtml).shouldBeNull()
        PushPrimerDetector.isPrimer(message("not-base64-%%%"), jvmBase64).shouldBeNull()
        PushPrimerDetector.isPrimer(message(Base64.getEncoder().encodeToString("plain".toByteArray())), jvmBase64).shouldBeNull()
        PushPrimerDetector.isPrimer(message(null), jvmBase64).shouldBeNull()
        PushPrimerDetector.isPrimer(Message(queueId = "q"), jvmBase64).shouldBeNull()
    }

    private fun skips(state: PushPromptState) =
        shouldSkipPushPrimer(PushPrimerKind.PRIMER) { state } to shouldSkipPushPrimer(PushPrimerKind.WIN_BACK) { state }

    @Test
    fun shouldSkipPushPrimer_givenGranted_expectBothSkipped() {
        skips(PushPromptState.GRANTED) shouldBeEqualTo (true to true)
    }

    @Test
    fun shouldSkipPushPrimer_givenSystemCanStillPrompt_expectOnlyPrimerShown() {
        skips(PushPromptState.CAN_PROMPT) shouldBeEqualTo (false to true)
    }

    @Test
    fun shouldSkipPushPrimer_givenSystemWontPrompt_expectOnlyWinBackShown() {
        skips(PushPromptState.WONT_PROMPT) shouldBeEqualTo (true to false)
    }

    @Test
    fun shouldSkipPushPrimer_givenUnknownState_expectNothingSkipped() {
        skips(PushPromptState.UNKNOWN) shouldBeEqualTo (false to false)
    }

    private fun snapshot(
        sdkInt: Int = 34,
        notificationsEnabled: Boolean = false,
        permissionGranted: Boolean = false,
        permissionDeclared: Boolean = true,
        sdkHasAsked: Boolean = false,
        shouldShowRationale: Boolean? = false
    ) = PushPermissionSnapshot(sdkInt, notificationsEnabled, permissionGranted, permissionDeclared, sdkHasAsked, shouldShowRationale)

    @Test
    fun promptState_givenEachPermissionState_expectMatchingRow() {
        // Granted
        snapshot(notificationsEnabled = true, permissionGranted = true).promptState() shouldBeEqualTo PushPromptState.GRANTED
        snapshot(sdkInt = 28, notificationsEnabled = true).promptState() shouldBeEqualTo PushPromptState.GRANTED
        // Not asked
        snapshot().promptState() shouldBeEqualTo PushPromptState.CAN_PROMPT
        // Denied once: the system shows the prompt one more time
        snapshot(sdkHasAsked = true, shouldShowRationale = true).promptState() shouldBeEqualTo PushPromptState.CAN_PROMPT
        // Denied for good
        snapshot(sdkHasAsked = true, shouldShowRationale = false).promptState() shouldBeEqualTo PushPromptState.WONT_PROMPT
        // Switched off in Settings, before Android 13 or after a grant; or the manifest lacks the permission
        snapshot(sdkInt = 28).promptState() shouldBeEqualTo PushPromptState.WONT_PROMPT
        snapshot(permissionGranted = true).promptState() shouldBeEqualTo PushPromptState.WONT_PROMPT
        snapshot(permissionDeclared = false).promptState() shouldBeEqualTo PushPromptState.WONT_PROMPT
        // Never asked, with no activity to read the rationale flag from: the prompt still shows
        snapshot(shouldShowRationale = null).promptState() shouldBeEqualTo PushPromptState.CAN_PROMPT
        // Asked before, with no activity to read the rationale flag from
        snapshot(sdkHasAsked = true, shouldShowRationale = null).promptState() shouldBeEqualTo PushPromptState.UNKNOWN
    }

    @Test
    fun shouldSkipPushPrimer_givenOrdinaryMessage_expectShownWithoutReadingPermission() {
        shouldSkipPushPrimer(null) { error("the permission must not be read for an ordinary message") } shouldBe false
    }
}
