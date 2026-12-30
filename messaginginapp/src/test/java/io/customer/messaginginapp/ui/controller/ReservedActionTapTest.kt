package io.customer.messaginginapp.ui.controller

import android.app.Activity
import android.content.ActivityNotFoundException
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.assertCalledNever
import io.customer.commontest.extensions.assertCalledOnce
import io.customer.commontest.extensions.random
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.reservedactions.ReservedAction
import io.customer.messaginginapp.reservedactions.ReservedActionRouter
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.JUnitTest
import io.customer.messaginginapp.testutils.extension.createInAppMessage
import io.customer.messaginginapp.testutils.extension.setMessageAndRouteForTest
import io.customer.messaginginapp.type.InlineMessageActionListener
import io.customer.messaginginapp.ui.bridge.InAppHostViewDelegate
import io.customer.messaginginapp.ui.bridge.InAppMessageViewCallback
import io.customer.messaginginapp.ui.bridge.InAppPlatformDelegate
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.Logger
import io.mockk.Runs as MockRuns
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import java.net.URI
import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

/** The tap hub's handling of reserved `customerio://` actions. */
class ReservedActionTapTest : JUnitTest() {
    private val inAppMessagingManager: InAppMessagingManager = mockk(relaxed = true)
    private val platformDelegate: InAppPlatformDelegate = mockk(relaxed = true)
    private val viewDelegate: InAppHostViewDelegate = mockk(relaxed = true)
    private val router: ReservedActionRouter = mockk()

