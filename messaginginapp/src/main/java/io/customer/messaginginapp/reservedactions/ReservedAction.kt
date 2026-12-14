package io.customer.messaginginapp.reservedactions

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

    /** `customerio://track-event?name=<event>&properties=<url-encoded JSON object, optional>` */
    const val TRACK_EVENT = "customerio://track-event"

    /** `customerio://set-profile-attribute?name=<attr>&value=<url-encoded JSON literal>` */
    const val SET_PROFILE_ATTRIBUTE = "customerio://set-profile-attribute"

    /** Query keys of the reserved URLs that take parameters. The parser also uses them to split a wrapped query. */
    const val PARAM_NAME = "name"
    const val PARAM_PROPERTIES = "properties"
    const val PARAM_VALUE = "value"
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

    /**
     * Track an event for the current profile. Values are as decoded from the URL; [ReservedActionRouter]
     * validates them.
     *
     * @param propertiesJson the `properties` parameter, a JSON object; null when absent
     */
    data class TrackEvent(val name: String, val propertiesJson: String?) : ReservedAction() {
        // Properties can hold personal data, so logs show the event name only
        override fun toString(): String = "TrackEvent(name=$name)"
    }

    /**
     * Set one attribute on the current profile.
     *
     * @param rawValue the `value` parameter, parsed as a JSON literal; null when absent
     */
    data class SetProfileAttribute(val name: String, val rawValue: String?) : ReservedAction() {
        // The value can be personal data, so logs show the attribute name only
        override fun toString(): String = "SetProfileAttribute(name=$name)"
    }
}

/**
 * Recognizes a reserved action in a tapped action string. The renderer sends a link either as the raw
 * URL (deep link or custom action) or wrapped as `gist://loadPage?url=<url>` (open URL), so both are
 * recognized. Anything else, including a `customerio://` URL this SDK does not know, returns null and
 * keeps today's tap behavior.
 *
 * The URL is split by hand: java.net.URI rejects values it would have to keep, such as JSON that arrives
 * already decoded, and a rejected URL would lose the action.
 */
internal object ReservedActionParser {
    private const val LOAD_PAGE_PREFIX = "gist://loadPage"
    private const val ENCODED_SCHEME_PREFIX = "${ReservedActionUrls.SCHEME}%3A"
    private const val ENCODED_AMPERSAND = "%26"
    private val queryKeys = listOf(ReservedActionUrls.PARAM_NAME, ReservedActionUrls.PARAM_PROPERTIES, ReservedActionUrls.PARAM_VALUE)

    private val actionsByHost: Map<String, ReservedAction> = mapOf(
        hostOf(ReservedActionUrls.REQUEST_PUSH_PERMISSION) to ReservedAction.RequestPushPermission,
        hostOf(ReservedActionUrls.OPEN_NOTIFICATION_SETTINGS) to ReservedAction.OpenNotificationSettings
    )

    private val trackEventHost = hostOf(ReservedActionUrls.TRACK_EVENT)
    private val setProfileAttributeHost = hostOf(ReservedActionUrls.SET_PROFILE_ATTRIBUTE)

    fun parse(action: String): ReservedAction? {
        val url = reservedUrl(action) ?: return null
        return when (url.host) {
            trackEventHost -> ReservedAction.TrackEvent(
                name = url.query[ReservedActionUrls.PARAM_NAME].orEmpty(),
                propertiesJson = url.query[ReservedActionUrls.PARAM_PROPERTIES]
            )

            setProfileAttributeHost -> ReservedAction.SetProfileAttribute(
                name = url.query[ReservedActionUrls.PARAM_NAME].orEmpty(),
                rawValue = url.query[ReservedActionUrls.PARAM_VALUE]
            )

            else -> actionsByHost[url.host]
        }
    }

    /** The parts of a `customerio://` URL the parser reads: [host] in lowercase, [query] values decoded once. */
    internal class ReservedUrl(val host: String, val query: Map<String, String>)

    /** The `customerio://` URL in [action], raw or wrapped in `gist://loadPage?url=...`; null when there is none. */
    internal fun reservedUrl(action: String): ReservedUrl? {
        val trimmed = action.trim()
        if (!trimmed.startsWith(LOAD_PAGE_PREFIX)) return split(trimmed, wrapped = false)
        val inner = trimmed.substringAfter("url=", missingDelimiterValue = "").trim()
        if (inner.isEmpty()) return null
        // Fully encoded once: one decode gives the raw URL, whose values are still encoded once.
        if (inner.startsWith(ENCODED_SCHEME_PREFIX, ignoreCase = true)) return split(decode(inner).trim(), wrapped = false)
        return split(inner, wrapped = true)
    }

    /**
     * Splits [target] into host and query before anything is decoded, so an encoded `&`, `#`, `%` or `=`
     * inside a value stays part of that value. A raw `#` starts the fragment and is dropped; an encoded
     * `%23` is never treated as one.
     */
    private fun split(target: String, wrapped: Boolean): ReservedUrl? {
        val separator = target.indexOf("://")
        if (separator <= 0 || !target.substring(0, separator).equals(ReservedActionUrls.SCHEME, ignoreCase = true)) return null
        val rest = target.substring(separator + 3).substringBefore('#')
        val host = rest.takeWhile { it != '/' && it != '?' }.lowercase()
        if (host.isEmpty()) return null
        val rawQuery = if (rest.contains('?')) rest.substringAfter('?') else ""
        return ReservedUrl(host = host, query = queryOf(rawQuery, wrapped))
    }

    /** The query's values, each decoded exactly once; the first value wins for a repeated key. */
    private fun queryOf(rawQuery: String, wrapped: Boolean): Map<String, String> {
        val query = linkedMapOf<String, String>()
        pairsOf(rawQuery, wrapped).forEach { pair ->
            if (pair.isEmpty()) return@forEach
            val key = decode(pair.substringBefore('='))
            val value = decode(pair.substringAfter('=', missingDelimiterValue = ""))
            query.putIfAbsent(key, value)
        }
        return query
    }

    /**
     * A raw `&` always separates two parameters. In the wrapped form the renderer escapes the inner
     * URL's `&` as `%26`, so a `%26` followed by a known key (`name=`, `properties=`, `value=`) separates
     * too. Any other `%26` is an `&` inside a value. iOS splits the same way.
     */
    private fun pairsOf(rawQuery: String, wrapped: Boolean): List<String> {
        if (!wrapped) return rawQuery.split('&')
        val pairs = mutableListOf<String>()
        var start = 0
        var index = 0
        while (index < rawQuery.length) {
            when {
                rawQuery[index] == '&' -> {
                    pairs += rawQuery.substring(start, index)
                    index += 1
                    start = index
                }

                isEscapedSeparator(rawQuery, index) -> {
                    pairs += rawQuery.substring(start, index)
                    index += ENCODED_AMPERSAND.length
                    start = index
                }

                else -> index += 1
            }
        }
        pairs += rawQuery.substring(start)
        return pairs
    }

    private fun isEscapedSeparator(rawQuery: String, index: Int): Boolean {
        if (!rawQuery.startsWith(ENCODED_AMPERSAND, index, ignoreCase = true)) return false
        val next = index + ENCODED_AMPERSAND.length
        return queryKeys.any { rawQuery.startsWith("$it=", next, ignoreCase = true) }
    }

    /** Percent-decodes [value] once, keeping `+` as a plus sign: the editor percent-encodes spaces. */
    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    private fun hostOf(url: String): String = url.substringAfter("://").lowercase()
}
