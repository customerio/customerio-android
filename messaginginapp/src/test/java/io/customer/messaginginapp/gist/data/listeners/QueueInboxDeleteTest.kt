package io.customer.messaginginapp.gist.data.listeners

import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.core.TestConstants
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.commontest.extensions.flushCoroutines
import io.customer.commontest.util.ScopeProviderStub
import io.customer.messaginginapp.MessagingInAppModuleConfig
import io.customer.messaginginapp.ModuleMessagingInApp
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.model.InboxMessage
import io.customer.messaginginapp.gist.data.model.response.InboxMessageResponse
import io.customer.messaginginapp.gist.data.model.response.QueueMessagesResponse
import io.customer.messaginginapp.state.FailedInboxDelete
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.messaginginapp.testutils.extension.createInboxMessage
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.Date
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Headers
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
class QueueInboxDeleteTest : IntegrationTest() {

    private val scopeProviderStub = ScopeProviderStub.Standard()
    private val mockQueueService: GistQueueService = mockk(relaxed = true)
    private val forwardingGistQueue: GistQueue = mockk(relaxed = true)
    private val pendingDeletes = mutableListOf<CompletableDeferred<Unit>>()

    private lateinit var manager: InAppMessagingManager
    private lateinit var queue: Queue

    private val keep = createInboxMessage(queueId = "keep-1")
    private val doomed = createInboxMessage(queueId = "doomed-1", opened = true)

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(scopeProviderStub)
                        overrideDependency<GistQueue>(forwardingGistQueue)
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
        manager.dispatch(InAppMessagingAction.Initialize(siteId = "site", dataCenter = "us", environment = GistEnvironment.PROD))
        manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-1"))
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        queue = Queue(queueServiceOverride = mockQueueService)
        // The store's middleware sends deletes through the DI queue; route them to the queue under test.
        every { forwardingGistQueue.logDeleted(any()) } answers { queue.logDeleted(firstArg()) }
        every { forwardingGistQueue.retryDelete(any()) } answers { queue.retryDelete(firstArg()) }
        coEvery { mockQueueService.logUserMessageView(any(), any()) } coAnswers {
            CompletableDeferred<Unit>().also { pendingDeletes += it }.await()
        }
        // The server still lists the message, as it would after a delete it never received.
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep, doomed)

        manager.dispatch(InAppMessagingAction.ProcessInboxMessages(listOf(keep, doomed)))
    }

    override fun teardown() {
        manager.dispatch(InAppMessagingAction.Reset)
        super.teardown()
    }

    private fun queueResponse(vararg messages: InboxMessage, fromCache: Boolean = false): Response<QueueMessagesResponse> = mockk(relaxed = true) {
        every { code() } returns 200
        every { headers() } returns if (fromCache) Headers.headersOf("X-CIO-MOBILE-SDK-Cache", "true") else Headers.headersOf()
        every { isSuccessful() } returns true
        every { body() } returns QueueMessagesResponse(
            inboxMessages = messages.map { InboxMessageResponse(queueId = it.queueId, deliveryId = it.deliveryId, sentAt = Date()) }
        )
    }

    private fun noContentResponse(): Response<QueueMessagesResponse> = mockk(relaxed = true) {
        every { code() } returns 204
        every { headers() } returns Headers.headersOf()
        every { isSuccessful() } returns true
        every { body() } returns null
    }

    private fun failedResponse(): Response<QueueMessagesResponse> = mockk(relaxed = true) {
        every { code() } returns 500
        every { headers() } returns Headers.headersOf()
        every { isSuccessful() } returns false
        every { body() } returns null
    }

    private fun deleteDoomed() {
        manager.dispatch(InAppMessagingAction.InboxAction.DeleteMessage(doomed))
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    private fun fetchSucceeds() {
        queue.fetchUserMessages()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    private fun failDelete(index: Int) {
        pendingDeletes[index].completeExceptionally(HttpException(Response.error<Unit>(500, "".toResponseBody())))
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    private fun acceptDelete(index: Int) {
        pendingDeletes[index].complete(Unit)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    private fun visibleIds(): Set<String> = manager.getCurrentState().inboxMessages.mapTo(HashSet()) { it.queueId }

    @Test
    fun logDeleted_givenServerAcceptsDelete_expectMessageStaysDeleted() {
        deleteDoomed()
        acceptDelete(0)

        val state = manager.getCurrentState()
        assertEquals(setOf("keep-1"), visibleIds())
        assertTrue(state.deletedInboxMessageIds.contains("doomed-1"))
        assertTrue(state.failedInboxDeletes.isEmpty())
    }

    @Test
    fun logDeleted_givenServerRejectsDelete_expectMessageStaysHidden() {
        deleteDoomed()
        failDelete(0)

        val state = manager.getCurrentState()
        assertEquals(setOf("keep-1"), visibleIds())
        assertTrue(state.deletedInboxMessageIds.contains("doomed-1"))
        assertEquals(FailedInboxDelete(doomed, retries = 0), state.failedInboxDeletes["doomed-1"])
    }

    @Test
    fun retryDelete_givenLaterFetchSucceeds_expectDeleteSentAgain() {
        deleteDoomed()
        failDelete(0)

        fetchSucceeds()
        assertEquals(2, pendingDeletes.size)

        // A retry still in flight is not sent again by the next fetch
        fetchSucceeds()
        assertEquals(2, pendingDeletes.size)

        acceptDelete(1)
        fetchSucceeds()
        assertEquals(2, pendingDeletes.size)

        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep)
        fetchSucceeds()

        assertEquals(2, pendingDeletes.size)
        assertEquals(setOf("keep-1"), visibleIds())
        assertTrue(manager.getCurrentState().failedInboxDeletes.isEmpty())
    }

    @Test
    fun retryDelete_givenLaterFetchFails_expectNoRetry() {
        deleteDoomed()
        failDelete(0)
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns failedResponse()

        fetchSucceeds()

        val state = manager.getCurrentState()
        assertEquals(1, pendingDeletes.size)
        assertEquals(setOf("keep-1"), visibleIds())
        assertEquals(FailedInboxDelete(doomed, retries = 0), state.failedInboxDeletes["doomed-1"])

        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep, doomed)
        fetchSucceeds()
        assertEquals(2, pendingDeletes.size)
    }

    @Test
    fun retryDelete_givenThreeRetriesFail_expectMessageRestored() {
        deleteDoomed()
        failDelete(0)

        for (retry in 1..2) {
            fetchSucceeds()
            failDelete(retry)
            assertEquals(setOf("keep-1"), visibleIds())
        }
        fetchSucceeds()
        failDelete(3)

        val state = manager.getCurrentState()
        assertEquals(4, pendingDeletes.size)
        assertEquals(setOf("keep-1", "doomed-1"), visibleIds())
        assertFalse(state.deletedInboxMessageIds.contains("doomed-1"))
        assertTrue(state.failedInboxDeletes.isEmpty())

        fetchSucceeds()
        assertEquals(4, pendingDeletes.size)
    }

    @Test
    fun retryDelete_givenRetryFailsAfterReset_expectNotRestoredOrRetried() {
        deleteDoomed()
        failDelete(0)
        fetchSucceeds()
        assertEquals(2, pendingDeletes.size)

        manager.dispatch(InAppMessagingAction.Reset)
        manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-2"))
        failDelete(1)
        assertTrue(manager.getCurrentState().failedInboxDeletes.isEmpty())

        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep)
        fetchSucceeds()

        assertEquals(2, pendingDeletes.size)
        assertEquals(setOf("keep-1"), visibleIds())
    }

    @Test
    fun retryDelete_givenThirdRetryFailsAfterUserSwitch_expectMessageNotRestored() {
        deleteDoomed()
        failDelete(0)
        for (retry in 1..2) {
            fetchSucceeds()
            failDelete(retry)
        }
        fetchSucceeds()
        assertEquals(4, pendingDeletes.size)

        manager.dispatch(InAppMessagingAction.Reset)
        manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-2"))
        failDelete(3)

        val state = manager.getCurrentState()
        assertFalse(visibleIds().contains("doomed-1"))
        assertTrue(state.failedInboxDeletes.isEmpty())
    }

    @Test
    fun logDeleted_givenFirstDeleteFailsAfterUserSwitch_expectNotRecordedOrRetried() {
        deleteDoomed()

        manager.dispatch(InAppMessagingAction.Reset)
        manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-2"))
        failDelete(0)
        assertTrue(manager.getCurrentState().failedInboxDeletes.isEmpty())

        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep)
        fetchSucceeds()

        assertEquals(1, pendingDeletes.size)
        assertEquals(setOf("keep-1"), visibleIds())
    }

    @Test
    fun retryDelete_givenLaterFetchNoLongerListsMessage_expectNoRetry() {
        deleteDoomed()
        failDelete(0)
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep)

        fetchSucceeds()

        val state = manager.getCurrentState()
        assertEquals(1, pendingDeletes.size)
        assertEquals(setOf("keep-1"), visibleIds())
        assertTrue(state.failedInboxDeletes.isEmpty())
    }

    @Test
    fun retryDelete_givenReplayedCacheLeavesMessageOut_expectDeleteSentAgain() {
        deleteDoomed()
        failDelete(0)
        // The cached body a 304 replays leaves out messages deleted here, even ones the server still has
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep, fromCache = true)

        fetchSucceeds()

        assertEquals(2, pendingDeletes.size)
        assertEquals(setOf("keep-1"), visibleIds())
    }

    @Test
    fun retryDelete_givenReplayedCacheIsEmpty_expectDeleteSentAgain() {
        manager.dispatch(InAppMessagingAction.InboxAction.DeleteMessage(keep))
        deleteDoomed()
        failDelete(0)
        failDelete(1)
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(fromCache = true)

        fetchSucceeds()

        assertEquals(4, pendingDeletes.size)
        assertTrue(visibleIds().isEmpty())
    }

    @Test
    fun retryDelete_givenLaterFetchHasNoContent_expectNoRetryAndNoRestore() {
        deleteDoomed()
        failDelete(0)
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns noContentResponse()

        fetchSucceeds()
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep, doomed)
        fetchSucceeds()

        val state = manager.getCurrentState()
        assertEquals(1, pendingDeletes.size)
        assertEquals(setOf("keep-1"), visibleIds())
        assertTrue(state.failedInboxDeletes.isEmpty())
    }

    @Test
    fun retryDelete_givenEmptyListWhileRetryInFlight_expectNotRecordedOrRetried() {
        deleteDoomed()
        failDelete(0)
        fetchSucceeds()
        assertEquals(2, pendingDeletes.size)

        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse()
        fetchSucceeds()
        failDelete(1)
        assertTrue(manager.getCurrentState().failedInboxDeletes.isEmpty())

        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns queueResponse(keep, doomed)
        fetchSucceeds()

        assertEquals(2, pendingDeletes.size)
        assertEquals(setOf("keep-1"), visibleIds())
    }

    @Test
    fun retryDelete_givenEmptyListWhileThirdRetryInFlight_expectMessageNotRestored() {
        deleteDoomed()
        failDelete(0)
        for (retry in 1..2) {
            fetchSucceeds()
            failDelete(retry)
        }
        fetchSucceeds()
        assertEquals(4, pendingDeletes.size)

        manager.dispatch(InAppMessagingAction.ProcessInboxMessages(emptyList()))
        failDelete(3)

        val state = manager.getCurrentState()
        assertTrue(visibleIds().isEmpty())
        assertTrue(state.deletedInboxMessageIds.contains("doomed-1"))
        assertTrue(state.failedInboxDeletes.isEmpty())
    }
}
