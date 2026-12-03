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
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.messaginginapp.testutils.extension.createInboxMessage
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.coEvery
import io.mockk.mockk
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

    private val scopeProviderStub = ScopeProviderStub.Unconfined()
    private val mockQueueService: GistQueueService = mockk(relaxed = true)

    private lateinit var manager: InAppMessagingManager
    private lateinit var queue: Queue

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(scopeProviderStub)
                        // The middleware's own delete call is a no-op; each test drives `queue` directly.
                        overrideDependency<GistQueue>(mockk(relaxed = true))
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
    }

    override fun teardown() {
        manager.dispatch(InAppMessagingAction.Reset)
        super.teardown()
    }

    private fun givenDeleteResponds(code: Int) {
        if (code == 200) {
            coEvery { mockQueueService.logUserMessageView(any(), any()) } returns Unit
        } else {
            coEvery { mockQueueService.logUserMessageView(any(), any()) } throws HttpException(Response.error<Unit>(code, "".toResponseBody()))
        }
    }

    private fun deleteLocally(message: InboxMessage) {
        manager.dispatch(InAppMessagingAction.InboxAction.DeleteMessage(message))
        assertTrue(manager.getCurrentState().inboxMessages.none { it.queueId == message.queueId })
    }

    @Test
    fun logDeleted_givenServerRejectsDelete_expectMessageRestored() {
        val keep = createInboxMessage(queueId = "keep-1")
        val doomed = createInboxMessage(queueId = "doomed-1", opened = true)
        manager.dispatch(InAppMessagingAction.ProcessInboxMessages(listOf(keep, doomed)))
        deleteLocally(doomed)
        givenDeleteResponds(500)

        queue.logDeleted(doomed)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        val state = manager.getCurrentState()
        assertEquals(setOf(keep, doomed), state.inboxMessages)
        assertFalse(state.deletedInboxMessageIds.contains("doomed-1"))
    }

    @Test
    fun logDeleted_givenServerAcceptsDelete_expectMessageStaysDeleted() {
        val doomed = createInboxMessage(queueId = "doomed-1")
        manager.dispatch(InAppMessagingAction.ProcessInboxMessages(listOf(doomed)))
        deleteLocally(doomed)
        givenDeleteResponds(200)

        queue.logDeleted(doomed)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        val state = manager.getCurrentState()
        assertTrue(state.inboxMessages.isEmpty())
        assertTrue(state.deletedInboxMessageIds.contains("doomed-1"))
    }

    @Test
    fun logDeleted_givenServerRejectsDeleteAfterReset_expectMessageNotRestored() {
        val doomed = createInboxMessage(queueId = "doomed-1")
        manager.dispatch(InAppMessagingAction.ProcessInboxMessages(listOf(doomed)))
        deleteLocally(doomed)
        manager.dispatch(InAppMessagingAction.Reset)
        manager.dispatch(InAppMessagingAction.SetUserIdentifier("user-2"))
        givenDeleteResponds(404)

        queue.logDeleted(doomed)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        assertTrue(manager.getCurrentState().inboxMessages.isEmpty())
    }
}
