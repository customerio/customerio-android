package io.customer.sdk.core.identity

import io.customer.base.internal.InternalCustomerIOApi
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/**
 * Reads the claims of a signed user JWT. It doesn't verify the token: the server does, and
 * accepts it only for events whose `userId` is the token's user.
 */
@InternalCustomerIOApi
object UserJwtClaims {
    private val cioSubject = Regex("^cio_[0-9a-f]+$")

    @OptIn(ExperimentalEncodingApi::class)
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    /**
     * The token's `uid`, or its `sub` when it has none. Null when [token] isn't a JWT whose `sub`
     * is `cio_<hex>`.
     */
    fun userOf(token: String): String? {
        val claims = claimsOf(token) ?: return null
        val sub = claims.string("sub")?.takeIf { cioSubject.matches(it) } ?: return null
        return claims.string("uid")?.takeIf { it.isNotEmpty() } ?: sub
    }

    /** When [token] expires, from its `exp`, in epoch milliseconds. Null when it has none. */
    fun expiresAtMillis(token: String): Long? =
        (claimsOf(token)?.get("exp") as? JsonPrimitive)?.longOrNull?.let { it * 1000 }

    @OptIn(ExperimentalEncodingApi::class)
    private fun claimsOf(token: String): JsonObject? {
        val payload = token.split('.').takeIf { it.size == 3 }?.get(1) ?: return null
        return runCatching {
            Json.parseToJsonElement(base64Url.decode(payload).decodeToString()).jsonObject
        }.getOrNull()
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
