package io.customer.messagingpush.livenotification.template

import org.json.JSONObject

/**
 * Returns the string value for [key], or null when the key is absent, holds an
 * explicit JSON null, or is empty.
 */
internal fun JSONObject.optStringNonEmpty(key: String): String? {
    if (isNull(key)) return null
    return optString(key).takeIf { it.isNotEmpty() }
}

/**
 * Reads [key] as an epoch-**seconds** value and returns it as epoch
 * **milliseconds**, or null when the key is absent or non-positive.
 */
internal fun JSONObject.optEpochSecondsAsMillis(key: String): Long? =
    optLong(key).takeIf { it > 0 }?.times(1000L)
