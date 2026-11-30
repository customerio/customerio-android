package io.customer.messaginginapp.gist.data.listeners

import com.google.gson.Gson
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.core.TestConstants
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.commontest.extensions.flushCoroutines
import io.customer.commontest.util.ScopeProviderStub
import io.customer.messaginginapp.MessagingInAppModuleConfig
import io.customer.messaginginapp.ModuleMessagingInApp
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.di.inAppPreferenceStore
import io.customer.messaginginapp.di.sseConnectionManager
import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.model.InboxMessage
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.response.QueueMessagesResponse
import io.customer.messaginginapp.gist.data.sse.ServerEvent
import io.customer.messaginginapp.gist.data.sse.SseService
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.state.InAppMessagingState
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * A 304 replays the last cached 200 body. The server answers 304 per user, so the queue body belongs
 * to the identity it was fetched for: after a user switch a 304 must not serve the previous user's
 * messages, and a response that arrives after the switch must not become the cached body. Other
 * responses on the shared client are workspace scoped and keep plain URL caching.
 */
@RunWith(RobolectricTestRunner::class)
class QueueResponseCacheTest : IntegrationTest() {

    private val scopeProviderStub = ScopeProviderStub.Unconfined()
    private val sseService = mockk<SseService>(relaxed = true)
    private lateinit var manager: InAppMessagingManager
    private lateinit var queue: Queue

    private val queueUrl = "https://gist.example.com/api/v4/users?sessionId=session-1"
    private val queueCacheUrl = "${GistEnvironment.PROD.getGistQueueApiUrl()}/api/v4/users"
    private val templatesUrl = "https://gist.example.com/api/v1/inbox/templates"
    private val body = """{"inAppMessages":[],"inboxMessages":[]}"""

