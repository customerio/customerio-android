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
import io.customer.messaginginapp.state.ModalMessageState
import io.customer.messaginginapp.state.UserJwt
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.coEvery
import io.mockk.mockk
import java.io.IOException
import java.util.Date
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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

    private fun failingDeletes(): GistQueueService = mockk<GistQueueService>(relaxed = true).also {
        coEvery { it.logUserMessageView(any(), any()) } throws IOException("offline")
    }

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
        val sseRevisions = Queue::class.java.getDeclaredField("sseListRevisions").apply { isAccessible = true }.get(queue) as LongArray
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
            InAppMessagingState::class.java,
            LongArray::class.java
        )
        method.isAccessible = true
        return method.invoke(queue, response, request, requestState, sseRevisions.copyOf()) as Response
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
    fun notModified_givenRefreshedJwtForSameUser_expectCachedBodyServed() {
        identify("user-a")
        dispatch(InAppMessagingAction.SetUserJwt(UserJwt("user-a", "jwt-1")))
        intercept(queueUrl, 200)

        dispatch(InAppMessagingAction.SetUserJwt(UserJwt("user-a", "jwt-2")))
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

    // The ticket's path: SSE delivers, the app restarts, and the server answers 304.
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

    // Gist answers 304 from what it last sent the user, not from what this device cached.
    @Test
    fun notModified_givenSseBeforeAnyCachedResponseThenAppRestart_expectSseMessagesServed() {
        identify("user-a")
        deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("sse-inbox-1")}]"))
        deliverSse(ServerEvent(ServerEvent.MESSAGES, "[$sseInAppMessage]"))

        val replayed = replayAfterRestart()
        assert(replayed.inboxMessages.map { it.queueId } == listOf("sse-inbox-1")) { "expected the SSE inbox message, got ${replayed.inboxMessages}" }
        assert(replayed.inAppMessages.map { it.queueId } == listOf("sse-queue-1")) { "expected the SSE in-app message, got ${replayed.inAppMessages}" }
    }

    @Test
    fun notModified_givenSseAfterAnotherUsersBodyThenAppRestart_expectOnlySseMessagesServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"))))

        identify("user-b")
        deliverSse(ServerEvent(ServerEvent.MESSAGES, "[$sseInAppMessage]"))

        val replayed = replayAfterRestart()
        assert(replayed.inAppMessages.map { it.queueId } == listOf("sse-queue-1")) { "expected user-b's SSE message, got ${replayed.inAppMessages}" }
        assert(replayed.inboxMessages.isEmpty()) { "expected nothing of user-a's, got ${replayed.inboxMessages}" }
    }

    // An SSE-started body carries no broadcasts, so its replay must not clear the stored ones.
    @Test
    fun fetchUserMessages_givenSseStartedBodyReplayedOn304_expectStoredBroadcastsAndTrackingKept() {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            val fetching = queueServedBy(server)
            SDKComponent.overrideDependency<GistQueue>(fetching)
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"inAppMessages":[$broadcast],"inboxMessages":[]}"""))
            fetching.fetchUserMessages()
            flushCoroutines(scopeProviderStub.inAppLifecycleScope)
            val store = SDKComponent.inAppPreferenceStore
            val before = store.getAnonymousMessages()
            assert(before != null && before.contains("broadcast-queue")) { "expected the broadcast stored, got $before" }
            store.incrementAnonymousTimesShown("broadcast-queue")

            identify("user-b")
            deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("sse-inbox-1")}]"))
            server.enqueue(MockResponse().setResponseCode(304))
            fetching.fetchUserMessages()
            flushCoroutines(scopeProviderStub.inAppLifecycleScope)

            val after = store.getAnonymousMessages()
            val shown = store.getAnonymousTimesShown("broadcast-queue")
            assert(after != null && after.contains("broadcast-queue") && shown == 1) {
                "expected the stored broadcast and its tracking kept after the replay, got $after shown=$shown"
            }
            assert(manager.getCurrentState().inboxMessages.map { it.queueId } == listOf("sse-inbox-1")) {
                "expected the replay to restore the SSE inbox, got ${manager.getCurrentState().inboxMessages}"
            }
        } finally {
            server.shutdown()
        }
    }

    // The broadcast store is device-wide, so a replay without broadcasts must not show user-a's.
    @Test
    fun fetchUserMessages_givenAnotherUsersBroadcastStoredThenSseBodyReplayedOn304_expectBroadcastNotQueued() {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            val fetching = queueServedBy(server)
            SDKComponent.overrideDependency<GistQueue>(fetching)
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"inAppMessages":[$broadcast],"inboxMessages":[]}"""))
            fetching.fetchUserMessages()
            flushCoroutines(scopeProviderStub.inAppLifecycleScope)
            assert(manager.getCurrentState().messagesInQueue.map { it.queueId } == listOf("broadcast-queue"))

            identify("user-b")
            deliverSse(ServerEvent(ServerEvent.MESSAGES, "[$sseInAppMessage]"))
            server.enqueue(MockResponse().setResponseCode(304))
            val service = RecordingQueueService()
            queueServedBy(server, service).fetchUserMessages()
            flushCoroutines(scopeProviderStub.inAppLifecycleScope)

            assert(service.lastResponse?.headers()?.get("X-CIO-MOBILE-SDK-Cache") == "true") { "expected a replay, got ${service.lastResponse}" }
            val queued = manager.getCurrentState().messagesInQueue.map { it.queueId }
            assert(queued == listOf("sse-queue-1")) { "expected only user-b's SSE message, got $queued" }
        } finally {
            server.shutdown()
        }
    }

    // user-a's stream delivers an event after the switch to user-b and user-b's 200.
    @Test
    fun sseMessages_givenOldStreamEventHandledAfterUserSwitch_expectNotCachedForNewUser() {
        identify("user-a")
        coEvery { sseService.connectSse(any(), any(), any()) } returns flow {
            identify("user-b")
            intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-b"))))
            emit(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("inbox-a")}]"))
        }
        SDKComponent.sseConnectionManager.startConnection()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
        SDKComponent.sseConnectionManager.stopConnection()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        val replayed = replayAfterRestart().inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-b")) { "expected only user-b's inbox, got $replayed" }
    }

    // SSE `messages` never carries broadcasts, so the cached ones have to survive its write.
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

    // The same user id in another workspace or data center has its own queue.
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

    // Views and deletes send no new body, so the cached one has to follow them.
    @Test
    fun notModified_givenInboxMessageDeletedThenAppRestart_expectDeletedMessageNotServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"), inboxMessage("inbox-b"))))

        queue.logDeleted(inboxMessageWithId("inbox-a"))

        val replayed = replayAfterRestart().inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-b")) { "expected only the inbox message not deleted, got $replayed" }
    }

    // A later snapshot that still carries a deleted or viewed message must not put it back.
    @Test
    fun notModified_givenInboxMessageDeletedThenOlderSseSnapshot_expectDeletedMessageNotServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"), inboxMessage("inbox-b"))))
        sdkUsesQueue()
        dispatch(InAppMessagingAction.ProcessInboxMessages(listOf(inboxMessageWithId("inbox-a"), inboxMessageWithId("inbox-b"))))

        dispatch(InAppMessagingAction.InboxAction.DeleteMessage(inboxMessageWithId("inbox-a")))
        deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("inbox-a")},${inboxMessage("inbox-b")}]"))

        val replayed = replayAfterRestart().inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-b")) { "expected the deleted message to stay out, got $replayed" }
    }

    @Test
    fun notModified_givenInboxMessageDeletedThenOlderResponse_expectDeletedMessageNotServed() {
        identify("user-a")
        val olderBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"), inboxMessage("inbox-b")))
        intercept(currentSessionQueueUrl(), 200, responseBody = olderBody)
        sdkUsesQueue()
        dispatch(InAppMessagingAction.ProcessInboxMessages(listOf(inboxMessageWithId("inbox-a"), inboxMessageWithId("inbox-b"))))

        dispatch(InAppMessagingAction.InboxAction.DeleteMessage(inboxMessageWithId("inbox-a")))
        intercept(currentSessionQueueUrl(), 200, responseBody = olderBody)

        val replayed = replayAfterRestart().inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-b")) { "expected the deleted message to stay out, got $replayed" }
    }

    // A delete the server hasn't accepted can still be retried or undone, so snapshots keep the message.
    @Test
    fun notModified_givenInboxDeleteFailedThenSseSnapshotAndRestart_expectMessageServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"), inboxMessage("inbox-b"))))
        queue = Queue(queueServiceOverride = failingDeletes())
        sdkUsesQueue()
        dispatch(InAppMessagingAction.ProcessInboxMessages(listOf(inboxMessageWithId("inbox-a"), inboxMessageWithId("inbox-b"))))

        dispatch(InAppMessagingAction.InboxAction.DeleteMessage(inboxMessageWithId("inbox-a")))
        deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("inbox-a")},${inboxMessage("inbox-b")}]"))

        val replayed = replayAfterRestart().inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-a", "inbox-b")) { "expected the message whose delete failed kept, got $replayed" }
    }

    @Test
    fun notModified_givenInboxDeleteFailedThenOlderResponse_expectMessageServed() {
        identify("user-a")
        val olderBody = cachedBody(inboxMessages = listOf(inboxMessage("inbox-a"), inboxMessage("inbox-b")))
        intercept(currentSessionQueueUrl(), 200, responseBody = olderBody)
        queue = Queue(queueServiceOverride = failingDeletes())
        sdkUsesQueue()
        dispatch(InAppMessagingAction.ProcessInboxMessages(listOf(inboxMessageWithId("inbox-a"), inboxMessageWithId("inbox-b"))))

        dispatch(InAppMessagingAction.InboxAction.DeleteMessage(inboxMessageWithId("inbox-a")))
        intercept(currentSessionQueueUrl(), 200, responseBody = olderBody)

        val replayed = parse(intercept(currentSessionQueueUrl(), 304)).inboxMessages.map { it.queueId }
        assert(replayed == listOf("inbox-a", "inbox-b")) { "expected the message whose delete failed kept, got $replayed" }
    }

    @Test
    fun notModified_givenInAppMessageShownThenOlderSseSnapshot_expectShownMessageNotServed() {
        identify("user-a")
        intercept(currentSessionQueueUrl(), 200, responseBody = cachedBody(inAppMessages = listOf(inAppMessage("queue-m"))))
        sdkUsesQueue()

        dispatch(InAppMessagingAction.DisplayMessage(message(inAppMessage("queue-m"))))
        deliverSse(ServerEvent(ServerEvent.MESSAGES, "[${inAppMessage("queue-m")},${inAppMessage("queue-n")}]"))

        val replayed = replayAfterRestart().inAppMessages.map { it.queueId }
        assert(replayed == listOf("queue-n")) { "expected the shown message to stay out, got $replayed" }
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

    // The ticket's path end to end through the SDK's own client: 200, SSE, restart, 304.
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

    // A 200 requested before SSE updated the cache lands after it, so the cache keeps the SSE lists.
    @Test
    fun fetchUserMessages_givenSseWhileOlderResponseInFlight_expectReplayKeepsSseListsAndBroadcast() {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            val fetching = queueServedBy(server)
            SDKComponent.overrideDependency<GistQueue>(fetching)
            server.enqueue(MockResponse().setResponseCode(200).setBody(body))
            fetching.fetchUserMessages()

            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("sse-inbox-1")}]"))
                    deliverSse(ServerEvent(ServerEvent.MESSAGES, "[$sseInAppMessage]"))
                    return MockResponse().setResponseCode(200).setBody("""{"inAppMessages":[$broadcast],"inboxMessages":[]}""")
                }
            }
            fetching.fetchUserMessages()

            val replayed = replayAfterRestart()
            assert(replayed.inboxMessages.map { it.queueId } == listOf("sse-inbox-1")) { "expected the SSE inbox kept, got ${replayed.inboxMessages}" }
            assert(replayed.inAppMessages.map { it.queueId } == listOf("sse-queue-1", "broadcast-queue")) {
                "expected the SSE in-app message and the 200's broadcast, got ${replayed.inAppMessages}"
            }
        } finally {
            server.shutdown()
        }
    }

    // The same late responses in memory: the inbox SSE delivered while the request was in flight stays.
    @Test
    fun fetchUserMessages_givenSseInboxWhileOlderResponseInFlight_expectStateKeepsSseInbox() =
        assertInboxAfterResponse(sseDuringRequest = true, response = pollInbox(), expected = listOf("sse-inbox-1"))

    @Test
    fun fetchUserMessages_givenSseInboxWhileOlderNoContentInFlight_expectStateKeepsSseInbox() =
        assertInboxAfterResponse(sseDuringRequest = true, response = MockResponse().setResponseCode(204), expected = listOf("sse-inbox-1"))

    @Test
    fun fetchUserMessages_givenResponseRequestedAfterSseInbox_expectResponseApplied() =
        assertInboxAfterResponse(sseDuringRequest = false, response = pollInbox(), expected = listOf("poll-inbox-1"))

    @Test
    fun fetchUserMessages_givenNoContentRequestedAfterSseInbox_expectInboxCleared() =
        assertInboxAfterResponse(sseDuringRequest = false, response = MockResponse().setResponseCode(204), expected = emptyList())

    // An SSE in-app snapshot is a different list, so it doesn't hold back the inbox of a response requested before it.
    @Test
    fun fetchUserMessages_givenSseInAppWhileOlderResponseInFlight_expectResponseInboxApplied() {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            val fetching = queueServedBy(server)
            SDKComponent.overrideDependency<GistQueue>(fetching)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    deliverSse(ServerEvent(ServerEvent.MESSAGES, "[$sseInAppMessage]"))
                    return pollInbox()
                }
            }
            fetching.fetchUserMessages()

            val state = manager.getCurrentState()
            assert(state.inboxMessages.map { it.queueId } == listOf("poll-inbox-1")) { "expected the response's inbox, got ${state.inboxMessages}" }
            assert(state.messagesInQueue.map { it.queueId } == listOf("sse-queue-1")) { "expected the SSE in-app queue kept, got ${state.messagesInQueue}" }
        } finally {
            server.shutdown()
        }
    }

    // The fetch started before the SSE inbox, but the request went out after it, so the response is newer.
    @Test
    fun fetchUserMessages_givenSseInboxAfterFetchStartBeforeSend_expectResponseApplied() {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            val service = RecordingQueueService()
            // On its own thread: inside the fetch's coroutine, the stream would only start after the fetch.
            service.beforeFetch = { thread { deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("sse-inbox-1")}]")) }.join() }
            val fetching = queueServedBy(server, service)
            SDKComponent.overrideDependency<GistQueue>(fetching)
            server.enqueue(pollInbox())
            fetching.fetchUserMessages()

            val inbox = manager.getCurrentState().inboxMessages.map { it.queueId }
            assert(inbox == listOf("poll-inbox-1")) { "expected the response's inbox, got $inbox" }
        } finally {
            server.shutdown()
        }
    }

    // A 304 replays the cached inbox SSE just rewrote, so the local opened status still applies.
    @Test
    fun fetchUserMessages_givenSseInboxWhileOlderNotModifiedInFlight_expectOpenedStatusKept() {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            val unopened = """{"queueId":"inbox-1","sentAt":"2026-11-25T07:07:31.000000Z","opened":false}"""
            val fetching = queueServedBy(server)
            SDKComponent.overrideDependency<GistQueue>(fetching)
            server.enqueue(MockResponse().setResponseCode(200).setBody(cachedBody(inboxMessages = listOf(unopened))))
            fetching.fetchUserMessages()
            SDKComponent.inAppPreferenceStore.saveInboxMessageOpenedStatus("inbox-1", true)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[$unopened]"))
                    return MockResponse().setResponseCode(304)
                }
            }
            fetching.fetchUserMessages()

            val inbox = manager.getCurrentState().inboxMessages.map { it.queueId to it.opened }
            assert(inbox == listOf("inbox-1" to true)) { "expected [(inbox-1, true)], got $inbox" }
        } finally {
            server.shutdown()
        }
    }

    // A 304 replays the cached inbox while SSE's next inbox event has reached state but not the cache yet.
    @Test
    fun fetchUserMessages_givenNotModifiedBetweenSseInboxDispatchAndCacheWrite_expectNewerSseInboxKept() {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            val fetching = queueServedBy(server)
            var pendingCacheWrite: (() -> Unit)? = null
            SDKComponent.overrideDependency<GistQueue>(
                object : GistQueue by fetching {
                    override fun cacheSseMessages(list: QueueMessageList, messagesJson: String, streamKey: QueueFetchKey) {
                        val write = { fetching.cacheSseMessages(list, messagesJson, streamKey) }
                        if (messagesJson.contains("sse-inbox-b")) pendingCacheWrite = write else write()
                    }
                }
            )
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("sse-inbox-a")}]"))
                    deliverSse(ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("sse-inbox-b")}]"))
                    return MockResponse().setResponseCode(304)
                }
            }
            fetching.fetchUserMessages()
            val write = pendingCacheWrite
            assert(write != null) { "expected the second SSE inbox's cache write to be held back" }
            write?.invoke()

            val inbox = manager.getCurrentState().inboxMessages.map { it.queueId }
            assert(inbox == listOf("sse-inbox-b")) { "expected [sse-inbox-b], got $inbox" }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun fetchUserMessages_givenPreviousUsersSseMessagesDuringNewUsersFetch_expectNewUsersQueueAndNoModal() {
        val server = MockWebServer()
        server.start()
        try {
            dispatch(InAppMessagingAction.Reset)
            identify("user-a")
            val release = CompletableDeferred<Unit>()
            coEvery { sseService.connectSse(any(), any(), any()) } returns flow {
                release.await()
                emit(ServerEvent(ServerEvent.MESSAGES, """[{"messageId":"message-a-2","queueId":"a-2","properties":{"gist":{}}}]"""))
            }
            SDKComponent.sseConnectionManager.startConnection()
            flushCoroutines(scopeProviderStub.inAppLifecycleScope)
            dispatch(InAppMessagingAction.Reset)
            identify("user-b")
            val fetching = queueServedBy(server)
            SDKComponent.overrideDependency<GistQueue>(fetching)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    release.complete(Unit)
                    flushCoroutines(scopeProviderStub.inAppLifecycleScope)
                    return MockResponse().setResponseCode(200).setBody(cachedBody(inAppMessages = listOf(inAppMessage("new-b"))))
                }
            }
            try {
                fetching.fetchUserMessages()
            } finally {
                SDKComponent.sseConnectionManager.stopConnection()
                flushCoroutines(scopeProviderStub.inAppLifecycleScope)
            }

            val state = manager.getCurrentState()
            val queued = state.messagesInQueue.map { it.queueId }
            assert(queued == listOf("new-b")) {
                "expected user-b's [new-b] in memory, got $queued (userId=${state.userId}, sseMessageRevision=${state.sseMessageRevision})"
            }
            assert(state.modalMessageState == ModalMessageState.Initial) {
                "expected user-a's a-2 not to load for ${state.userId}, modal state is ${state.modalMessageState}"
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun fetchUserMessages_givenPreviousUsersSseInboxDuringNewUsersFetch_expectNewUsersInbox() {
        val server = MockWebServer()
        server.start()
        try {
            fetchAsUserBWhileUserAStreamDelivers(
                server = server,
                event = ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("inbox-a")}]"),
                response = MockResponse().setResponseCode(200).setBody(cachedBody(inboxMessages = listOf(inboxMessage("inbox-b"))))
            )

            val inbox = manager.getCurrentState().inboxMessages.map { it.queueId }
            assert(inbox == listOf("inbox-b")) { "expected [inbox-b], got $inbox" }
        } finally {
            server.shutdown()
        }
    }

    private fun pollInbox() = MockResponse().setResponseCode(200).setBody(cachedBody(inboxMessages = listOf(inboxMessage("poll-inbox-1"))))

    /** SSE delivers `sse-inbox-1` during the request, or before it is sent; then [response] lands. */
    private fun assertInboxAfterResponse(sseDuringRequest: Boolean, response: MockResponse, expected: List<String>) {
        val server = MockWebServer()
        server.start()
        try {
            identify("user-a")
            val fetching = queueServedBy(server)
            SDKComponent.overrideDependency<GistQueue>(fetching)
            val sseInbox = ServerEvent(ServerEvent.INBOX_MESSAGES, "[${inboxMessage("sse-inbox-1")}]")
            if (!sseDuringRequest) deliverSse(sseInbox)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (sseDuringRequest) deliverSse(sseInbox)
                    return response
                }
            }
            fetching.fetchUserMessages()

            val inbox = manager.getCurrentState().inboxMessages.map { it.queueId }
            assert(inbox == expected) { "expected inbox $expected in memory, got $inbox" }
            assert(server.requestCount == 1) { "expected one fetch, got ${server.requestCount}" }
        } finally {
            server.shutdown()
        }
    }

    /** user-a's stream delivers [event] after Reset and identify(user-b), while user-b's fetch, answered with [response], is in flight. */
    private fun fetchAsUserBWhileUserAStreamDelivers(server: MockWebServer, event: ServerEvent, response: MockResponse) {
        dispatch(InAppMessagingAction.Reset)
        identify("user-a")
        val release = CompletableDeferred<Unit>()
        coEvery { sseService.connectSse(any(), any(), any()) } returns flow {
            release.await()
            emit(event)
        }
        SDKComponent.sseConnectionManager.startConnection()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
        dispatch(InAppMessagingAction.Reset)
        identify("user-b")
        val fetching = queueServedBy(server)
        SDKComponent.overrideDependency<GistQueue>(fetching)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                release.complete(Unit)
                flushCoroutines(scopeProviderStub.inAppLifecycleScope)
                return response
            }
        }
        try {
            fetching.fetchUserMessages()
        } finally {
            SDKComponent.sseConnectionManager.stopConnection()
            flushCoroutines(scopeProviderStub.inAppLifecycleScope)
        }
    }

    /** A new [Queue] whose own HTTP client talks to [server]; the cache key still comes from the environment. */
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
        var beforeFetch: () -> Unit = {}

        override suspend fun fetchMessagesForUser(body: Any, sessionId: String): retrofit2.Response<QueueMessagesResponse> {
            beforeFetch()
            return runBlocking { delegate.fetchMessagesForUser(body, sessionId) }.also { lastResponse = it }
        }

        override suspend fun logMessageView(messageId: String, sessionId: String) = Unit
        override suspend fun logUserMessageView(queueId: String, sessionId: String) = Unit
        override suspend fun logInboxMessageOpened(queueId: String, sessionId: String, body: Map<String, Boolean>, requestState: InAppMessagingState) = Unit
    }
}
