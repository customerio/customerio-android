package io.customer.messaginginapp.gist.data.listeners

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import io.customer.base.internal.InternalCustomerIOApi
import io.customer.messaginginapp.ModuleMessagingInApp
import io.customer.messaginginapp.di.anonymousMessageManager
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.di.inAppPreferenceStore
import io.customer.messaginginapp.di.inAppSseLogger
import io.customer.messaginginapp.di.inboxRepository
import io.customer.messaginginapp.gist.data.AnonymousMessageManager
import io.customer.messaginginapp.gist.data.NetworkUtilities
import io.customer.messaginginapp.gist.data.model.InboxMessage
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.isMessageAnonymous
import io.customer.messaginginapp.gist.data.model.response.InboxMessageFactory
import io.customer.messaginginapp.gist.data.model.response.QueueMessagesResponse
import io.customer.messaginginapp.gist.data.model.response.toLogString
import io.customer.messaginginapp.state.FailedInboxDelete
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingState
import io.customer.messaginginapp.state.UserJwtRejection
import io.customer.messaginginapp.store.InAppPreferenceStore
import io.customer.messaginginapp.type.UserJwtRejectionReason
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.identity.userJwtStore
import io.customer.sdk.core.util.Logger
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.Body
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Tag

internal interface GistQueueService {
    @POST("/api/v4/users")
    suspend fun fetchMessagesForUser(@Body body: Any = Object(), @Query("sessionId") sessionId: String): Response<QueueMessagesResponse>

    @POST("/api/v1/logs/message/{messageId}")
    suspend fun logMessageView(@Path("messageId") messageId: String, @Query("sessionId") sessionId: String)

    @POST("/api/v1/logs/queue/{queueId}")
    suspend fun logUserMessageView(@Path("queueId") queueId: String, @Query("sessionId") sessionId: String)

    /** [requestState] is the state the message was marked in; the request is sent as that user. */
    @PATCH("/api/v1/messages/{queueId}")
    suspend fun logInboxMessageOpened(
        @Path("queueId") queueId: String,
        @Query("sessionId") sessionId: String,
        @Body body: Map<String, Boolean>,
        @Tag requestState: InAppMessagingState
    )
}

internal interface GistQueue {
    /**
     * @param mustBeFresh set by callers that need data from after they fired. When a request for the
     * same identity is already in flight, they get one follow-up fetch after it completes; every
     * other caller simply shares the in-flight request (see [QueueFetchCoordinator]).
     */
    fun fetchUserMessages(mustBeFresh: Boolean = false)

    fun logView(message: Message)
    fun logOpenedStatus(message: InboxMessage, opened: Boolean)
    fun logDeleted(message: InboxMessage)
    fun retryDelete(failedDelete: FailedInboxDelete)

    /** Replaces [list] in [streamKey]'s cached queue body with an SSE snapshot, keeping cached broadcasts. */
    fun cacheSseMessages(list: QueueMessageList, messagesJson: String, streamKey: QueueFetchKey)

    /**
     * The shared gist OkHttp client (HTTP cache + 304/network-response interceptor +
     * common auth headers). The visual-inbox templates/branding GETs reuse this so
     * they get the same workspace-scoped, URL-keyed HTTP caching as the queue poll.
     */
    val httpClient: OkHttpClient

    /** Base URL for the gist queue API (workspace/environment scoped). */
    val baseUrl: String
}

