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
import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.response.QueueMessagesResponse
import io.customer.messaginginapp.inbox.data.InboxFetchOutcome
import io.customer.messaginginapp.inbox.data.InboxRepository
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.Logger
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.Headers
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Response

/**
 * Records what this SDK does with a queued message whose `position` it does not know, which is why
 * full screen is sent as its own `fullScreen` key: `MessagePosition.valueOf` throws on an unknown value.
 * The app does not crash: the queue fetch catches the exception. But the whole response is dropped,
 * including the valid messages fetched with it.
 */
@RunWith(RobolectricTestRunner::class)
class QueueUnknownPositionTest : IntegrationTest() {

    private val scopeProviderStub = ScopeProviderStub.Unconfined()
    private val mockRepository: InboxRepository = mockk(relaxed = true)
    private val mockQueueService: GistQueueService = mockk(relaxed = true)
    private val mockLogger: Logger = mockk(relaxed = true)

    private lateinit var manager: InAppMessagingManager
    private lateinit var queue: Queue

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(scopeProviderStub)
                        overrideDependency<InboxRepository>(mockRepository)
                        overrideDependency<Logger>(mockLogger)
                    }
                }
            } + testConfig
        )
        coEvery { mockRepository.loadTemplatesAndBranding() } returns InboxFetchOutcome.Hidden("test")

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

    // The route rule keeps each message queued instead of displayed.
    private fun queuedMessage(queueId: String, gistExtras: String = ""): Message = Gson().fromJson(
        """{"messageId":"message-$queueId","queueId":"$queueId","properties":{"gist":{"routeRuleAndroid":"^never$"$gistExtras}}}""",
        Message::class.java
    )

    private fun fetch(messages: List<Message>) {
        val response: Response<QueueMessagesResponse> = mockk(relaxed = true) {
            every { code() } returns 200
            every { headers() } returns Headers.headersOf()
            every { isSuccessful() } returns true
            every { body() } returns QueueMessagesResponse(inAppMessages = messages)
        }
        coEvery { mockQueueService.fetchMessagesForUser(any(), any()) } returns response
        queue.fetchUserMessages()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
    }

    private fun queuedIds(): List<String?> = manager.getCurrentState().messagesInQueue.map { it.queueId }

    @Test
    fun fetch_givenFullScreenKey_expectMessageQueuedLikeAnyOther() {
        fetch(listOf(queuedMessage("valid"), queuedMessage("full-screen", ""","position":"center","fullScreen":true""")))

        queuedIds().sortedBy { it } shouldBeEqualTo listOf("full-screen", "valid")
    }

    @Test
    fun fetch_givenUnknownPosition_expectNoCrashButWholeResponseDropped() {
        fetch(listOf(queuedMessage("valid"), queuedMessage("unknown-position", ""","position":"fullscreen"""")))

        queuedIds() shouldBeEqualTo emptyList()
        verify { mockLogger.debug(match { it.startsWith("Error fetching messages") }, any()) }
    }
}
