package io.customer.messaginginapp.reservedactions

import java.net.URI
import java.net.URLDecoder

/** The one logcat tag every reserved action decision is logged with. */
internal const val RESERVED_ACTION_LOG_TAG = "InAppReservedAction"

/**
 * The reserved action URLs a message's button can use. The SDK handles them itself, with no host-app
 * code. Each wire string lives here only.
 */
internal object ReservedActionUrls {
    const val SCHEME = "customerio"
    const val REQUEST_PUSH_PERMISSION = "customerio://request-push-permission"
    const val OPEN_NOTIFICATION_SETTINGS = "customerio://open-notification-settings"
}

/** An action the SDK runs itself when a message's button links to one of [ReservedActionUrls]. */
internal sealed class ReservedAction {
    /** Ask for the notification permission, or open the notification settings when the system will no longer ask. */
    object RequestPushPermission : ReservedAction() {
        override fun toString(): String = "RequestPushPermission"
    }

    /** Open the app's notification settings. */
    object OpenNotificationSettings : ReservedAction() {
        override fun toString(): String = "OpenNotificationSettings"
    }
}

/**
 * Recognizes a reserved action in a tapped action string. The renderer sends a link either as the raw
 * URL (deep link or custom action) or wrapped as `gist://loadPage?url=<url>` (open URL), so both are
 * recognized. Anything else, including a `customerio://` URL this SDK does not know, returns null and
 * keeps today's tap behavior.
 */
internal object ReservedActionParser {
    private const val LOAD_PAGE_PREFIX = "gist://loadPage"
    private const val ENCODED_SCHEME_PREFIX = "${ReservedActionUrls.SCHEME}%3A"
    private const val ENCODED_AMPERSAND = "%26"

    private val actionsByHost: Map<String, ReservedAction> = mapOf(
        hostOf(ReservedActionUrls.REQUEST_PUSH_PERMISSION) to ReservedAction.RequestPushPermission,
        hostOf(ReservedActionUrls.OPEN_NOTIFICATION_SETTINGS) to ReservedAction.OpenNotificationSettings
    )

    fun parse(action: String): ReservedAction? {
        val uri = reservedUri(action) ?: return null
        val host = (uri.host ?: uri.authority)?.lowercase() ?: return null
        return actionsByHost[host]
    }

    /** The `customerio://` URI inside [action], or null when [action] is not one. */
    private fun reservedUri(action: String): URI? {
        val target = unwrapLoadPage(action.trim()) ?: return null
        val uri = runCatching { URI(target) }.getOrNull() ?: return null
        return uri.takeIf { ReservedActionUrls.SCHEME.equals(it.scheme, ignoreCase = true) }
    }

    /**
     * The URL inside `gist://loadPage?url=...`, or [action] itself when it is not a loadPage action.
     *
     * The `url=` value is decoded once only when it is plainly escaped: fully encoded (starts with
     * `customerio%3A`), or with the inner query's `&` escaped as `%26` and no raw `&` (the renderer's own
     * format). Any other value is kept as it is, so a literal `%xx` in a value is never decoded twice.
     * iOS applies the same rule.
     */
    internal fun unwrapLoadPage(action: String): String? {
        if (!action.startsWith(LOAD_PAGE_PREFIX)) return action
        val raw = action.substringAfter("url=", missingDelimiterValue = "").trim()
        if (raw.isEmpty()) return null
        val fullyEncoded = raw.startsWith(ENCODED_SCHEME_PREFIX, ignoreCase = true)
        val onlyAmpersandEscaped = !raw.contains('&') && raw.contains(ENCODED_AMPERSAND, ignoreCase = true)
        return if (fullyEncoded || onlyAmpersandEscaped) decode(raw).trim() else raw
    }

    /** Percent-decodes [value] once, keeping `+` as a plus sign: the editor percent-encodes spaces. */
    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    private fun hostOf(url: String): String = url.substringAfter("://").lowercase()
}