internal class Queue(
    private val queueServiceOverride: GistQueueService? = null
) : GistQueue {

    private val inAppMessagingManager = SDKComponent.inAppMessagingManager
    private val state: InAppMessagingState
        get() = inAppMessagingManager.getCurrentState()
    private val logger: Logger = SDKComponent.logger
    private val scope: CoroutineScope = SDKComponent.scopeProvider.inAppLifecycleScope
    private val application: Context
        get() = SDKComponent.android().applicationContext
    private val inAppPreferenceStore: InAppPreferenceStore
        get() = SDKComponent.inAppPreferenceStore
    private val anonymousMessageManager: AnonymousMessageManager
        get() = SDKComponent.anonymousMessageManager
    private val queueFetches = QueueFetchCoordinator()
    private val gson = Gson()

    // The cached queue body and its owner are read and written as a pair, so two overlapping responses
    // can't leave one response's body stored under the other's owner.
    private val queueCacheLock = Any()

    // In-flight opened-status requests per message.
    private class OpenedStatusRequests(var confirmed: Boolean?) {
        var confirmedGeneration = 0
        var latestGeneration = 0
        var latestOpened: Boolean? = null
        var pending = 0
    }
    private val openedStatusRequests = mutableMapOf<String, OpenedStatusRequests>()

    // Bumped by each SSE write to a list, so a 200 requested before it keeps that list.
    private val sseListRevisions = LongArray(QueueMessageList.values().size)

    // The state's sseInboxRevision when SSE last wrote the cached inbox. Guarded by queueCacheLock.
    private var cachedSseInboxRevision = 0L

    // Inbox deletes the server accepted; cached snapshots leave out only these. Guarded by queueCacheLock.
    private val confirmedInboxDeletes = mutableSetOf<String>()

    // Visual-inbox data layer: templates/branding fetch orchestration.
    private val inboxRepository
        get() = SDKComponent.inboxRepository

    private val cacheSize = 10 * 1024 * 1024 // 10 MB
    private val cacheDirectory by lazy { File(application.cacheDir, "http_cache") }
    private val cache by lazy { Cache(cacheDirectory, cacheSize.toLong()) }

    // Shared gist client: HTTP cache + 304/network-response interceptor + auth headers.
    // The visual-inbox templates/branding GETs reuse this (see [GistQueue.httpClient]).
    override val httpClient: OkHttpClient by lazy { createHttpClient() }

    override val baseUrl: String
        get() = state.environment.getGistQueueApiUrl()

    private val gistQueueService by lazy {
        queueServiceOverride ?: createGistQueueService()
    }

    private fun createHttpClient(): OkHttpClient {
        return OkHttpClient.Builder()
            .cache(cache)
            .addInterceptor { chain ->
                val originalRequest = chain.request()
                // One state read, so the user token sent and the cache owner recorded always agree.
                // A request made for an earlier state (tagged with it) is sent as that state's user,
                // so a profile change before it goes out can't send it as the new user.
                val requestState = originalRequest.tag(InAppMessagingState::class.java) ?: state
                val sseRevisions = synchronized(queueCacheLock) { sseListRevisions.copyOf() }
                val networkRequest = originalRequest.newBuilder()
                NetworkUtilities.addCommonHeaders(networkRequest, requestState)
                networkRequest.header("Cache-Control", "no-cache")
                val finalRequest = networkRequest.build()

                interceptResponse(chain.proceed(finalRequest), originalRequest, requestState, sseRevisions)
            }
            .build()
    }

    private fun createGistQueueService(): GistQueueService {
        return Retrofit.Builder()
            .baseUrl(baseUrl)
            .addConverterFactory(GsonConverterFactory.create())
            .client(httpClient)
            .build()
            .create(GistQueueService::class.java)
    }

    private fun interceptResponse(
        response: okhttp3.Response,
        originalRequest: okhttp3.Request,
        requestState: InAppMessagingState,
        sseRevisions: LongArray
    ): okhttp3.Response {
        val intercepted = when (response.code) {
            200 -> interceptSuccessfulResponse(response, originalRequest, requestState, sseRevisions, requirePreferenceStore(response))
            304 -> interceptNotModifiedResponse(response, originalRequest, requestState, sseRevisions, requirePreferenceStore(response))
            else -> response
        }
        if (!isQueueRequest(originalRequest) || intercepted.header(HEADER_INBOX_REVISION) != null) return intercepted
        return intercepted.newBuilder().header(HEADER_INBOX_REVISION, requestState.sseInboxRevision.toString()).build()
    }

    // The DI getter recreates its store through SDKComponent.android(), which throws after teardown.
    // Only dependency resolution is translated; response processing and storage writes stay outside.
    private fun requirePreferenceStore(response: okhttp3.Response): InAppPreferenceStore = try {
        inAppPreferenceStore
    } catch (error: IllegalStateException) {
        response.close()
        throw IOException(NetworkUtilities.SDK_NOT_INITIALIZED_MESSAGE, error)
    }

    private fun interceptSuccessfulResponse(
        response: okhttp3.Response,
        originalRequest: okhttp3.Request,
        requestState: InAppMessagingState,
        sseRevisions: LongArray,
        preferenceStore: InAppPreferenceStore
    ): okhttp3.Response {
        response.body?.let { responseBody ->
            val responseBodyString = responseBody.string()
            val url = originalRequest.url.toString()
            if (!isQueueRequest(originalRequest)) {
                preferenceStore.saveNetworkResponse(url, responseBodyString)
            } else {
                val requestKey = QueueFetchKey.from(requestState)
                // A response for an identity that is no longer current is discarded by fetchUserMessages,
                // so it must not become the body the current identity's 304s replay either.
                if (requestKey == QueueFetchKey.from(state)) {
                    val owner = requestKey?.cacheOwner.orEmpty()
                    val cacheUrl = queueCacheUrl()
                    synchronized(queueCacheLock) {
                        val removed = QueueMessageList.values().associateWith(::removedIds)
                        val newerLists = QueueMessageList.values().filter { sseListRevisions[it.ordinal] != sseRevisions[it.ordinal] }
                        val body = withoutRemoved(keepCachedLists(responseBodyString, newerLists, cachedBody(preferenceStore, cacheUrl, owner)), removed)
                        preferenceStore.saveNetworkResponse(cacheUrl, body)
                        preferenceStore.saveNetworkResponse(cacheOwnerKey(cacheUrl), owner)
                    }
                }
            }
            return response.newBuilder()
                .body(responseBodyString.toResponseBody(responseBody.contentType()))
                .build()
        }
        return response
    }

    // Populates 304 response body with cached data and converts to 200 for Retrofit compatibility.
    // Retrofit only populates body() for 2xx responses, so we must convert 304->200.
    // Adds custom header to track that this was originally a 304 response.
    private fun interceptNotModifiedResponse(
        response: okhttp3.Response,
        originalRequest: okhttp3.Request,
        requestState: InAppMessagingState,
        sseRevisions: LongArray,
        preferenceStore: InAppPreferenceStore
    ): okhttp3.Response {
        val url = originalRequest.url.toString()
        var replayInboxRevision: Long? = null
        // The server answers 304 per user ("nothing changed since this user was last sent their queue"),
        // so a queue body fetched for anyone else is never the answer.
        val cachedResponse = if (!isQueueRequest(originalRequest)) {
            preferenceStore.getNetworkResponse(url)
        } else {
            val requestOwner = QueueFetchKey.from(requestState)?.cacheOwner
            val cacheUrl = queueCacheUrl()
            synchronized(queueCacheLock) {
                // SSE rewrote the cached inbox since the request went out, so the replay is current.
                if (sseListRevisions[QueueMessageList.INBOX.ordinal] != sseRevisions[QueueMessageList.INBOX.ordinal]) {
                    replayInboxRevision = cachedSseInboxRevision
                }
                preferenceStore.getNetworkResponse(cacheUrl)
                    ?.takeIf { requestOwner != null && preferenceStore.getNetworkResponse(cacheOwnerKey(cacheUrl)) == requestOwner }
            }
        }
        return cachedResponse?.let {
            response.newBuilder()
                .body(it.toResponseBody(null))
                .code(200)
                .header(HEADER_FROM_CACHE, "true")
                .apply { replayInboxRevision?.let { header(HEADER_INBOX_REVISION, it.toString()) } }
                .build()
        } ?: response
    }

    override fun cacheSseMessages(list: QueueMessageList, messagesJson: String, streamKey: QueueFetchKey) {
        updateCachedList(list, streamKey, fromSse = true) { cached ->
            gson.fromJson(messagesJson, JsonArray::class.java)?.withoutRemoved(list, removedIds(list))?.also { messages ->
                if (list == QueueMessageList.IN_APP) addCachedBroadcasts(messages, cached)
            }
        }
    }

    // Views and deletes send no new body, so the cached one drops the message itself.
    private fun removeFromCachedList(list: QueueMessageList, queueId: String) {
        val key = QueueFetchKey.from(state) ?: return
        updateCachedList(list, key) { cached ->
            cached?.apply { removeAll { queueIdOf(it) == queueId } }
        }
    }

    // Writes [update]'s result over [list] (null keeps it) in [key]'s body, while [key] is current.
    private fun updateCachedList(list: QueueMessageList, key: QueueFetchKey, fromSse: Boolean = false, update: (cached: JsonArray?) -> JsonArray?) {
        val owner = key.cacheOwner
        val cacheUrl = queueCacheUrl()
        try {
            val store = inAppPreferenceStore
            synchronized(queueCacheLock) {
                if (QueueFetchKey.from(state) != key) return
                // Gist's 304 doesn't depend on what this device cached, so SSE starts a body for its owner.
                val body = cachedBody(store, cacheUrl, owner) ?: if (fromSse) emptyBody() else return
                body.add(list.responseKey, update(body.cachedList(list)) ?: return)
                store.saveNetworkResponse(cacheUrl, body.toString())
                store.saveNetworkResponse(cacheOwnerKey(cacheUrl), owner)
                if (fromSse) sseListRevisions[list.ordinal]++
                if (fromSse && list == QueueMessageList.INBOX) cachedSseInboxRevision = state.sseInboxRevision
            }
        } catch (e: Exception) {
            logger.debug("Could not update ${list.responseKey} in the cached queue: ${e.message}")
        }
    }

    // Callers hold queueCacheLock.
    private fun cachedBody(store: InAppPreferenceStore, cacheUrl: String, owner: String): JsonObject? =
        store.getNetworkResponse(cacheUrl)
            ?.takeIf { store.getNetworkResponse(cacheOwnerKey(cacheUrl)) == owner }
            ?.let { gson.fromJson(it, JsonObject::class.java) }

    private fun emptyBody(): JsonObject = JsonObject().apply { QueueMessageList.values().forEach { add(it.responseKey, JsonArray()) } }

    private fun JsonObject.cachedList(list: QueueMessageList): JsonArray? =
        get(list.responseKey)?.takeIf { it.isJsonArray }?.asJsonArray

    // Keeps the cached copy of each of [lists], which SSE rewrote after the response was requested.
    private fun keepCachedLists(responseBody: String, lists: List<QueueMessageList>, cached: JsonObject?): String {
        if (lists.isEmpty() || cached == null) return responseBody
        return try {
            val body = gson.fromJson(responseBody, JsonObject::class.java)
            lists.forEach { list ->
                val kept = cached.cachedList(list) ?: return@forEach
                // Only a 200 carries broadcasts, so this one's replace the cached ones.
                if (list == QueueMessageList.IN_APP) {
                    kept.removeAll(::isBroadcast)
                    addCachedBroadcasts(kept, body.cachedList(list))
                }
                body.add(list.responseKey, kept)
            }
            body.toString()
        } catch (e: Exception) {
            responseBody
        }
    }

    // Messages deleted or viewed in this process stay out of later snapshots, as they do in memory.
    private fun withoutRemoved(body: String, removed: Map<QueueMessageList, Set<String>>): String {
        if (removed.values.all { it.isEmpty() }) return body
        return try {
            gson.fromJson(body, JsonObject::class.java).apply { removed.forEach { (list, ids) -> cachedList(list)?.withoutRemoved(list, ids) } }.toString()
        } catch (e: Exception) {
            body
        }
    }

    private fun JsonArray.withoutRemoved(list: QueueMessageList, removed: Set<String>): JsonArray = apply {
        if (removed.isNotEmpty()) removeAll { queueIdOf(it) in removed && (list == QueueMessageList.INBOX || !isBroadcast(it)) }
    }

    // Callers hold queueCacheLock. A delete the server hasn't accepted can still be retried or undone,
    // so its message stays in the body a 304 replays.
    private fun removedIds(list: QueueMessageList): Set<String> {
        if (list != QueueMessageList.INBOX) return state.shownMessageQueueIds
        confirmedInboxDeletes.retainAll(state.deletedInboxMessageIds)
        return confirmedInboxDeletes.toSet()
    }

    private fun queueIdOf(entry: JsonElement): String? =
        (entry as? JsonObject)?.get("queueId")?.takeIf { it.isJsonPrimitive }?.asString

    private fun isBroadcast(entry: JsonElement): Boolean = gson.fromJson(entry, Message::class.java)?.isMessageAnonymous() == true

    private fun addCachedBroadcasts(messages: JsonArray, cached: JsonArray?) {
        if (cached == null) return
        val queueIds = messages.mapNotNull { gson.fromJson(it, Message::class.java)?.queueId }.toSet()
        cached
            .filter { entry -> gson.fromJson(entry, Message::class.java)?.let { it.isMessageAnonymous() && it.queueId !in queueIds } == true }
            .forEach(messages::add)
    }

    override fun fetchUserMessages(mustBeFresh: Boolean) {
        if (state.isPausedByUserJwtRejection) {
            logger.debug("Queue fetch paused until a new user JWT is set")
            return
        }
        // Without an identity the request carries no user token; it goes out uncoordinated, as before.
        val key = QueueFetchKey.from(state)
        val ticket = key?.let { queueFetches.begin(it, mustBeFresh) }
        if (key != null && ticket == null) {
            logger.debug("Queue fetch already in flight for this user, sharing it (mustBeFresh: $mustBeFresh)")
            return
        }

        scope.launch {
            try {
                logger.debug("Fetching user messages")
                val sseRevisionAtFetchStart = state.sseMessageRevision
                val latestMessagesResponse = gistQueueService.fetchMessagesForUser(sessionId = state.sessionId)

                val code = latestMessagesResponse.code()
                val userJwtRejectionReason = if (code == 401) parseUserJwtRejectionReason(latestMessagesResponse.errorBody()?.string()) else null
                val fromCache = latestMessagesResponse.headers()[HEADER_FROM_CACHE] == "true"
                val sseInboxRevision = latestMessagesResponse.headers()[HEADER_INBOX_REVISION]?.toLongOrNull()
                when {
                    // The identity changed while the request was in flight (logout, or another user
                    // identified), so these messages belong to the previous one.
                    key != null && QueueFetchKey.from(state) != key -> {
                        logger.debug("Discarding queue response for a previous user")
                        return@launch
                    }
                    userJwtRejectionReason != null -> handleUserJwtRejection(key, userJwtRejectionReason)
                    (code == 204 || code == 304) -> handleNoContent(code, sseRevisionAtFetchStart, sseInboxRevision)
                    latestMessagesResponse.isSuccessful -> handleSuccessfulFetch(
                        responseBody = latestMessagesResponse.body(),
                        fromCache = fromCache,
                        expectedSseRevision = sseRevisionAtFetchStart,
                        expectedSseInboxRevision = sseInboxRevision
                    )

                    else -> handleFailedFetch(code)
                }
                if ((code == 304 || latestMessagesResponse.isSuccessful) && state.failedInboxDeletes.values.any { !it.inFlight }) {
                    inAppMessagingManager.dispatch(InAppMessagingAction.RetryFailedInboxDeletes)
                }

                updatePollingInterval(latestMessagesResponse.headers())
                updateSseFlag(latestMessagesResponse.headers())
                updateInboxFlag(latestMessagesResponse.headers())
            } catch (e: Exception) {
                logger.debug("Error fetching messages: ${e.message}")
            } finally {
                if (ticket != null && queueFetches.finish(ticket)) {
                    logger.debug("Fetching queue again for a caller that needed newer data")
                    fetchUserMessages()
                }
            }
        }
    }

    private fun handleNoContent(responseCode: Int, expectedSseRevision: Long, expectedSseInboxRevision: Long?) {
        if (responseCode == 204) {
            logger.debug("No messages found for user with response code: $responseCode")
        } else {
            logger.debug("Queue not modified without a cached response; retaining last-known inline and inbox messages")
        }
        inAppMessagingManager.dispatch(
            InAppMessagingAction.ClearMessageQueue(
                isContentEmpty = responseCode == 204,
                expectedSseRevision = expectedSseRevision,
                expectedSseInboxRevision = expectedSseInboxRevision
            )
        )
    }

    // For cached responses (304), apply locally cached opened status to preserve user's changes.
    // For fresh responses (200), clear cached status and use server's data.
    private fun handleSuccessfulFetch(
        responseBody: QueueMessagesResponse?,
        fromCache: Boolean,
        expectedSseRevision: Long,
        expectedSseInboxRevision: Long?
    ) {
        if (responseBody == null) {
            logger.error("Received null response body for successful fetch")
            return
        }

        responseBody.let { response ->
            // Process in-app messages first
            val inAppMessages = response.inAppMessages
            logger.debug("Found ${inAppMessages.count()} in-app messages for user")
            // A replay without broadcasts keeps the store (it may hold another user's) and shows none
            val replayWithoutBroadcasts = fromCache && inAppMessages.none { it.isMessageAnonymous() }
            // Store anonymous messages locally for frequency management
            if (!replayWithoutBroadcasts) anonymousMessageManager.updateAnonymousMessagesLocalStore(inAppMessages)

            // Get eligible anonymous messages from local storage (respects frequency/dismissal rules)
            val eligibleAnonymousMessages = if (replayWithoutBroadcasts) emptyList() else anonymousMessageManager.getEligibleAnonymousMessages()

            // Filter out anonymous messages from server response (we use local ones instead)
            val regularMessages = inAppMessages.filter { !it.isMessageAnonymous() }

            // Combine regular messages with eligible anonymous messages
            val allMessages = regularMessages + eligibleAnonymousMessages

            logger.debug("Processing ${regularMessages.size} regular messages and ${eligibleAnonymousMessages.size} eligible anonymous messages")

            // Process all in-app messages through the normal queue
            inAppMessagingManager.dispatch(
                InAppMessagingAction.ProcessMessageQueue(
                    messages = allMessages,
                    expectedSseRevision = expectedSseRevision
                )
            )

            // Process inbox messages next
            val inboxMessages = response.inboxMessages
            logger.debug("Found ${inboxMessages.count()} inbox messages for user")
            val inboxMessagesMapped = inboxMessages.mapNotNull { item ->
                InboxMessageFactory.fromResponse(item)?.let { message ->
                    if (fromCache) {
                        // 304: apply cached opened status if available
                        val cachedOpenedStatus = inAppPreferenceStore.getInboxMessageOpenedStatus(message.queueId)
                        return@let cachedOpenedStatus?.let { message.copy(opened = it) } ?: message
                    } else {
                        // 200: clear cached status and use server's data
                        inAppPreferenceStore.clearInboxMessageOpenedStatus(message.queueId)
                        return@let message
                    }
                }
            }
            if (inboxMessagesMapped.size < inboxMessages.size) {
                logger.debug("Filtered out ${inboxMessages.size - inboxMessagesMapped.size} invalid inbox message(s)")
            }
            inAppMessagingManager.dispatch(
                InAppMessagingAction.ProcessInboxMessages(
                    messages = inboxMessagesMapped,
                    fromCache = fromCache,
                    expectedSseRevision = expectedSseInboxRevision
                )
            )
            // Visual-inbox messages are read straight from state.inboxMessages on demand;
            // the headless store keeps the last set across a failed poll (serve-stale).
        }
    }

    // Messages already shown are kept: the user and their queue haven't changed, only the token.
    @OptIn(InternalCustomerIOApi::class)
    private fun handleUserJwtRejection(key: QueueFetchKey?, reason: UserJwtRejectionReason) {
        val userId = key?.takeUnless { it.isAnonymous }?.userToken
        logger.error("In-app user JWT rejected for userId: $userId, reason: ${reason.value}")
        inAppMessagingManager.dispatch(InAppMessagingAction.UserJwtRejected(UserJwtRejection(userId = userId, token = key?.userJwt)))
        if (userId != null && state.isPausedByUserJwtRejection) {
            (SDKComponent.modules[ModuleMessagingInApp.MODULE_NAME] as? ModuleMessagingInApp)?.notifyUserJwtRejected(userId, reason)
        }
        val rejected = key?.userJwt
        if (userId != null && rejected != null && reason == UserJwtRejectionReason.EXPIRED) {
            SDKComponent.userJwtStore.refreshInBackground(userId, rejected)
        }
    }

    // Null when a 401 isn't Gist rejecting the user JWT, so it is handled as any other failure.
    private fun parseUserJwtRejectionReason(errorBody: String?): UserJwtRejectionReason? {
        if (errorBody.isNullOrBlank()) return null
        val body = try {
            Gson().fromJson(errorBody, UserJwtRejectionBody::class.java)
        } catch (e: JsonParseException) {
            null
        }
        if (body?.error != USER_JWT_REJECTED_ERROR) return null
        return UserJwtRejectionReason.values().firstOrNull { it.value == body.reason } ?: UserJwtRejectionReason.UNKNOWN
    }

    private data class UserJwtRejectionBody(val error: String?, val reason: String?)

    private fun handleFailedFetch(responseCode: Int) {
        logger.error("Failed to fetch messages: $responseCode")
        inAppMessagingManager.dispatch(InAppMessagingAction.ClearMessageQueue(isContentEmpty = false))
    }

    private fun updatePollingInterval(headers: Headers) {
        headers["X-Gist-Queue-Polling-Interval"]?.toIntOrNull()?.let { pollingIntervalSeconds ->
            if (pollingIntervalSeconds > 0) {
                val newPollingIntervalMilliseconds = (pollingIntervalSeconds * 1000).toLong()
                if (newPollingIntervalMilliseconds != state.pollInterval) {
                    logger.debug("Polling interval changed to: $pollingIntervalSeconds seconds")
                    inAppMessagingManager.dispatch(InAppMessagingAction.SetPollingInterval(newPollingIntervalMilliseconds))
                }
            }
        }
    }

    private fun updateSseFlag(headers: Headers) {
        val sseHeaderValue = headers["X-CIO-Use-SSE"]
        val sseEnabled = sseHeaderValue?.lowercase()?.toBooleanStrictOrNull() ?: false

        if (sseEnabled != state.sseEnabled) {
            SDKComponent.inAppSseLogger.logSseFlagChangedFromTo(state.sseEnabled, sseEnabled)
            inAppMessagingManager.dispatch(InAppMessagingAction.SetSseEnabled(sseEnabled))
        }
    }

    private fun updateInboxFlag(headers: Headers) {
        val inboxHeaderValue = headers[HEADER_INBOX_ENABLED]
        val wasEnabled = state.isInboxEnabled
        // An absent or unparseable header carries no enablement signal - 304s and error responses
        // routinely omit it - so the last known value stands rather than hiding the inbox.
        val inboxEnabled = inboxHeaderValue?.lowercase()?.toBooleanStrictOrNull() ?: wasEnabled

        logger.debug("$INBOX_LOG_TAG enablement header '$HEADER_INBOX_ENABLED'=${inboxHeaderValue ?: "<absent>"} -> $inboxEnabled (current=$wasEnabled)")

        val isTransitionToEnabled = inboxEnabled && !wasEnabled
        if (inboxEnabled != wasEnabled) {
            logger.info("$INBOX_LOG_TAG enablement transition: $wasEnabled -> $inboxEnabled")
            inAppMessagingManager.dispatch(InAppMessagingAction.SetInboxEnabled(inboxEnabled))
        }

        if (!inboxEnabled) return

        // Trigger the templates/branding fetch when:
        //  - enablement just flipped false -> true (initial load), OR
        //  - enabled but the fresh cache is missing/expired (fetch-if-missing).
        // The repository's fetch-if-missing short-circuits on a fresh cache and an
        // in-flight guard prevents overlapping polls from launching duplicate fetches.
        val cacheMiss = inboxRepository.needsTemplatesOrBrandingFetch()
        when {
            isTransitionToEnabled -> triggerInboxFetch(reason = "enablement transition")
            cacheMiss -> triggerInboxFetch(reason = "cache-miss (enabled, templates/branding missing or expired)")
            else -> logger.debug("$INBOX_LOG_TAG fetch not triggered: enabled and templates/branding cache fresh")
        }
    }

    // Launches the templates/branding fetch on the existing in-app/queue lifecycle
    // scope (the same scope the queue poll runs on). Never GlobalScope.
    private fun triggerInboxFetch(reason: String) {
        if (inboxRepository.isFetchInFlight) {
            logger.debug("$INBOX_LOG_TAG fetch already in-flight; skip trigger ($reason)")
            return
        }
        logger.info("$INBOX_LOG_TAG fetch triggered: $reason")
        scope.launch {
            try {
                inboxRepository.loadTemplatesAndBranding()
            } catch (e: Exception) {
                logger.error("$INBOX_LOG_TAG fetch launch failed: ${e.message}")
            }
        }
    }

    override fun logView(message: Message) {
        scope.launch {
            try {
                logger.debug("Logging view for message: $message")
                if (message.queueId != null) {
                    gistQueueService.logUserMessageView(message.queueId, sessionId = state.sessionId)
                    // The server keeps a broadcast after its view; the SDK tracks its frequency from the replay.
                    if (!message.isMessageAnonymous()) removeFromCachedList(QueueMessageList.IN_APP, message.queueId)
                } else {
                    gistQueueService.logMessageView(message.messageId, sessionId = state.sessionId)
                }
            } catch (e: Exception) {
                logger.debug("Failed to log message view: ${e.message}")
            }
        }
    }

    override fun logOpenedStatus(message: InboxMessage, opened: Boolean) {
        // Cached before the request so a 304 replayed while it is in flight keeps the change
        val generation = updateOpenedStatusRequests(message) { startOpenedStatusRequest(message.queueId, opened) }
        // Read now, while the message is marked, not when the coroutine sends the request.
        val markedState = state
        scope.launch {
            val succeeded = try {
                logger.debug("Updating inbox message ${message.toLogString()} opened status to: $opened")
                // Log updated opened status to server
                gistQueueService.logInboxMessageOpened(
                    queueId = message.queueId,
                    sessionId = markedState.sessionId,
                    body = mapOf("opened" to opened),
                    requestState = markedState
                )
                true
            } catch (e: Exception) {
                logger.error("Failed to update inbox message ${message.toLogString()} opened status: ${e.message}")
                false
            }
            generation?.let { updateOpenedStatusRequests(message) { finishOpenedStatusRequest(message.queueId, it, opened, succeeded) } }
        }
    }

    // Never throws: the preference store's DI getter does after SDK teardown.
    private fun <T> updateOpenedStatusRequests(message: InboxMessage, update: () -> T): T? = try {
        synchronized(openedStatusRequests, update)
    } catch (e: Exception) {
        logger.error("Failed to cache inbox message ${message.toLogString()} opened status: ${e.message}")
        null
    }

    private fun startOpenedStatusRequest(queueId: String, opened: Boolean): Int {
        val requests = openedStatusRequests[queueId] ?: OpenedStatusRequests(inAppPreferenceStore.getInboxMessageOpenedStatus(queueId))
        inAppPreferenceStore.saveInboxMessageOpenedStatus(queueId, opened)
        openedStatusRequests[queueId] = requests
        requests.pending += 1
        requests.latestOpened = opened
        return ++requests.latestGeneration
    }

    // The newest request's value stands unless it failed, then the newest confirmed one does
    private fun finishOpenedStatusRequest(queueId: String, generation: Int, opened: Boolean, succeeded: Boolean) {
        val requests = openedStatusRequests[queueId] ?: return
        if (succeeded && generation > requests.confirmedGeneration) {
            requests.confirmed = opened
            requests.confirmedGeneration = generation
        }
        if (!succeeded && generation == requests.latestGeneration) requests.latestOpened = null
        requests.pending -= 1
        if (requests.pending == 0) openedStatusRequests.remove(queueId)
        val status = requests.latestOpened ?: requests.confirmed
        if (status == null) {
            inAppPreferenceStore.clearInboxMessageOpenedStatus(queueId)
        } else {
            inAppPreferenceStore.saveInboxMessageOpenedStatus(queueId, status)
        }
    }

    override fun logDeleted(message: InboxMessage) = sendDelete(message) {
        InAppMessagingAction.RecordFailedInboxDelete(FailedInboxDelete(message))
    }

    override fun retryDelete(failedDelete: FailedInboxDelete) = sendDelete(failedDelete.message) {
        val retries = failedDelete.retries + 1
        if (retries < FailedInboxDelete.MAX_RETRIES) {
            InAppMessagingAction.RecordFailedInboxDelete(failedDelete.copy(retries = retries, inFlight = false))
        } else {
            InAppMessagingAction.RestoreInboxMessage(failedDelete.message)
        }
    }

    private fun sendDelete(message: InboxMessage, actionOnFailure: () -> InAppMessagingAction) {
        scope.launch {
            try {
                logger.debug("Deleting inbox message: ${message.toLogString()}")
                // Log deletion event to server
                gistQueueService.logUserMessageView(
                    queueId = message.queueId,
                    sessionId = state.sessionId
                )
            } catch (e: Exception) {
                logger.error("Failed to delete inbox message ${message.toLogString()}: ${e.message}")
                inAppMessagingManager.dispatch(actionOnFailure())
                return@launch
            }
            runCatching { inAppPreferenceStore.clearInboxMessageOpenedStatus(message.queueId) }
                .onFailure { logger.error("Failed to clear opened status of deleted inbox message ${message.toLogString()}: ${it.message}") }
            synchronized(queueCacheLock) { confirmedInboxDeletes += message.queueId }
            removeFromCachedList(QueueMessageList.INBOX, message.queueId)
        }
    }

    // Only the queue response is per identity; the visual-inbox templates/branding sharing this
    // client are workspace scoped and keep plain URL caching.
    private fun isQueueRequest(request: okhttp3.Request): Boolean = request.url.encodedPath == QUEUE_PATH

    // Keyed without sessionId so the body survives a restart.
    private fun queueCacheUrl(): String = baseUrl.toHttpUrl().newBuilder().encodedPath(QUEUE_PATH).build().toString()

    private fun cacheOwnerKey(url: String): String = "$url$CACHE_OWNER_SUFFIX"

    companion object {
        // Custom header to distinguish 304 responses (converted to 200) from genuine 200 responses
        private const val HEADER_FROM_CACHE = "X-CIO-MOBILE-SDK-Cache"

        // Set on queue responses only, never sent: the SSE inbox revision the response applies at.
        private const val HEADER_INBOX_REVISION = "X-CIO-MOBILE-SDK-Inbox-Revision"

        // The error Gist answers a rejected user JWT with, beside a `reason`.
        private const val USER_JWT_REJECTED_ERROR = "user_jwt_rejected"

        // Path of [GistQueueService.fetchMessagesForUser].
        private const val QUEUE_PATH = "/api/v4/users"

        // Stored next to a cached queue body: the identity it was fetched for.
        private const val CACHE_OWNER_SUFFIX = "#owner"

        // Server-driven enablement gate for the visual notification inbox.
        private const val HEADER_INBOX_ENABLED = "X-CIO-Inbox-Enabled"

        // Consistent, greppable prefix for visual-inbox log lines (matches the
        // data-layer InboxRepository.LOG_TAG).
        private const val INBOX_LOG_TAG = "[CIO-Inbox]"
    }
}

internal enum class QueueMessageList(val responseKey: String) {
    IN_APP("inAppMessages"),
    INBOX("inboxMessages")
}
