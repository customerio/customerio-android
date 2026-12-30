package io.customer.messaginginapp.reservedactions

import java.net.URLDecoder

/** The one logcat tag every reserved action decision is logged with. */
internal const val RESERVED_ACTION_LOG_TAG = "InAppReservedAction"

/**
 * A `customerio://` link tapped in an in-app message: an action the SDK runs itself, with no host-app code.
 * [ReservedActionRouter] decides which hosts it knows. A link with any other host keeps its normal handling.
 *
 * @param host which action it is, in lowercase, such as `track-event`
 * @param query the query values, each percent-decoded exactly once; a parameter with no `=` is left out
 */
internal data class ReservedAction(
    val host: String,
    val query: Map<String, String> = emptyMap()
) {
    /** The action and any event or attribute name. Never a value, which can be personal data. */
    override fun toString(): String = query[PARAM_NAME]?.let { "$host($it)" } ?: host

    companion object {
        /** The scheme every reserved action link uses. */
        const val SCHEME = "customerio"

        /** The query keys reserved actions read. The parser also uses them to split a wrapped query. */
        const val PARAM_NAME = "name"
        const val PARAM_PROPERTIES = "properties"
        const val PARAM_VALUE = "value"
    }
}

/**
 * Reads a `customerio://` link. The renderer sends it either as is (deep link or custom action) or wrapped
 * as `gist://loadPage?url=<url>` (open URL). Anything else returns null.
 *
 * The rules here are shared with the iOS SDK, which reads the same links: change both together.
 *
 * The URL is split by hand: java.net.URI rejects values it would have to keep, such as JSON that arrives
 * already decoded, and a rejected URL would lose the action.
 */
internal object ReservedActionParser {
    private const val LOAD_PAGE_PREFIX = "gist://loadPage?"
    private const val URL_PARAM = "url="
    private const val ENCODED_SCHEME_PREFIX = "${ReservedAction.SCHEME}%3A"
    private const val ENCODED_AMPERSAND = "%26"
    private val queryKeys = listOf(ReservedAction.PARAM_NAME, ReservedAction.PARAM_PROPERTIES, ReservedAction.PARAM_VALUE)

    fun parse(action: String): ReservedAction? {
        val trimmed = action.trim()
        if (!trimmed.startsWith(LOAD_PAGE_PREFIX, ignoreCase = true)) return split(trimmed, wrapped = false)
        val inner = wrappedUrl(trimmed.substring(LOAD_PAGE_PREFIX.length)) ?: return null
        // Fully encoded once: one decode gives the raw URL, whose values are still encoded once.
        if (inner.startsWith(ENCODED_SCHEME_PREFIX, ignoreCase = true)) return split(decode(inner), wrapped = false)
        return split(inner, wrapped = true)
    }

    /** Everything after `url=`: the renderer does not escape the inner URL's query as a whole, so it runs to the end. */
    private fun wrappedUrl(query: String): String? = when {
        query.startsWith(URL_PARAM) -> query.substring(URL_PARAM.length).trim()
        query.contains("&$URL_PARAM") -> query.substringAfter("&$URL_PARAM").trim()
        else -> null
    }

    /**
     * Splits [target] into host and query before anything is decoded, so an encoded `&`, `#`, `%` or `=`
     * inside a value stays part of that value. A raw `#` starts the fragment and is dropped; an encoded
     * `%23` is never treated as one.
     */
    private fun split(target: String, wrapped: Boolean): ReservedAction? {
        val separator = target.indexOf("://")
        if (separator <= 0 || !target.substring(0, separator).equals(ReservedAction.SCHEME, ignoreCase = true)) return null
        val rest = target.substring(separator + 3).substringBefore('#')
        val host = rest.takeWhile { it != '/' && it != '?' }.lowercase()
        if (host.isEmpty()) return null
        return ReservedAction(host = host, query = queryOf(rest.substringAfter('?', missingDelimiterValue = ""), wrapped))
    }

    /** The query's values, each decoded exactly once; the first value wins for a repeated key. */
    private fun queryOf(rawQuery: String, wrapped: Boolean): Map<String, String> {
        val query = linkedMapOf<String, String>()
        pairsOf(rawQuery, wrapped).filter { it.contains('=') }.forEach { pair ->
            val key = decode(pair.substringBefore('='))
            if (key !in query) query[key] = decode(pair.substringAfter('='))
        }
        return query
    }

    /**
     * A raw `&` always separates two parameters. In the wrapped form the renderer escapes the inner
     * URL's `&` as `%26`, so a `%26` followed by a known key (`name=`, `properties=`, `value=`) separates
     * too. Any other `%26` is an `&` inside a value.
     */
    private fun pairsOf(rawQuery: String, wrapped: Boolean): List<String> {
        if (!wrapped) return rawQuery.split('&')
        val pairs = mutableListOf<String>()
        var start = 0
        var index = 0
        while (index < rawQuery.length) {
            val separatorLength = when {
                rawQuery[index] == '&' -> 1
                isEscapedSeparator(rawQuery, index) -> ENCODED_AMPERSAND.length
                else -> 0
            }
            if (separatorLength == 0) {
                index += 1
            } else {
                pairs += rawQuery.substring(start, index)
                index += separatorLength
                start = index
            }
        }
        pairs += rawQuery.substring(start)
        return pairs
    }

    private fun isEscapedSeparator(rawQuery: String, index: Int): Boolean {
        if (!rawQuery.startsWith(ENCODED_AMPERSAND, index)) return false
        val next = index + ENCODED_AMPERSAND.length
        return queryKeys.any { rawQuery.startsWith("$it=", next) }
    }

    /** Percent-decodes [value] once, keeping `+` as a plus sign: a space is written as `%20`. */
    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)
}
