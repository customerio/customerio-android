package io.customer.datapipelines.network

import com.segment.analytics.kotlin.core.Storage
import io.customer.base.internal.InternalCustomerIOApi
import io.customer.sdk.core.identity.UserJwtStore
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Picks the user JWT for each event upload. The edge vouches only for events whose `userId` is the
 * token's user, so while the app sends a token, each upload file holds one user's events and goes
 * with that user's token, even when the app has switched to another user since they were queued.
 */
@OptIn(InternalCustomerIOApi::class)
internal class UserJwtUploads(private val store: UserJwtStore) {
    // Segment reads a file just before it builds the request that uploads it, on the same coroutine.
    @Volatile
    private var uploadingUser: String? = null

    /**
     * The token for the upload being built: its user's, or else the current one, replaced first if
     * it is about to expire.
     */
    fun token(): String? = (uploadingUser ?: store.current?.userId)?.let(store::freshTokenFor)

    /**
     * [storage], starting a new file when an event's user differs from the file's, and recording the
     * user of each file Segment reads to upload. Segment rolls files over when it uploads, which isn't
     * in step with the writes, so the split has to happen here.
     */
    fun wrap(storage: Storage): Storage = object : Storage by storage {
        // Only Segment's write loop calls write. Null until the first event this process writes, so
        // a file left by an earlier process is never extended with another user's events.
        private var writingUser: String? = null

        override suspend fun write(key: Storage.Constants, value: String) {
            if (key == Storage.Constants.Events && store.hasTokens) {
                val user = runCatching { userIdOf(Json.parseToJsonElement(value)) }.getOrNull().orEmpty()
                if (user != writingUser) {
                    storage.rollover()
                    writingUser = user
                }
            }
            storage.write(key, value)
        }

        override fun readAsStream(source: String): InputStream? {
            uploadingUser = null
            if (!store.hasTokens) return storage.readAsStream(source)
            val bytes = storage.readAsStream(source)?.use { it.readBytes() } ?: return null
            uploadingUser = runCatching {
                Json.parseToJsonElement(bytes.decodeToString()).jsonObject["batch"]?.jsonArray
                    ?.mapNotNull { userIdOf(it).takeIf { user -> user.isNotEmpty() } }
                    ?.distinct()
                    ?.singleOrNull()
            }.getOrNull()
            return ByteArrayInputStream(bytes)
        }
    }

    private fun userIdOf(event: JsonElement): String =
        (event as? JsonObject)?.get("userId")?.jsonPrimitive?.contentOrNull.orEmpty()
}
