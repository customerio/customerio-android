package io.customer.messaginginapp

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.commontest.util.DispatchersProviderStub
import io.customer.commontest.util.ScopeProviderStub
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.gist.data.AnonymousMessageManager
import io.customer.messaginginapp.gist.data.listeners.GistQueue
import io.customer.messaginginapp.gist.data.listeners.GistQueueService
import io.customer.messaginginapp.gist.data.listeners.Queue
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.response.InboxMessageResponse
import io.customer.messaginginapp.gist.data.model.response.QueueMessagesResponse
import io.customer.messaginginapp.gist.presentation.GistModalActivity
import io.customer.messaginginapp.gist.presentation.PollingLifecycleManager
import io.customer.messaginginapp.gist.presentation.SseLifecycleManager
import io.customer.messaginginapp.gist.presentation.engine.EngineWebView
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.ModalMessageState
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.messaginginapp.testutils.core.foregroundedProcessConfig
import io.customer.messaginginapp.testutils.extension.createInAppMessage
import io.customer.messaginginapp.testutils.extension.pageRuleEquals
import io.customer.messaginginapp.type.InAppEventListener
import io.customer.messaginginapp.type.InAppMessageError
import io.customer.messaginginapp.type.InAppMessageErrorReason
import io.customer.messaginginapp.type.ModalPresentation
import io.customer.sdk.communication.Event
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeFalse
import org.amshove.kluent.shouldBeNull
import org.amshove.kluent.shouldBeTrue
import org.amshove.kluent.shouldNotBeNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
class MessageDisplayPauseTest : IntegrationTest() {
    private val listener = mockk<InAppEventListener>(relaxed = true)
    private val queue = mockk<GistQueue>(relaxed = true)
    private val anonymous = mockk<AnonymousMessageManager>(relaxed = true)
    private val polling = mockk<PollingLifecycleManager>(relaxed = true)
    private val manager get() = SDKComponent.inAppMessagingManager
    private val state get() = manager.getCurrentState()
    private val popup = createInAppMessage(queueId = "popup")

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfig + foregroundedProcessConfig() + testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(ScopeProviderStub.Unconfined())
                        overrideDependency<DispatchersProvider>(DispatchersProviderStub())
                        overrideDependency<GistQueue>(queue)
                        overrideDependency<AnonymousMessageManager>(anonymous)
                        overrideDependency<PollingLifecycleManager>(polling)
                        overrideDependency<SseLifecycleManager>(mockk(relaxed = true))
                    }
                }
            }
        )
    }

    private fun module(paused: Boolean = false, presentation: ModalPresentation = ModalPresentation.ACTIVITY) =
        ModuleMessagingInApp(
            MessagingInAppModuleConfig.Builder("site")
                .setEventListener(listener)
                .setMessageDisplayPaused(paused)
                .setModalPresentation(presentation)
                .build()
        ).attachToSDKComponent()

    private fun nextActivity() = Robolectric.buildActivity(
        GistModalActivity::class.java,
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).nextStartedActivity.shouldNotBeNull()
    )

    private fun View.engine() = findViewById<ViewGroup>(R.id.gistView).getChildAt(0) as EngineWebView

    @Test
    fun initialize_givenStartPaused_expectFirstFetchUpdatesInlineAndInboxOnly() = runTest {
        val module = module(paused = true)
        val inline = createInAppMessage(queueId = "inline", elementId = "banner")
        val inbox = InboxMessageResponse(queueId = "inbox", sentAt = Date(0))
        val service = mockk<GistQueueService>()
        coEvery { service.fetchMessagesForUser(any(), any()) } returns Response.success(
            QueueMessagesResponse(listOf(popup, inline), listOf(inbox))
        )
        every { polling.fetchInAppMessages() } answers { Queue(service).fetchUserMessages() }
        SDKComponent.eventBus.publish(Event.UserChangedEvent("user", "anonymous"))

        module.initialize()

        module.observeInlineMessageAvailability("banner").first().shouldBeTrue()
        module.inbox().getMessages().single().queueId shouldBeEqualTo "inbox"
        manager.dispatch(InAppMessagingAction.DisplayMessage(inline))
        verify { listener.messageShown(match { it.messageId == inline.messageId }) }
        state.modalMessageState shouldBeEqualTo ModalMessageState.Initial
        module.resumeMessageDisplay()
        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(popup)
    }

    @Test
    fun initialize_givenSecondModuleBeforeFirstFetch_expectStartPausedPreserved() {
        module(paused = true).initialize()
        val replacement = module()
        replacement.initialize()

        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(popup)))

        verify(exactly = 0) { applicationMock.startActivity(any<Intent>()) }
        replacement.resumeMessageDisplay()
        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(popup)
    }

    @Test
    fun resumeMessageDisplay_givenEarlyCallFromWorker_expectFirstFetchCanDisplay() = runTest {
        val module = module(paused = true)
        module.initialize()
        withContext(Dispatchers.Default) { module.resumeMessageDisplay() }
        SDKComponent.eventBus.publish(Event.UserChangedEvent("user", "anonymous"))

        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(popup)))

        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(popup)
    }

    @Test
    fun resumeMessageDisplay_givenScreenChangedDuringPause_expectHighestPriorityMatchOnce() {
        val module = module()
        module.initialize()
        module.pauseMessageDisplay()
        module.pauseMessageDisplay()
        val home = createInAppMessage(queueId = "home", priority = 1, pageRule = pageRuleEquals("home"))
        val cart = createInAppMessage(queueId = "cart", priority = 2, pageRule = pageRuleEquals("cart"))
        val fallback = createInAppMessage(queueId = "fallback", priority = 3)
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(fallback, home, cart), isSseSnapshot = true))
        SDKComponent.eventBus.publish(Event.ScreenViewedEvent("cart"))
        verify(exactly = 0) { applicationMock.startActivity(any<Intent>()) }

        module.resumeMessageDisplay()
        module.resumeMessageDisplay()

        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(cart)
        verify(exactly = 1) { applicationMock.startActivity(any<Intent>()) }
    }

    @Test
    fun pauseMessageDisplay_givenSignOutAndSignIn_expectPausePersists() {
        val module = module()
        module.initialize()
        SDKComponent.eventBus.publish(Event.UserChangedEvent("first", "anonymous"))
        module.pauseMessageDisplay()
        SDKComponent.eventBus.publish(Event.ResetEvent)
        SDKComponent.eventBus.publish(Event.UserChangedEvent("second", "anonymous"))
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(popup)))

        verify(exactly = 0) { applicationMock.startActivity(any<Intent>()) }
        module.resumeMessageDisplay()
        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(popup)
    }

    private fun verifyPopupCloses(whileOpen: Boolean = false, userChange: () -> Unit) {
        module().initialize()
        val home = createInAppMessage(queueId = "home", pageRule = pageRuleEquals("home"))
        SDKComponent.eventBus.publish(Event.UserChangedEvent("first", "anonymous"))
        SDKComponent.eventBus.publish(Event.ScreenViewedEvent("home"))
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(home)))
        val activity = nextActivity().setup()
        val engine = activity.get().window.decorView.engine()

        if (whileOpen) engine.routeLoaded("home")
        activity.get().findViewById<View>(R.id.modalGistViewLayout).visibility shouldBeEqualTo if (whileOpen) View.VISIBLE else View.GONE

        // Off the main thread, so the popup finishes loading before its activity can react
        runBlocking(Dispatchers.Default) {
            userChange()
            if (!whileOpen) engine.routeLoaded("home")
        }
        ShadowLooper.idleMainLooper()

        activity.get().isFinishing.shouldBeTrue()
        verify(exactly = if (whileOpen) 1 else 0) {
            listener.messageShown(any())
            queue.logView(any())
        }
        SDKComponent.eventBus.publish(Event.UserChangedEvent("second", "anonymous"))
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(popup)))
        activity.pause().stop().destroy()
        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(popup)
    }

    @Test
    fun signOut_givenLoadingPopup_expectItNeverShowsAndNextUsersPopupLoads() = verifyPopupCloses {
        SDKComponent.eventBus.publish(Event.ResetEvent)
    }

    @Test
    fun signOut_givenScreenChangeJustDroppedLoadingPopup_expectItNeverShows() = verifyPopupCloses {
        SDKComponent.eventBus.publish(Event.ScreenViewedEvent("login"))
        SDKComponent.eventBus.publish(Event.ResetEvent)
    }

    @Test
    fun userSwitch_givenOpenPopup_expectItClosesWithoutDismissedEvent() {
        verifyPopupCloses(whileOpen = true) {
            SDKComponent.eventBus.publish(Event.UserChangedEvent("second", "anonymous"))
        }
        verify(exactly = 0) { listener.messageDismissed(any()) }
    }

    @Test
    fun pauseMessageDisplay_givenWaitingForActivityResume_expectPopupHeldUntilDisplayResumes() {
        val module = module()
        val host = mockk<Activity>(relaxed = true)
        val callbacks = SDKComponent.activityLifecycleCallbacks
        callbacks.onActivityPaused(host)
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(popup)))

        module.pauseMessageDisplay()
        callbacks.onActivityResumed(host)

        verify(exactly = 0) { applicationMock.startActivity(any<Intent>()) }
        module.resumeMessageDisplay()
        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(popup)
    }

    @Test
    fun pauseMessageDisplay_givenVisiblePopup_expectPageRuleStillClosesItWithoutShowingNext() {
        val module = module()
        val home = createInAppMessage(queueId = "home", pageRule = pageRuleEquals("home"))
        manager.dispatch(InAppMessagingAction.SetPageRoute("home"))
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(home, popup)))
        manager.dispatch(InAppMessagingAction.DisplayMessage(home))

        module.pauseMessageDisplay()
        state.modalMessageState shouldBeEqualTo ModalMessageState.Displayed(home)
        manager.dispatch(InAppMessagingAction.SetPageRoute("away"))

        state.modalMessageState shouldBeEqualTo ModalMessageState.Dismissed(home)
        verify(exactly = 1) { listener.messageDismissed(any()) }
    }

    private fun startAnonymousLoad(): Message {
        val frequency = mapOf("count" to 1, "delay" to 0)
        val message = Message("popup", queueId = "queued", properties = mapOf("gist" to mapOf("broadcast" to mapOf("frequency" to frequency))))
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(message)))
        return message
    }

    private fun verifySilentCancellation(message: Message) {
        state.messagesInQueue.single() shouldBeEqualTo message
        state.shownMessageQueueIds.isEmpty().shouldBeTrue()
        verify { listener wasNot Called }
        verify(exactly = 0) {
            queue.logView(any())
            anonymous.markAnonymousAsSeen(any())
            anonymous.markAnonymousAsDismissed(any())
        }
    }

    @Test
    fun resumeMessageDisplay_givenCancelledActivityLoadsBeforeMainThreadCleanup_expectRetryWaitsForItsOwnRoute() {
        val module = module()
        val message = startAnonymousLoad()
        val cancelled = nextActivity().setup()
        val engine = cancelled.get().window.decorView.engine()

        runBlocking(Dispatchers.Default) {
            module.pauseMessageDisplay()
            module.resumeMessageDisplay()
            engine.routeLoaded("home")
        }

        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(message)
        verifySilentCancellation(message)
        cancelled.pause().stop().destroy()
        val retry = nextActivity().setup()
        retry.get().window.decorView.engine().routeLoaded("home")
        verify(exactly = 1) { listener.messageShown(any()) }
        verify(exactly = 1) { queue.logView(any()) }
        retry.pause().stop().destroy()
    }

    @Test
    fun resumeMessageDisplay_givenScreenChangedBeforeLateRoute_expectNoPopupUntilReturning() {
        val module = module()
        module.initialize()
        val home = createInAppMessage(queueId = "home", pageRule = pageRuleEquals("home"))
        SDKComponent.eventBus.publish(Event.ScreenViewedEvent("home"))
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(home)))
        val cancelled = nextActivity().setup()
        val engine = cancelled.get().window.decorView.engine()

        runBlocking(Dispatchers.Default) {
            module.pauseMessageDisplay()
            SDKComponent.eventBus.publish(Event.ScreenViewedEvent("away"))
            module.resumeMessageDisplay()
            engine.routeLoaded("home")
        }

        state.modalMessageState shouldBeEqualTo ModalMessageState.Initial
        verifySilentCancellation(home)
        SDKComponent.eventBus.publish(Event.ScreenViewedEvent("home"))
        state.modalMessageState shouldBeEqualTo ModalMessageState.Loading(home)
        cancelled.pause().stop().destroy()
    }

    @Test
    fun resumeMessageDisplay_givenLateFailureAndDestroy_expectRetryStaysVisible() {
        val module = module()
        val message = startAnonymousLoad()
        val cancelled = nextActivity().setup()
        cancelled.get().isFinishing.shouldBeFalse()

        val engine = cancelled.get().window.decorView.engine()
        runBlocking(Dispatchers.Default) {
            module.pauseMessageDisplay()
            module.resumeMessageDisplay()
            engine.error(InAppMessageError(InAppMessageErrorReason.TIMEOUT))
        }
        ShadowLooper.idleMainLooper()
        cancelled.get().isFinishing.shouldBeTrue()
        verifySilentCancellation(message)
        cancelled.pause().stop()
        val retry = nextActivity().setup()
        retry.get().window.decorView.engine().routeLoaded("home")
        retry.get().findViewById<View>(R.id.modalGistViewLayout).visibility shouldBeEqualTo View.VISIBLE

        cancelled.destroy()

        verify(exactly = 1) { listener.messageShown(any()) }
        verify(exactly = 0) {
            listener.messageDismissed(any())
            anonymous.markAnonymousAsDismissed(any())
        }
        retry.pause().stop().destroy()
    }

    @Test
    fun resumeMessageDisplay_givenPauseAndResumeBeforeActivityStarts_expectOnlyRetryLoads() {
        val module = module()
        val message = startAnonymousLoad()
        val first = nextActivity()
        module.pauseMessageDisplay()
        module.resumeMessageDisplay()
        val second = nextActivity()
        module.pauseMessageDisplay()
        // A live snapshot can include the anonymous message saved before the pause.
        manager.dispatch(InAppMessagingAction.ProcessMessageQueue(listOf(message), isSseSnapshot = true))
        module.resumeMessageDisplay()

        for (cancelled in listOf(first, second)) {
            cancelled.create()
            cancelled.get().isFinishing.shouldBeTrue()
            cancelled.get().findViewById<View>(R.id.gistView).shouldBeNull()
            cancelled.destroy()
        }
        val retry = nextActivity().setup()
        retry.get().isFinishing.shouldBeFalse()
        retry.pause().stop().destroy()
    }

    @Test
    fun pauseMessageDisplay_givenHostWindowLoading_expectSilentReleaseAndRetry() {
        val module = module(presentation = ModalPresentation.HOST_WINDOW)
        module.initialize()
        val host = Robolectric.buildActivity(Activity::class.java).setup()
        module.seedHostActivity(host.get())
        val message = startAnonymousLoad()
        ShadowLooper.idleMainLooper()
        val dialog = ShadowDialog.getLatestDialog()
        dialog.isShowing.shouldBeTrue()

        val engine = dialog.window!!.decorView.engine()
        runBlocking(Dispatchers.Default) {
            module.pauseMessageDisplay()
            engine.routeLoaded("home")
            module.resumeMessageDisplay()
        }
        ShadowLooper.idleMainLooper()

        dialog.isShowing.shouldBeFalse()
        verifySilentCancellation(message)
        val retry = ShadowDialog.getLatestDialog()
        retry.window!!.decorView.engine().routeLoaded("home")
        ShadowLooper.idleMainLooper()
        module.pauseMessageDisplay()
        ShadowLooper.idleMainLooper()
        retry.isShowing.shouldBeTrue()
        retry.findViewById<View>(R.id.modalGistViewLayout).visibility shouldBeEqualTo View.VISIBLE
        module.dismissMessage()
        verify(exactly = 1) { listener.messageDismissed(any()) }

        host.pause().stop().destroy()
    }
}
