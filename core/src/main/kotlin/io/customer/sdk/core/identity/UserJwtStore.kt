package io.customer.sdk.core.identity

import io.customer.base.internal.InternalCustomerIOApi
import io.customer.sdk.core.di.SDKComponent
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The signed user JWT the app handed over, and the user it was signed for. In-app sends it with
 * each Gist call, and Data Pipelines sends each upload with the token of the user it holds.
 * Listeners are called on the caller's thread, so a module sees the change before `setUserJwt`
 * returns.
 */
@InternalCustomerIOApi
class UserJwtStore {
    /** A JWT and its user. [toString] never prints the token. */
    data class Entry(val userId: String, val token: String) {
        override fun toString(): String = "Entry(userId=$userId)"
    }

    @Volatile
    var current: Entry? = null
        private set

    private val listeners = CopyOnWriteArrayList<(Entry?) -> Unit>()
    private val notifyLock = Any()

    // Events queued before a switch to another user still upload as their own user, so each
    // recent user's latest token is kept until the app stops sending one.
    private val tokensByUser = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_RECENT_USERS
    }

    fun set(entry: Entry?) {
        synchronized(tokensByUser) {
            if (entry == null) {
                tokensByUser.clear()
            } else {
                tokensByUser.remove(entry.userId)
                tokensByUser[entry.userId] = entry.token
            }
        }
        current = entry
        // Listeners get the value at call time, not [entry], one notification at a time: two close
        // calls could otherwise reach a listener in the wrong order and leave it on the older token.
        synchronized(notifyLock) {
            listeners.forEach { it(current) }
        }
    }

    /** Calls [listener] on every change after this call; [replayCurrent] hands it the value now. */
    fun addListener(listener: (Entry?) -> Unit) {
        listeners += listener
    }

    /** Calls [listener] with [current], in order with the notifications from [set]. */
    fun replayCurrent(listener: (Entry?) -> Unit) {
        synchronized(notifyLock) { listener(current) }
    }

    /** The latest token set for [userId], while it is one of the recent users. */
    fun tokenFor(userId: String): String? = synchronized(tokensByUser) { tokensByUser[userId] }

    /** True once a token has been set and not cleared since. */
    val hasTokens: Boolean
        get() = synchronized(tokensByUser) { tokensByUser.isNotEmpty() }

    private companion object {
        const val MAX_RECENT_USERS = 4
    }
}

@InternalCustomerIOApi
val SDKComponent.userJwtStore: UserJwtStore
    get() = singleton<UserJwtStore> { UserJwtStore() }