    /** What the work prepared by [router] ran. The router knows two made-up actions, apart from any real one. */
    private val runs: Runs = mockk(relaxed = true)
    private val firstAction = ReservedAction("first-action")
    private val secondAction = ReservedAction("second-action")
    private var identifiedUser = "user-1"
    private val preparedFor = mutableListOf<String>()
    private val hostActivity: Activity = mockk(relaxed = true)
    private lateinit var controller: InAppMessageViewController<InAppMessageViewCallback>

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency(inAppMessagingManager)
                        overrideDependency(router)
                    }
                }
            }
        )
        every { router.prepare(any(), any()) } answers {
            val action = firstArg<ReservedAction>()
            val message = secondArg<Message>()
            if (action.host != firstAction.host && action.host != secondAction.host) {
                null
            } else {
                preparedFor += identifiedUser
                val work: (Activity?) -> Unit = { activity -> runs.run(action, message, activity) }
                work
            }
        }
        every { platformDelegate.parseJavaURI(any()) } answers { URI(firstArg<String>()) }
        every { viewDelegate.findActivity() } returns hostActivity
        // The main thread, run at once unless a test captures it
        every { viewDelegate.post(any()) } answers { firstArg<() -> Unit>().invoke() }
        controller = createController()
    }

    private fun createController(): InAppMessageViewController<InAppMessageViewCallback> =
        object : InAppMessageViewController<InAppMessageViewCallback>(
            type = "Test",
            platformDelegate = platformDelegate,
            viewDelegate = viewDelegate
        ) {}

    @Test
    fun tap_givenReservedLink_expectTapDispatchedThenActionRunThenDismissed() {
        val message = createInAppMessage()
        val route = String.random
        controller.setMessageAndRouteForTest(message = message, route = route)

        controller.tap(name = "Allow", action = "customerio://first-action", system = true)

        verifyOrder {
            inAppMessagingManager.dispatch(
                InAppMessagingAction.EngineAction.Tap(message = message, route = route, name = "Allow", action = "customerio://first-action")
            )
            runs.run(firstAction, message, hostActivity)
            inAppMessagingManager.dispatch(InAppMessagingAction.DismissMessage(message = message, shouldLog = true, viaCloseAction = true))
        }
        assertCalledNever { platformDelegate.openUrl(any(), any()) }
    }

    @Test
    fun tap_givenActionFailsOnMainThread_expectNoCrash() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)
        val posted = slot<() -> Unit>()
        every { viewDelegate.post(capture(posted)) } just MockRuns
        // For example, the prompt's activity was stripped from the merged manifest
        every { runs.run(any(), any(), any()) } throws ActivityNotFoundException("No Activity found")

        controller.tap(name = "Allow", action = "customerio://first-action", system = true)
        // The posted block runs outside tap()'s catch-all; it must not throw on the main thread
        posted.captured.invoke()

        assertCalledNever { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.DismissMessage }) }
    }

    @Test
    fun tap_givenReservedAction_expectActionAndDismissRunOnMainThreadInOrder() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)
        val mainThread = slot<() -> Unit>()
        every { viewDelegate.post(capture(mainThread)) } just MockRuns

        controller.tap(name = "Allow", action = "customerio://first-action", system = true)

        // Nothing runs on the bridge thread beyond the tap metric
        assertCalledNever { runs.run(any(), any(), any()) }
        assertCalledNever { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.DismissMessage }) }

        mainThread.captured.invoke()

        verifyOrder {
            runs.run(firstAction, message, hostActivity)
            inAppMessagingManager.dispatch(InAppMessagingAction.DismissMessage(message = message, shouldLog = true, viaCloseAction = true))
        }
    }

    @Test
    fun tap_givenLinkWrappedInLoadPage_expectActionRunAndNoUrlOpened() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)

        controller.tap(name = "Settings", action = "gist://loadPage?url=customerio://second-action", system = false)

        assertCalledOnce { runs.run(secondAction, message, hostActivity) }
        assertCalledNever { platformDelegate.openUrl(any(), any()) }
        assertCalledOnce { inAppMessagingManager.dispatch(InAppMessagingAction.DismissMessage(message = message, shouldLog = true, viaCloseAction = true)) }
    }

    @Test
    fun tap_givenRepeatReservedTapInSameDisplay_expectOnlyFirstRunTrackedAndDismissed() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)

        controller.tap(name = "Allow", action = "customerio://first-action", system = true)
        controller.tap(name = "Settings", action = "customerio://second-action", system = true)
        controller.tap(name = "Allow", action = "customerio://first-action", system = true)

        assertCalledOnce { runs.run(any(), any(), any()) }
        // Repeats record no click and send no second dismiss
        assertCalledOnce { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.EngineAction.Tap }) }
        assertCalledOnce { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.DismissMessage }) }
    }

    @Test
    fun tap_givenReservedTapAfterMessageReloaded_expectRunAgain() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)
        controller.tap(name = "Allow", action = "customerio://first-action", system = true)

        controller.loadMessage(message)
        controller.currentRoute = String.random
        controller.tap(name = "Allow", action = "customerio://first-action", system = true)

        verify(exactly = 2) { runs.run(firstAction, message, hostActivity) }
    }

    @Test
    fun tap_givenNormalButtonsAfterReservedTap_expectStillHandled() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)
        controller.tap(name = "Allow", action = "customerio://first-action", system = true)

        controller.tap(name = "Link", action = "https://customer.io", system = true)

        assertCalledOnce { platformDelegate.openUrl("https://customer.io", true) }
    }

    @Test
    fun tap_givenOtherActions_expectRouterNotUsed() {
        controller.setMessageAndRouteForTest(message = createInAppMessage(), route = String.random)

        controller.tap(name = String.random, action = "https://customer.io", system = true)
        controller.tap(name = String.random, action = "gist://close", system = false)
        controller.tap(name = String.random, action = "customerio://unknown-action", system = false)

        assertCalledNever { runs.run(any(), any(), any()) }
        assertCalledOnce { platformDelegate.openUrl("https://customer.io", true) }
    }

    // The host's listeners hear about the tap when it is dispatched, and could identify another profile
    @Test
    fun tap_givenHostListenerSwitchesProfile_expectActionPreparedForTheTappingProfile() {
        controller.setMessageAndRouteForTest(message = createInAppMessage(), route = String.random)
        every { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.EngineAction.Tap }) } answers {
            identifiedUser = "user-2"
            mockk(relaxed = true)
        }

        controller.tap(name = "Save", action = "customerio://first-action", system = false)

        preparedFor shouldBeEqualTo listOf("user-1")
    }

    @Test
    fun tap_givenInlineMessage_expectListenerToldThenActionRunThenDismissed() {
        val inline = InlineInAppMessageViewController(platformDelegate = platformDelegate, viewDelegate = viewDelegate)
        val listener: InlineMessageActionListener = mockk(relaxed = true)
        inline.actionListener = listener
        val message = createInAppMessage()
        inline.setMessageAndRouteForTest(message = message, route = String.random)
        val action = "gist://loadPage?url=customerio://first-action"

        inline.tap(name = "Save", action = action, system = false)

        verifyOrder {
            listener.onActionClick(any(), action, "Save")
            runs.run(firstAction, message, hostActivity)
            inAppMessagingManager.dispatch(InAppMessagingAction.DismissMessage(message = message, shouldLog = true, viaCloseAction = true))
        }
        assertCalledOnce { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.EngineAction.Tap }) }
        assertCalledNever { platformDelegate.openUrl(any(), any()) }
    }

    @Test
    fun tap_givenLinkWithValue_expectValueNotLogged() {
        val logger: Logger = mockk(relaxed = true)
        val messages = mutableListOf<String>()
        every { logger.debug(capture(messages), any()) } returns Unit
        SDKComponent.overrideDependency<Logger>(logger)
        val loggingController = createController()
        loggingController.actionListener = mockk(relaxed = true)
        loggingController.setMessageAndRouteForTest(message = createInAppMessage(), route = String.random)
        val action = "gist://loadPage?url=customerio://first-action?name=plan%26value=secret-value"

        loggingController.tap(name = action, action = action, system = false)

        messages.any { it.contains("first-action(plan)") } shouldBe true
        messages.none { it.contains("secret-value") } shouldBe true
    }

    // The store logs every action it gets
    @Test
    fun tapActionToString_givenLinkWithValue_expectNoValue() {
        val action = "gist://loadPage?url=customerio://first-action?name=plan%26value=secret-value"
        val tap = InAppMessagingAction.EngineAction.Tap(message = createInAppMessage(), route = "route", name = action, action = action)

        tap.toString().contains("secret-value") shouldBe false
        tap.toString().contains("first-action(plan)") shouldBe true
    }

    @Test
    fun prepare_givenNoActionsYet_expectEveryLinkLeftToNormalHandling() {
        ReservedActionRouter().prepare(firstAction, createInAppMessage()) shouldBe null
    }

    internal interface Runs {
        fun run(action: ReservedAction, message: Message, activity: Activity?)
    }
}
