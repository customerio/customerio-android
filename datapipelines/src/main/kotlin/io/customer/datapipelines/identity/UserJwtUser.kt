package io.customer.datapipelines.identity

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Reads which user a signed user JWT is for. It doesn't verify the token: the server does, and
 * accepts it only for events whose `userId` is this user.
 */
internal object UserJwtUser {
    private val cioSubject = Regex("^cio_[0-9a-f]+$")

    @OptIn(ExperimentalEncodingApi::class)
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    /**
     * The token's `uid`, or its `sub` when it has none. Null when [token] isn't a JWT whose `sub`
     * is `cio_<hex>`.
     */
    @OptIn(ExperimentalEncodingApi::class)
    fun of(token: String): String? {
        val payload = token.split('.').takeIf { it.size == 3 }?.get(1) ?: return null
        val claims = runCatching {
            Json.parseToJsonElement(base64Url.decode(payload).decodeToString()).jsonObject
        }.getOrNull() ?: return null
        val sub = claims.string("sub")?.takeIf { cioSubject.matches(it) } ?: return null
        return claims.string("uid")?.takeIf { it.isNotEmpty() } ?: sub
    }

    private fun Map<String, Any?>.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
