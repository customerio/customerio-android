package io.customer.messaginginapp.reservedactions

import io.customer.messaginginapp.gist.data.model.Message
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/** The two kinds of push permission message the skip rule knows. */
internal enum class PushPrimerKind {
    /** Asks for the permission: a button links to `customerio://request-push-permission`. */
    PRIMER,

    /** Wins back a denied permission: a button links to `customerio://open-notification-settings`, none asks. */
    WIN_BACK
}

/**
 * Tells whether a queued message is a push permission message, before it is displayed.
 *
 * Today this scans the message HTML the queue already carries in `properties.gist.encodedMessageHtml`
 * (base64 of zlib or gzip compressed HTML, which the renderer inflates) for the reserved URLs. It is
 * isolated here so a backend flag can replace it: only [isPrimer] changes. Messages without that field
 * (older drag-and-drop messages) cannot be classified and are treated as ordinary messages.
 */
internal object PushPrimerDetector {
    private const val ENCODED_HTML_KEY = "encodedMessageHtml"

    private val requestPermissionMarkers = markersFor(ReservedActionRouter.REQUEST_PUSH_PERMISSION_HOST)
    private val openSettingsMarkers = markersFor(ReservedActionRouter.OPEN_NOTIFICATION_SETTINGS_HOST)

    /** The URL as written, and percent-encoded as it appears inside a loadPage link. */
    private fun markersFor(host: String): List<String> =
        listOf("${ReservedAction.SCHEME}://$host", "${ReservedAction.SCHEME}%3A%2F%2F$host")

    /**
     * The kind of push permission message [message] is, or null when it is none or cannot be told.
     * [base64Decoder] is injected because android.util.Base64 is unavailable on the JVM and
     * java.util.Base64 needs API 26.
     */
    fun isPrimer(message: Message, base64Decoder: (String) -> ByteArray): PushPrimerKind? {
        val encodedHtml = encodedHtml(message) ?: return null
        val html = decodeHtml(encodedHtml, base64Decoder) ?: return null
        return when {
            requestPermissionMarkers.any { html.contains(it, ignoreCase = true) } -> PushPrimerKind.PRIMER
            openSettingsMarkers.any { html.contains(it, ignoreCase = true) } -> PushPrimerKind.WIN_BACK
            else -> null
        }
    }

    fun encodedHtml(message: Message): String? {
        val gist = message.properties?.get("gist") as? Map<*, *> ?: return null
        return (gist[ENCODED_HTML_KEY] as? String)?.takeIf { it.isNotBlank() }
    }

    private fun decodeHtml(encodedHtml: String, base64Decoder: (String) -> ByteArray): String? = runCatching {
        inflate(base64Decoder(encodedHtml.trim())).toString(Charsets.UTF_8)
    }.getOrNull()

    private fun inflate(bytes: ByteArray): ByteArray {
        val isGzip = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        if (isGzip) return GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
        return runCatching {
            InflaterInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }
        }.getOrElse {
            // Raw deflate without the zlib header
            InflaterInputStream(ByteArrayInputStream(bytes), Inflater(true)).use { it.readBytes() }
        }
    }
}

/** What asking for the permission would do now, as far as the skip rule cares. */
internal enum class PushPromptState {
    /** Notifications are on. */
    GRANTED,

    /** Never asked, or denied once: the system still shows its prompt. */
    CAN_PROMPT,

    /** Denied for good, switched off in Settings, or not declared: only Settings can turn it on. */
    WONT_PROMPT,

    /** Asked before, on Android 13+, with no activity to read the rationale flag from: "denied once" and "denied for good" look alike. */
    UNKNOWN
}

/**
 * Maps a permission snapshot to the skip rule's states. Android cannot tell "never asked" from "denied
 * for good by the host app's own prompt" (both have no rationale): when the SDK has not asked, it counts
 * as [PushPromptState.CAN_PROMPT].
 */
internal fun PushPermissionSnapshot.promptState(): PushPromptState = when {
    notificationsEnabled -> PushPromptState.GRANTED
    // Off below Android 13 means switched off in Settings: there is no prompt
    sdkInt < ANDROID_13 -> PushPromptState.WONT_PROMPT
    // Requesting does nothing without the manifest entry; the error is logged on tap
    !permissionDeclared -> PushPromptState.WONT_PROMPT
    // Granted, but the app's notifications are switched off in Settings
    permissionGranted -> PushPromptState.WONT_PROMPT
    // Never asked by the SDK: the prompt shows, whatever the rationale flag would say
    !sdkHasAsked -> PushPromptState.CAN_PROMPT
    shouldShowRationale == null -> PushPromptState.UNKNOWN
    shouldShowRationale -> PushPromptState.CAN_PROMPT
    else -> PushPromptState.WONT_PROMPT
}

/**
 * The skip rule: exactly one push permission message shows for each state.
 *
 * | state       | primer | win-back |
 * |-------------|--------|----------|
 * | GRANTED     | skip   | skip     |
 * | CAN_PROMPT  | show   | skip     |
 * | WONT_PROMPT | skip   | show     |
 * | UNKNOWN     | skip   | skip     |
 *
 * UNKNOWN holds both until the state can be read: the queue is passed again on the next activity resume
 * (see [PushPermissionController.shouldSkip]). A skipped message stays queued and is decided again on the
 * next queue pass, for example after the user changes Settings. iOS applies the same table.
 */
internal fun shouldSkipPushPrimer(kind: PushPrimerKind?, state: () -> PushPromptState): Boolean = when (kind) {
    null -> false
    PushPrimerKind.PRIMER -> when (state()) {
        PushPromptState.GRANTED, PushPromptState.WONT_PROMPT, PushPromptState.UNKNOWN -> true
        PushPromptState.CAN_PROMPT -> false
    }
    PushPrimerKind.WIN_BACK -> when (state()) {
        PushPromptState.GRANTED, PushPromptState.CAN_PROMPT, PushPromptState.UNKNOWN -> true
        PushPromptState.WONT_PROMPT -> false
    }
}
