package io.customer.sdk.core.identity

import io.customer.base.internal.InternalCustomerIOApi
import io.customer.sdk.core.di.SDKComponent
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * The signed user JWT the app handed over, and the user it was signed for. In-app sends it with
 * each Gist call, and Data Pipelines sends each upload with the token of the user it holds.
 * Listeners are called on the caller's thread, so a module sees the change before `setUserJwt`
 * returns. With a [provider], a token about to expire is replaced before it is sent.
 */
@InternalCustomerIOApi
class UserJwtStore(
    private val now: () -> Long = System::currentTimeMillis,
    private val refresher: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "cio-user-jwt").apply { isDaemon = true } }
) {
    /** A JWT and its user. [toString] never prints the token. */
    data class Entry(val userId: String, val token: String) {
        override fun toString(): String = "Entry(userId=$userId)"
    }

    @Volatile
    var current: Entry? = null
        private set

    @Volatile
    var provider: UserJwtProvider? = null

    private val listeners = CopyOnWriteArrayList<(Entry?) -> Unit>()
    private val notifyLock = Any()

    // Events queued before a switch to another user still upload as their own user, so each
    // recent user's latest token is kept until the app stops sending one. Guards [current] too.
    private val tokensByUser = object : LinkedHashMap<String, String>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_RECENT_USERS
    }

    // Guarded by itself. A user's refresh in flight, and when the provider last failed them.
    private val refreshes = HashMap<String, Future<*>>()
    private val failedAt = HashMap<String, Long>()

    fun set(entry: Entry?) {
        synchronized(tokensByUser) {
            if (entry == null) {
                tokensByUser.clear()
            } else {
                tokensByUser.remove(entry.userId)
                tokensByUser[entry.userId] = entry.token
            }
            current = entry
        }
        notifyListeners()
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

    /**
     * The token to send for [userId], replaced through [provider] first when it expires within a
     * minute. Blocks while the provider runs, so call it off the main thread.
     */
    fun freshTokenFor(userId: String): String? {
        val token = tokenFor(userId) ?: return null
        val expiresAt = UserJwtClaims.expiresAtMillis(token) ?: return token
        if (expiresAt - now() > REFRESH_BEFORE_EXPIRY_MILLIS) return token
        startRefresh(userId, token)?.let { refresh ->
            runCatching { refresh.get(PROVIDER_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS) }
        }
        return tokenFor(userId)
    }

    /** Asks [provider] for a token to replace [rejected], the one Customer.io refused for [userId]. */
    fun refreshInBackground(userId: String, rejected: String) {
        startRefresh(userId, rejected)
    }

    private fun startRefresh(userId: String, stale: String): Future<*>? {
        val provider = provider ?: return null
        synchronized(refreshes) {
            refreshes[userId]?.takeUnless { it.isDone }?.let { return it }
            val failed = failedAt[userId]
            if (failed != null && now() - failed < RETRY_AFTER_FAILURE_MILLIS) return null
            return refresher.submit { refresh(provider, userId, stale) }.also { refreshes[userId] = it }
        }
    }

    private fun refresh(provider: UserJwtProvider, userId: String, stale: String) {
        // Another refresh, or the app, replaced it already.
        if (tokenFor(userId) != stale) return
        val token = runCatching { provider.fetchUserJwt(userId) }
            .onFailure { SDKComponent.logger.error("UserJwtProvider failed for $userId", throwable = it) }
            .getOrNull()?.trim()
        if (token.isNullOrEmpty() || UserJwtClaims.userOf(token) != userId) {
            if (!token.isNullOrEmpty()) SDKComponent.logger.error("UserJwtProvider returned a token for another user than $userId; ignored.")
            synchronized(refreshes) { failedAt[userId] = now() }
            return
        }
        synchronized(refreshes) { failedAt.remove(userId) }
        replace(userId, stale, token)
    }

    // Swaps a user's token without changing who the current user is.
    private fun replace(userId: String, stale: String, token: String) {
        synchronized(tokensByUser) {
            if (tokensByUser[userId] != stale) return
            tokensByUser[userId] = token
            if (current?.userId != userId) return
            current = Entry(userId, token)
        }
        notifyListeners()
    }

    // Listeners get the value at call time, one notification at a time: two close changes could
    // otherwise reach a listener in the wrong order and leave it on the older token.
    private fun notifyListeners() {
        synchronized(notifyLock) {
            listeners.forEach { it(current) }
        }
    }

    private companion object {
        const val MAX_RECENT_USERS = 4
        const val REFRESH_BEFORE_EXPIRY_MILLIS = 60_000L
        const val PROVIDER_TIMEOUT_MILLIS = 10_000L
        const val RETRY_AFTER_FAILURE_MILLIS = 30_000L
    }
}

@InternalCustomerIOApi
val SDKComponent.userJwtStore: UserJwtStore
    get() = singleton<UserJwtStore> { UserJwtStore() }
