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
import io.customer.messaginginapp.di.inAppPreferenceStore
import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.model.response.InboxMessageResponse
import io.customer.messaginginapp.gist.data.model.response.QueueMessagesResponse
import io.customer.messaginginapp.inbox.data.InboxFetchOutcome
import io.customer.messaginginapp.inbox.data.InboxRepository
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.Date
import kotlinx.coroutines.CompletableDeferred
import okhttp3.Headers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Response

/**
 * A 304 replays the last cached queue body, so the opened status the user set locally has to be
 * applied over it from the moment the change is sent, and match the server again if the request fails.
 */
@RunWith(RobolectricTestRunner::class)
class QueueInboxOpenedStatusTest : IntegrationTest() {

    private val scopeProviderStub = ScopeProviderStub.Unconfined()
    private val mockRepository: InboxRepository = mockk(relaxed = true)
    private val mockQueueService: GistQueueService = mockk(relaxed = true)

    private lateinit var module: ModuleMessagingInApp
    private lateinit var manager: InAppMessagingManager
    private lateinit var queue: Queue

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(scopeProviderStub)
                        overrideDependency<InboxRepository>(mockRepository)
                    }
                }
            } + testConfig
        )

        coEvery { mockRepository.loadTemplatesAndBranding() } returns InboxFetchOutcome.Hidden("test")

        module = ModuleMessagingInApp(
            config = MessagingInAppModuleConfig.Builder(siteId = TestConstants.Keys.SITE_ID).build()
        ).apply { attachToSDKComponent() }

        manager = SDKComponent.inAppMessagingManager
        manager.dispatch(InAppMessagingAction.Initialize(siteId = "site", dataCenter = "us", environment = GistEnvironment.PROD))
        manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-1"))
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        queue = Queue(queueServiceOverride = mockQueueService)
        SDKComponent.overrideDependency<GistQueue>(queue)

        fetch(fromCache = false)
    }

    override fun teardown() {
        manager.dispatch(InAppMessagingAction.Reset)
        super.teardown()
    }

    // The server's view of the message, served fresh (200) or replayed from the cached body (304).
    private fun fetch(fromCache: Boolean, serverOpened: Boolean = false) {
        val response: Response<QueueMessagesResponse> = mockk(relaxed = true) {
            every { code() } returns 200
            every { isSuccessful() } returns true
            every { headers() } returns if (fromCache) Headers.headersOf("X-CIO-MOBILE-SDK-Cache", "true") else Headers.headersOf()
            every { body() } returns QueueMessagesResponse(
                inboxMessages = listOf(InboxMessageResponse(queueId = "q1", deliveryId = "d1", sentAt = Date(0), opened = serverOpened))
            )
        }
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns response
        queue.fetchUserMessages()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    private fun currentMessage() = manager.getCurrentState().inboxMessages.single()

    private fun setOpened(opened: Boolean) {
        if (opened) module.inbox().markMessageOpened(currentMessage()) else module.inbox().markMessageUnopened(currentMessage())
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    // Each opened-status request waits on its own deferred, answered in dispatch order by the caller.
    private fun holdOpenedStatusRequests(count: Int): List<CompletableDeferred<Unit>> {
        val requests = List(count) { CompletableDeferred<Unit>() }
        val pending = ArrayDeque(requests)
        coEvery { mockQueueService.logInboxMessageOpened(any(), any(), any(), any()) } coAnswers { pending.removeFirst().await() }
        return requests
    }

    private fun CompletableDeferred<Unit>.answer(succeeded: Boolean) {
        if (succeeded) complete(Unit) else completeExceptionally(IOException("offline"))
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    private fun assertNotModifiedPollShows(opened: Boolean) {
        fetch(fromCache = true)
        assertEquals(opened, currentMessage().opened)
    }

    @Test
    fun markMessageOpened_givenNotModifiedPollWhileRequestInFlight_expectMessageStaysOpened() {
        val openRequest = CompletableDeferred<Unit>()
        coEvery { mockQueueService.logInboxMessageOpened(any(), any(), any(), any()) } coAnswers { openRequest.await() }

        setOpened(true)
        fetch(fromCache = true)

        assertEquals(true, currentMessage().opened)
        openRequest.complete(Unit)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    @Test
    fun markMessageOpened_givenFreshPollWhileRequestInFlight_expectLaterNotModifiedPollShowsOpened() {
        val openRequest = CompletableDeferred<Unit>()
        coEvery { mockQueueService.logInboxMessageOpened(any(), any(), any(), any()) } coAnswers { openRequest.await() }

        setOpened(true)
        fetch(fromCache = false)
        openRequest.complete(Unit)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
        fetch(fromCache = true)

        assertEquals(true, currentMessage().opened)
    }

    @Test
    fun markMessageOpened_givenRequestFails_expectNotModifiedPollShowsServerStatus() {
        coEvery { mockQueueService.logInboxMessageOpened(any(), any(), any(), any()) } throws IOException("offline")

        setOpened(true)
        fetch(fromCache = true)

        assertEquals(false, currentMessage().opened)
    }

    @Test
    fun markMessageUnopened_givenRequestFailsAfterEarlierOpen_expectNotModifiedPollKeepsItOpened() {
        setOpened(true)
        coEvery { mockQueueService.logInboxMessageOpened(any(), any(), any(), any()) } throws IOException("offline")

        setOpened(false)
        fetch(fromCache = true)

        assertEquals(true, currentMessage().opened)
    }

    @Test
    fun markMessageUnopened_givenOpenAndUnopenBothFailInOrder_expectNotModifiedPollShowsServerStatus() {
        val (open, unopen) = holdOpenedStatusRequests(2)
        setOpened(true)
        setOpened(false)

        open.answer(succeeded = false)
        unopen.answer(succeeded = false)

        assertNotModifiedPollShows(opened = false)
    }

    @Test
    fun markMessageUnopened_givenOpenSucceedsWhileUnopenInFlight_expectUnopenedThroughout() {
        val (open, unopen) = holdOpenedStatusRequests(2)
        setOpened(true)
        setOpened(false)

        open.answer(succeeded = true)
        assertNotModifiedPollShows(opened = false)
        unopen.answer(succeeded = true)
        assertNotModifiedPollShows(opened = false)
    }

    @Test
    fun markMessageUnopened_givenOpenSucceedsAndUnopenFails_expectOpenedOnceSettled() {
        val (open, unopen) = holdOpenedStatusRequests(2)
        setOpened(true)
        setOpened(false)

        open.answer(succeeded = true)
        assertNotModifiedPollShows(opened = false)
        unopen.answer(succeeded = false)
        assertNotModifiedPollShows(opened = true)
    }

    @Test
    fun markMessageUnopened_givenOpenFailsAndUnopenSucceeds_expectUnopened() {
        val (open, unopen) = holdOpenedStatusRequests(2)
        setOpened(true)
        setOpened(false)

        open.answer(succeeded = false)
        assertNotModifiedPollShows(opened = false)
        unopen.answer(succeeded = true)
        assertNotModifiedPollShows(opened = false)
    }

    @Test
    fun markMessageOpened_givenEarlierRequestFailsWhileReopenInFlight_expectOpenedThroughout() {
        val (open, unopen, reopen) = holdOpenedStatusRequests(3)
        setOpened(true)
        setOpened(false)
        setOpened(true)

        open.answer(succeeded = false)
        assertNotModifiedPollShows(opened = true)
        unopen.answer(succeeded = true)
        assertNotModifiedPollShows(opened = true)
        reopen.answer(succeeded = true)
        assertNotModifiedPollShows(opened = true)
    }

    @Test
    fun markMessageOpened_givenOlderSuccessArrivesLateAndReopenFails_expectNewestSuccessfulValue() {
        val (open, unopen, reopen) = holdOpenedStatusRequests(3)
        setOpened(true)
        setOpened(false)
        setOpened(true)

        unopen.answer(succeeded = true)
        assertNotModifiedPollShows(opened = true)
        open.answer(succeeded = true)
        assertNotModifiedPollShows(opened = true)
        reopen.answer(succeeded = false)
        assertNotModifiedPollShows(opened = false)
    }

    @Test
    fun markMessageUnopened_givenFreshPollWhileRequestInFlightAndItFails_expectNotModifiedPollShowsServerStatus() {
        setOpened(true)
        val (unopen) = holdOpenedStatusRequests(1)
        setOpened(false)
        fetch(fromCache = false)

        unopen.answer(succeeded = false)

        assertNull(SDKComponent.inAppPreferenceStore.getInboxMessageOpenedStatus("q1"))
        assertNotModifiedPollShows(opened = false)
    }

    @Test
    fun markMessageOpened_givenFreshPollThenAnotherRequestAndBothFail_expectNotModifiedPollShowsServerStatus() {
        setOpened(true)
        val (unopen, reopen) = holdOpenedStatusRequests(2)
        setOpened(false)
        fetch(fromCache = false)
        setOpened(true)

        unopen.answer(succeeded = false)
        assertNotModifiedPollShows(opened = true)
        reopen.answer(succeeded = false)
        assertNull(SDKComponent.inAppPreferenceStore.getInboxMessageOpenedStatus("q1"))
        assertNotModifiedPollShows(opened = false)
    }

    @Test
    fun markMessageOpened_givenFreshPollThenOlderSucceedsAndNewestFails_expectOlderSuccessfulValue() {
        setOpened(true)
        val (unopen, reopen) = holdOpenedStatusRequests(2)
        setOpened(false)
        setOpened(true)
        fetch(fromCache = false, serverOpened = true)

        unopen.answer(succeeded = true)
        reopen.answer(succeeded = false)

        fetch(fromCache = true, serverOpened = true)
        assertEquals(false, currentMessage().opened)
    }

    @Test
    fun markMessageOpened_givenFreshPollThenSuccessOlderThanConfirmedArrivesAndNewestFails_expectNotModifiedPollShowsServerStatus() {
        val (open, unopen, reopen) = holdOpenedStatusRequests(3)
        setOpened(true)
        setOpened(false)
        setOpened(true)
        unopen.answer(succeeded = true)
        fetch(fromCache = false)

        open.answer(succeeded = true)
        assertNotModifiedPollShows(opened = true)
        reopen.answer(succeeded = false)
        assertNull(SDKComponent.inAppPreferenceStore.getInboxMessageOpenedStatus("q1"))
        assertNotModifiedPollShows(opened = false)
    }

    @Test
    fun markMessageUnopened_givenMessageDeletedWhileRequestInFlightAndItFails_expectNoCachedStatus() {
        setOpened(true)
        val (unopen) = holdOpenedStatusRequests(1)
        setOpened(false)
        module.inbox().markMessageDeleted(currentMessage())
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        unopen.answer(succeeded = false)

        assertNull(SDKComponent.inAppPreferenceStore.getInboxMessageOpenedStatus("q1"))
    }
}
