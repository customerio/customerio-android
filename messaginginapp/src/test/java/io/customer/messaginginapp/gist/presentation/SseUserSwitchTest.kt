package io.customer.messaginginapp.gist.presentation

import androidx.lifecycle.Lifecycle
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.util.ScopeProviderStub
import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.AnonymousMessageManager
import io.customer.messaginginapp.gist.data.listeners.GistQueue
import io.customer.messaginginapp.gist.data.sse.HeartbeatTimeoutEvent
import io.customer.messaginginapp.gist.data.sse.HeartbeatTimer
import io.customer.messaginginapp.gist.data.sse.InAppSseLogger
import io.customer.messaginginapp.gist.data.sse.RetryDecision
import io.customer.messaginginapp.gist.data.sse.SseConnectionManager
import io.customer.messaginginapp.gist.data.sse.SseEvent
import io.customer.messaginginapp.gist.data.sse.SseRetryHelper
import io.customer.messaginginapp.gist.data.sse.SseService
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.store.InAppPreferenceStore
import io.customer.messaginginapp.testutils.core.JUnitTest
import io.customer.messaginginapp.testutils.core.processLifecycleOwnerIn
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.MainThreadPoster
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

/**
 * Identifying user B while user A is identified (no clearIdentify in between), on the real store,
 * lifecycle manager and connection manager: A's stream must close and the next one must carry B.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SseUserSwitchTest : JUnitTest() {

    private val sseService = mockk<SseService>(relaxed = true)
    private val connectedTokens = mutableListOf<String>()
    private val events = mutableListOf<String>()

    private lateinit var scope: TestScope
    private lateinit var manager: InAppMessagingManager
    private lateinit var gistSdk: GistSdk

    private fun setUp(scopes: ScopeProviderStub) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(scopes)
                        overrideDependency(mockk<InAppPreferenceStore>(relaxed = true))
                        overrideDependency(mockk<PollingLifecycleManager>(relaxed = true))
                    }
                }
            }
        )
        scope = scopes.inAppLifecycleScope
        manager = InAppMessagingManager()
        SDKComponent.overrideDependency(manager)

        every { sseService.connectSse(any(), any(), any()) } answers {
            connectedTokens.add(secondArg())
            events.add("connect:${secondArg<String>()}")
            flow<SseEvent> { awaitCancellation() }
        }
        every { sseService.disconnect() } answers { events.add("disconnect") }

        val connectionManager = SseConnectionManager(
            sseLogger = mockk<InAppSseLogger>(relaxed = true),
            sseService = sseService,
            sseDataParser = mockk(relaxed = true),
            anonymousMessageManager = mockk<AnonymousMessageManager>(relaxed = true),
            inAppMessagingManager = manager,
            heartbeatTimer = mockk<HeartbeatTimer>(relaxed = true) {
                every { timeoutFlow } returns MutableStateFlow<HeartbeatTimeoutEvent?>(null).asStateFlow()
            },
            retryHelper = mockk<SseRetryHelper>(relaxed = true) {
                every { retryDecisionFlow } returns MutableStateFlow<RetryDecision?>(null).asStateFlow()
            },
            scope = scope
        )
        val lifecycleManager = SseLifecycleManager(
            inAppMessagingManager = manager,
            processLifecycleOwner = processLifecycleOwnerIn(Lifecycle.State.STARTED),
            sseConnectionManager = connectionManager,
            sseLogger = mockk<InAppSseLogger>(relaxed = true),
            gistQueue = mockk<GistQueue>(relaxed = true),
            mainThreadPoster = object : MainThreadPoster {
                override fun post(block: () -> Unit) = block()
            }
        )
        SDKComponent.overrideDependency(lifecycleManager)

        manager.dispatch(InAppMessagingAction.Initialize(siteId = "site", dataCenter = "us", environment = GistEnvironment.PROD))
        gistSdk = GistSdk(siteId = "site", dataCenter = "us")
    }

    override fun setup(testConfig: TestConfig) {
        // Each test picks its dispatcher in setUp(scopes)
    }

    private fun identifyAThenB() {
        gistSdk.setUserId("user-a")
        // The queue fetch after identify returns X-CIO-Use-SSE: true
        manager.dispatch(InAppMessagingAction.SetSseEnabled(true))
        scope.advanceUntilIdle()
        connectedTokens shouldBeEqualTo listOf("user-a")
        events.clear()

        gistSdk.setUserId("user-b")
        scope.advanceUntilIdle()
        manager.dispatch(InAppMessagingAction.SetSseEnabled(true))
        scope.advanceUntilIdle()
    }

    // Collectors that run behind the store, as on Dispatchers.Default, only see the final state.
    @Test
    fun setUserId_givenSwitchFromIdentifiedUserWithLaggingCollectors_expectStreamReopenedForNewUser() {
        setUp(ScopeProviderStub.Standard())

        identifyAThenB()

        connectedTokens shouldBeEqualTo listOf("user-a", "user-b")
        events shouldBeEqualTo listOf("disconnect", "connect:user-b")
    }

    // Collectors that run inline see every intermediate state.
    @Test
    fun setUserId_givenSwitchFromIdentifiedUserWithInlineCollectors_expectStreamReopenedForNewUser() {
        setUp(ScopeProviderStub.Unconfined())

        identifyAThenB()

        connectedTokens shouldBeEqualTo listOf("user-a", "user-b")
        events shouldBeEqualTo listOf("disconnect", "connect:user-b")
    }

    // The SSE header can come back before the lagging collectors run: the flag reads true -> true.
    @Test
    fun setUserId_givenSseFlagRestoredBeforeCollectorsRun_expectStreamReopenedForNewUser() {
        setUp(ScopeProviderStub.Standard())
        gistSdk.setUserId("user-a")
        manager.dispatch(InAppMessagingAction.SetSseEnabled(true))
        scope.advanceUntilIdle()
        events.clear()

        gistSdk.setUserId("user-b")
        manager.dispatch(InAppMessagingAction.SetSseEnabled(true))
        scope.advanceUntilIdle()

        connectedTokens shouldBeEqualTo listOf("user-a", "user-b")
        events shouldBeEqualTo listOf("disconnect", "connect:user-b")
    }
}