    // A broadcast: only a 200 carries these, SSE `messages` never does. The route rule keeps it queued, not shown.
    private val broadcast = """{"messageId":"broadcast-message","queueId":"broadcast-queue",""" +
        """"properties":{"gist":{"routeRuleAndroid":"^never$","broadcast":{"frequency":{"count":2,"delay":0}}}}}"""
    private val sseInAppMessage = """{"messageId":"sse-message-1","queueId":"sse-queue-1","properties":{"gist":{"routeRuleAndroid":"^never$"}}}"""
    private fun inboxMessage(queueId: String) = """{"queueId":"$queueId","sentAt":"2026-11-25T07:07:31.000000Z"}"""
    private fun inAppMessage(queueId: String, persistent: Boolean = false) =
        """{"messageId":"message-$queueId","queueId":"$queueId","properties":{"gist":{"routeRuleAndroid":"^never$","persistent":$persistent}}}"""

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(scopeProviderStub)
                        overrideDependency<SseService>(sseService)
                    }
                }
            } + testConfig
        )

        ModuleMessagingInApp(
            config = MessagingInAppModuleConfig.Builder(
                siteId = TestConstants.Keys.SITE_ID,
                region = io.customer.sdk.data.model.Region.US
            ).build()
        ).attachToSDKComponent()

        manager = SDKComponent.inAppMessagingManager
        initialize()
        queue = Queue(queueServiceOverride = mockk(relaxed = true))
    }

    override fun teardown() {
        manager.dispatch(InAppMessagingAction.Reset)
        super.teardown()
    }

    private fun identify(userId: String) = dispatch(InAppMessagingAction.SetUserIdentifier(userId))

    private fun initialize() = dispatch(InAppMessagingAction.Initialize(siteId = "site", dataCenter = "us", environment = GistEnvironment.PROD))

    private fun currentSessionQueueUrl() = "https://gist.example.com/api/v4/users?sessionId=${manager.getCurrentState().sessionId}"

    /** Runs one SSE stream that delivers [event], through the SDK's connection manager. */
    private fun deliverSse(event: ServerEvent) {
        coEvery { sseService.connectSse(any(), any(), any()) } returns flowOf(event)
        SDKComponent.sseConnectionManager.startConnection()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
        SDKComponent.sseConnectionManager.stopConnection()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    /** A cold start: a new process initializes the SDK again, which starts a new session. */
    private fun restartApp() {
        initialize()
        queue = Queue(queueServiceOverride = mockk(relaxed = true))
    }

    /** Routes the SDK's own calls (the view and delete middlewares) to [queue]. */
    private fun sdkUsesQueue() = SDKComponent.overrideDependency<GistQueue>(queue)

    private fun message(json: String): Message = Gson().fromJson(json, Message::class.java)

    private fun inboxMessageWithId(queueId: String) = InboxMessage(
        queueId = queueId,
        deliveryId = null,
        expiry = null,
        sentAt = Date(),
        topics = emptyList(),
        type = "",
        opened = false,
        priority = null,
        properties = emptyMap()
    )

    private fun cachedBody(inAppMessages: List<String> = emptyList(), inboxMessages: List<String> = emptyList()) =
        """{"inAppMessages":[${inAppMessages.joinToString(",")}],"inboxMessages":[${inboxMessages.joinToString(",")}]}"""

    /** Restarts the app and returns what the new session's 304 replays. */
    private fun replayAfterRestart(): QueueMessagesResponse {
        restartApp()
        val response = intercept(currentSessionQueueUrl(), 304)
        assert(response.code == 200) { "expected the cached body to be served after a restart, got ${response.code}" }
        return parse(response)
    }

    private fun parse(response: Response): QueueMessagesResponse =
        Gson().fromJson(response.body?.string(), QueueMessagesResponse::class.java)

    private fun dispatch(action: InAppMessagingAction) {
        manager.dispatch(action)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    /** Intercepts a response to a request sent with [requestState], the state the interceptor snapshots. */
    private fun intercept(
        url: String,
        code: Int,
        requestState: InAppMessagingState = manager.getCurrentState(),
        responseBody: String = body
    ): Response {
        val request = Request.Builder().url(url).post("{}".toRequestBody()).build()
        val response = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("")
            .body((if (code == 200) responseBody else "").toResponseBody())
            .build()
        val method = Queue::class.java.getDeclaredMethod(
            "interceptResponse",
            Response::class.java,
            Request::class.java,
            InAppMessagingState::class.java
        )
        method.isAccessible = true
        return method.invoke(queue, response, request, requestState) as Response
    }

    @Test
    fun notModified_givenSameUser_expectCachedBodyServed() {
        identify("user-a")
        intercept(queueUrl, 200)

        val response = intercept(queueUrl, 304)

        assert(response.code == 200) { "expected the cached body to be served, got ${response.code}" }
        assert(response.body?.string() == body)
    }

    @Test
    fun notModified_givenAnotherUser_expectPassedThrough() {
        identify("user-a")
        intercept(queueUrl, 200)

        identify("user-b")
        val response = intercept(queueUrl, 304)

        assert(response.code == 304) { "expected the previous user's body not to be served, got ${response.code}" }
    }

    @Test
    fun notModified_givenAnonymousUserIdentified_expectPassedThrough() {
        dispatch(InAppMessagingAction.SetAnonymousIdentifier("anon-1"))
        intercept(queueUrl, 200)

        identify("user-a")
        val response = intercept(queueUrl, 304)

        assert(response.code == 304) { "expected the anonymous body not to be served, got ${response.code}" }
    }

    @Test
    fun notModified_givenBodyCachedWithoutOwner_expectPassedThrough() {
        // A body cached before its owner was recorded; whose it is can't be told.
        SDKComponent.inAppPreferenceStore.saveNetworkResponse(queueCacheUrl, body)
        identify("user-a")

        val response = intercept(queueUrl, 304)

        assert(response.code == 304) { "expected an ownerless body not to be served, got ${response.code}" }
    }

    @Test
    fun ok_givenUserChangedWhileInFlight_expectNotCached() {
        identify("user-a")
        val requestState = manager.getCurrentState()

        identify("user-b")
        intercept(queueUrl, 200, requestState)

        assert(SDKComponent.inAppPreferenceStore.getNetworkResponse(queueCacheUrl) == null) {
            "expected the previous user's response not to be cached"
        }
    }

    @Test
    fun notModified_givenNonQueueRequest_expectUrlCachingUnchanged() {
        identify("user-a")
        intercept(templatesUrl, 200)

        identify("user-b")
        val response = intercept(templatesUrl, 304)

        assert(response.code == 200) { "expected workspace-scoped responses to stay URL cached, got ${response.code}" }
    }

    // The ticket's path: the inbox message arrives over SSE, the app restarts, and the server answers
    // the new session's fetch with 304. The replayed body has to carry what SSE delivered.
    @Test
    fun notModified_givenSseInboxMessagesThenAppRestart_expectSseMessagesServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200)
        deliverSse(
            ServerEvent(
                ServerEvent.INBOX_MESSAGES,
                """[{"queueId":"sse-inbox-1","deliveryId":"delivery-1","sentAt":"2026-11-25T07:07:31.000000Z"}]"""
            )
        )

        restartApp()
        val response = intercept(currentSessionQueueUrl(), 304)

        assert(response.code == 200) { "expected the cached body to be served after a restart, got ${response.code}" }
        val replayed = parse(response)
        assert(replayed.inboxMessages.map { it.queueId } == listOf("sse-inbox-1")) {
            "expected the SSE-delivered inbox message, got ${replayed.inboxMessages}"
        }
        assert(replayed.inAppMessages.isEmpty())
    }

    @Test
    fun notModified_givenSseInAppMessagesThenAppRestart_expectSseMessagesServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200)
        deliverSse(ServerEvent(ServerEvent.MESSAGES, """[{"messageId":"sse-message-1","queueId":"sse-queue-1"}]"""))

        restartApp()
        val response = intercept(currentSessionQueueUrl(), 304)

        assert(response.code == 200) { "expected the cached body to be served after a restart, got ${response.code}" }
        val replayed = parse(response)
        assert(replayed.inAppMessages.map { it.queueId } == listOf("sse-queue-1")) {
            "expected the SSE-delivered in-app message, got ${replayed.inAppMessages}"
        }
        assert(replayed.inboxMessages.isEmpty())
    }

    @Test
    fun sseMessages_givenBodyCachedForAnotherUser_expectBodyUnchanged() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200)
        val cachedForUserA = SDKComponent.inAppPreferenceStore.getNetworkResponse(queueCacheUrl)

        identify("user-b")
        deliverSse(ServerEvent(ServerEvent.MESSAGES, """[{"messageId":"sse-message-1","queueId":"sse-queue-1"}]"""))

        assert(SDKComponent.inAppPreferenceStore.getNetworkResponse(queueCacheUrl) == cachedForUserA) {
            "expected another user's cached body to stay unchanged"
        }
    }

    // SSE `messages` never carries broadcasts, so writing it over the cached in-app list would drop them
    // from the next 304 replay, and the SDK would then clear every broadcast and its frequency tracking.
    @Test
    fun notModified_givenSseInAppMessagesThenAppRestart_expectCachedBroadcastsKept() {
        identify("user-a")
        intercept(
            currentSessionQueueUrl(),
            200,
            responseBody = """{"inAppMessages":[$broadcast,{"messageId":"old-message","queueId":"old-queue"}],"inboxMessages":[]}"""
        )
        deliverSse(ServerEvent(ServerEvent.MESSAGES, """[{"messageId":"sse-message-1","queueId":"sse-queue-1"}]"""))

        restartApp()
        val response = intercept(currentSessionQueueUrl(), 304)

        assert(response.code == 200) { "expected the cached body to be served after a restart, got ${response.code}" }
        val replayed = parse(response).inAppMessages.map { it.queueId }
        assert(replayed == listOf("sse-queue-1", "broadcast-queue")) {
            "expected the SSE message and the cached broadcast, got $replayed"
        }
    }

    // The server answers 304 for a user within one workspace and region. The same user id under another
    // site id, public key or data center has its own queue, so the body cached for the first is never the answer.
    @Test
    fun notModified_givenSameUserUnderAnotherSiteId_expectPassedThrough() =
        assertNotServedAfterSwitchingTo("site id", InAppMessagingAction.Initialize(siteId = "other-site", dataCenter = "us", environment = GistEnvironment.PROD))

    @Test
    fun notModified_givenSameUserInAnotherDataCenter_expectPassedThrough() =
        assertNotServedAfterSwitchingTo("data center", InAppMessagingAction.Initialize(siteId = "site", dataCenter = "eu", environment = GistEnvironment.PROD))

    @Test
    fun notModified_givenSameUserUnderAnotherPublicKey_expectPassedThrough() =
        assertNotServedAfterSwitchingTo(
            "public key",
            InAppMessagingAction.Initialize(siteId = "site", dataCenter = "us", environment = GistEnvironment.PROD, publicKey = "pk_other")
        )

    private fun assertNotServedAfterSwitchingTo(what: String, otherWorkspace: InAppMessagingAction.Initialize) {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200)

        dispatch(otherWorkspace)
        queue = Queue(queueServiceOverride = mockk(relaxed = true))
        val response = intercept(currentSessionQueueUrl(), 304)

        assert(response.code == 304) { "expected a body cached under another $what not to be served, got ${response.code}" }
    }

    // Views and deletes change the server's queue without a new body, so the cached one has to follow them,
    // or a 304 after a restart brings back what the user already viewed or deleted.
    @Test
    fun notModified_givenInboxMessageDeletedThenAppRestart_expectDeletedMessageNotServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"), inboxMessage("inbox-b"))))

        queue.logDeleted(inboxMessageWithId("inbox-a"))

        val replayed = replayAfterRestart().inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-b")) { "expected only the inbox message not deleted, got $replayed" }
    }

    @Test
    fun notModified_givenInAppMessageShownThenAppRestart_expectShownMessageNotServedAndBroadcastKept() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inAppMessages = listOf(inAppMessage("queue-m"), broadcast)))
        sdkUsesQueue()

        dispatch(InAppMessagingAction.DisplayMessage(message(inAppMessage("queue-m"))))
        // A broadcast's view is logged too, but the server keeps it and the SDK tracks its frequency from the replay.
        queue.logView(message(broadcast))

        val replayed = replayAfterRestart().inAppMessages.map { it.queueId }
        assert(replayed == listOf("broadcast-queue")) { "expected the shown message dropped and the broadcast kept, got $replayed" }
    }

    // The SDK marks a persistent message shown, and logs its view, only when it is closed via its close action.
    @Test
    fun notModified_givenPersistentMessageShownAndDismissedNotViaClose_expectServed() {
        val persistent = inAppMessage("queue-p", persistent = true)
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inAppMessages = listOf(persistent)))
        sdkUsesQueue()

        dispatch(InAppMessagingAction.DisplayMessage(message(persistent)))
        dispatch(InAppMessagingAction.DismissMessage(message(persistent), shouldLog = true, viaCloseAction = false))

        val replayed = replayAfterRestart().inAppMessages.map { it.queueId }
        assert(replayed == listOf("queue-p")) { "expected the persistent message kept, got $replayed" }
    }

    @Test
    fun notModified_givenPersistentMessageClosedViaCloseAction_expectNotServed() {
        val persistent = inAppMessage("queue-p", persistent = true)
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inAppMessages = listOf(persistent)))
        sdkUsesQueue()

        dispatch(InAppMessagingAction.DisplayMessage(message(persistent)))
        dispatch(InAppMessagingAction.DismissMessage(message(persistent), shouldLog = true, viaCloseAction = true))

        val replayed = replayAfterRestart().inAppMessages.map { it.queueId }
        assert(replayed.isEmpty()) { "expected the closed persistent message dropped, got $replayed" }
    }

    @Test
    fun notModified_givenViewAndDeleteFailedThenAppRestart_expectCachedBodyUnchanged() {
        identify("user-a")
        val cached = cachedBody(inAppMessages = listOf(inAppMessage("queue-m")), inboxMessages = listOf(inboxMessage("inbox-a")))
        intercept(currentSessionQueueUrl(), 200, responseBody = cached)
        val failingService = mockk<GistQueueService>(relaxed = true)
        coEvery { failingService.logUserMessageView(any(), any()) } throws IOException("offline")
        queue = Queue(queueServiceOverride = failingService)

        queue.logView(message(inAppMessage("queue-m")))
        queue.logDeleted(inboxMessageWithId("inbox-a"))

        val replayed = replayAfterRestart()
        assert(replayed.inAppMessages.map { it.queueId } == listOf("queue-m")) { "expected the in-app message kept, got ${replayed.inAppMessages}" }
        assert(replayed.inboxMessages.map { it.queueId } == listOf("inbox-a")) { "expected the inbox message kept, got ${replayed.inboxMessages}" }
    }

    // The client can't order an SSE snapshot or a poll response against its own view or delete call, so one
    // built before the server applied it can land after the call returned. Writing it as-is would put the
    // message back in the cached body, and a 304 after a restart would replay it.
    @Test
    fun notModified_givenInboxMessageDeletedThenSseSnapshotStillHasIt_expectDeletedMessageNotServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"), inboxMessage("inbox-b"))))
        sdkUsesQueue()

        queue.logDeleted(inboxMessageWithId("inbox-a"))
        deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("inbox-a")},${inboxMessage("inbox-b")}]"))

        val replayed = replayAfterRestart().inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-b")) { "expected only the inbox message not deleted, got $replayed" }
    }

    @Test
    fun notModified_givenInAppMessageShownThenSseSnapshotStillHasIt_expectShownMessageNotServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inAppMessages = listOf(inAppMessage("queue-m"))))
        sdkUsesQueue()

        dispatch(InAppMessagingAction.DisplayMessage(message(inAppMessage("queue-m"))))
        deliverSse(ServerEvent(ServerEvent.MESSAGES, "[${inAppMessage("queue-m")},${inAppMessage("queue-n")}]"))

        val replayed = replayAfterRestart().inAppMessages.map { it.queueId }
        assert(replayed == listOf("queue-n")) { "expected the shown message dropped and the new one kept, got $replayed" }
    }

    @Test
    fun notModified_givenBroadcastViewedThenSseSnapshot_expectBroadcastKept() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inAppMessages = listOf(broadcast, inAppMessage("queue-m"))))
        sdkUsesQueue()

        queue.logView(message(broadcast))
        deliverSse(ServerEvent(ServerEvent.MESSAGES, "[${inAppMessage("queue-m")}]"))

        val replayed = replayAfterRestart().inAppMessages.map { it.queueId }
        assert(replayed == listOf("queue-m", "broadcast-queue")) { "expected the SSE message and the viewed broadcast, got $replayed" }
    }

    @Test
    fun notModified_givenDeleteFailedThenSseSnapshotHasIt_expectMessageServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"))))
        val failingService = mockk<GistQueueService>(relaxed = true)
        coEvery { failingService.logUserMessageView(any(), any()) } throws IOException("offline")
        queue = Queue(queueServiceOverride = failingService)
        sdkUsesQueue()

        queue.logDeleted(inboxMessageWithId("inbox-a"))
        deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("inbox-a")},${inboxMessage("inbox-b")}]"))

        val replayed = replayAfterRestart().inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-a", "inbox-b")) { "expected the message whose delete failed kept, got $replayed" }
    }

    // A poll in flight while the message is on screen can answer after its view was logged.
    @Test
    fun notModified_givenInAppMessageShownThenOlderPollStillHasIt_expectShownMessageNotServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inAppMessages = listOf(inAppMessage("queue-m"))))
        sdkUsesQueue()

        dispatch(InAppMessagingAction.DisplayMessage(message(inAppMessage("queue-m"))))
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inAppMessages = listOf(inAppMessage("queue-m"), inAppMessage("queue-n"))))

        val replayed = replayAfterRestart().inAppMessages.map { it.queueId }
        assert(replayed == listOf("queue-n")) { "expected the shown message dropped and the new one kept, got $replayed" }
    }

    // The same path end to end: the SDK's OkHttp client and GistQueueService, pointed at a server that
    // answers 200, then (after SSE and a restart) 304.
    @Test
    fun fetchUserMessages_givenSseInboxMessagesThenRestartAndNotModified_expectRealClientReplaysSseAndBroadcast() {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody("""{"inAppMessages":[$broadcast],"inboxMessages":[${inboxMessage("inbox-a")}]}""")
            )
            queueServedBy(server).fetchUserMessages()
            assert(manager.getCurrentState().inboxMessages.map { it.queueId } == listOf("inbox-a"))

            deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("inbox-a")},${inboxMessage("inbox-b")}]"))
            deliverSse(ServerEvent(ServerEvent.MESSAGES, "[$sseInAppMessage]"))

            // A cold start: new session, new Queue, and nothing in memory yet.
            initialize()
            dispatch(InAppMessagingAction.ProcessMessageQueue(messages = emptyList()))
            dispatch(InAppMessagingAction.ProcessInboxMessages(emptyList()))
            server.enqueue(MockResponse().setResponseCode(304))
            val service = RecordingQueueService()
            queueServedBy(server, service).fetchUserMessages()

            val response = service.lastResponse
            assert(response?.code() == 200 && response.headers()["X-CIO-MOBILE-SDK-Cache"] == "true") {
                "expected the 304 to be answered from the cache, got ${response?.code()} ${response?.headers()}"
            }
            assert(response?.body()?.inboxMessages?.map { it.queueId } == listOf("inbox-a", "inbox-b")) {
                "expected the SSE inbox messages in the replay, got ${response?.body()?.inboxMessages}"
            }
            assert(response?.body()?.inAppMessages?.map { it.queueId } == listOf("sse-queue-1", "broadcast-queue")) {
                "expected the SSE in-app message and the broadcast in the replay, got ${response?.body()?.inAppMessages}"
            }
            val state = manager.getCurrentState()
            assert(state.inboxMessages.map { it.queueId }.toSet() == setOf("inbox-a", "inbox-b")) {
                "expected the replay to restore the inbox, got ${state.inboxMessages}"
            }
            assert(state.messagesInQueue.map { it.queueId }.toSet() == setOf("sse-queue-1", "broadcast-queue")) {
                "expected the SSE message and the still-eligible broadcast queued, got ${state.messagesInQueue}"
            }

            assert(server.requestCount == 2) { "expected one fetch per session, got ${server.requestCount}" }
            val requests = List(2) { server.takeRequest(1, TimeUnit.SECONDS)!! }
            assert(requests.all { it.requestUrl?.encodedPath == "/api/v4/users" })
            val sessionIds = requests.map { it.requestUrl?.queryParameter("sessionId") }
            assert(sessionIds.distinct().size == 2) { "expected each session to send its own id, got $sessionIds" }
        } finally {
            server.shutdown()
        }
    }

    /**
     * A new [Queue] whose own HTTP client (cache, interceptor, headers) talks to [server] through the
     * SDK's GistQueueService interface. Only the base URL differs; the cache key still comes from the environment.
     */
    private fun queueServedBy(server: MockWebServer, service: RecordingQueueService = RecordingQueueService()): Queue {
        val queue = Queue(queueServiceOverride = service)
        service.delegate = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(GsonConverterFactory.create())
            .client(queue.httpClient)
            .build()
            .create(GistQueueService::class.java)
        return queue
    }

    /** Blocks on each call, so fetchUserMessages has handled the response when it returns. */
    private class RecordingQueueService : GistQueueService {
        lateinit var delegate: GistQueueService
        var lastResponse: retrofit2.Response<QueueMessagesResponse>? = null

        override suspend fun fetchMessagesForUser(body: Any, sessionId: String) =
            runBlocking { delegate.fetchMessagesForUser(body, sessionId) }.also { lastResponse = it }

        override suspend fun logMessageView(messageId: String, sessionId: String) = Unit
        override suspend fun logUserMessageView(queueId: String, sessionId: String) = Unit
        override suspend fun logInboxMessageOpened(queueId: String, sessionId: String, body: Map<String, Boolean>) = Unit
    }
}
