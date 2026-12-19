package io.customer.messaginginapp.ui.controller

import android.app.Activity
import android.content.ActivityNotFoundException
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.assertCalledNever
import io.customer.commontest.extensions.assertCalledOnce
import io.customer.commontest.extensions.random
import io.customer.messaginginapp.reservedactions.ReservedAction
import io.customer.messaginginapp.reservedactions.ReservedActionRouter
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.JUnitTest
import io.customer.messaginginapp.testutils.extension.createInAppMessage
import io.customer.messaginginapp.testutils.extension.setMessageAndRouteForTest
import io.customer.messaginginapp.ui.bridge.InAppHostViewDelegate
import io.customer.messaginginapp.ui.bridge.InAppMessageViewCallback
import io.customer.messaginginapp.ui.bridge.InAppPlatformDelegate
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.mockk.verifyOrder
import java.net.URI
import org.junit.jupiter.api.Test

/** The tap hub's handling of reserved `customerio://` actions. */
class ReservedActionTapTest : JUnitTest() {
    private val inAppMessagingManager: InAppMessagingManager = mockk(relaxed = true)
    private val platformDelegate: InAppPlatformDelegate = mockk(relaxed = true)
    private val viewDelegate: InAppHostViewDelegate = mockk(relaxed = true)
    private val router: ReservedActionRouter = mockk(relaxed = true)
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
        every { platformDelegate.parseJavaURI(any()) } answers { URI(firstArg<String>()) }
        every { viewDelegate.findActivity() } returns hostActivity
        // The main thread, run at once unless a test captures it
        every { viewDelegate.post(any()) } answers { firstArg<() -> Unit>().invoke() }
        controller = object : InAppMessageViewController<InAppMessageViewCallback>(
            type = "Test",
            platformDelegate = platformDelegate,
            viewDelegate = viewDelegate
        ) {}
    }

    @Test
    fun tap_givenRequestPushPermission_expectTapDispatchedThenActionRunThenDismissed() {
        val message = createInAppMessage()
        val route = String.random
        controller.setMessageAndRouteForTest(message = message, route = route)

        controller.tap(name = "Allow", action = "customerio://request-push-permission", system = true)

        verifyOrder {
            inAppMessagingManager.dispatch(
                InAppMessagingAction.EngineAction.Tap(message = message, route = route, name = "Allow", action = "customerio://request-push-permission")
            )
            router.run(ReservedAction.RequestPushPermission, message, hostActivity)
            inAppMessagingManager.dispatch(InAppMessagingAction.DismissMessage(message = message, shouldLog = true, viaCloseAction = true))
        }
        assertCalledNever { platformDelegate.openUrl(any(), any()) }
    }

    @Test
    fun tap_givenActionFailsOnMainThread_expectNoCrash() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)
        val posted = slot<() -> Unit>()
        every { viewDelegate.post(capture(posted)) } just Runs
        // For example, the prompt's activity was stripped from the merged manifest
        every { router.run(any(), any(), any()) } throws ActivityNotFoundException("No Activity found")

        controller.tap(name = "Allow", action = "customerio://request-push-permission", system = true)
        // The posted block runs outside tap()'s catch-all; it must not throw on the main thread
        posted.captured.invoke()

        assertCalledNever { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.DismissMessage }) }
    }

    @Test
    fun tap_givenReservedAction_expectActionAndDismissRunOnMainThreadInOrder() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)
        val mainThread = slot<() -> Unit>()
        every { viewDelegate.post(capture(mainThread)) } just Runs

        controller.tap(name = "Allow", action = "customerio://request-push-permission", system = true)

        // Nothing runs on the bridge thread beyond the tap metric
        assertCalledNever { router.run(any(), any(), any()) }
        assertCalledNever { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.DismissMessage }) }

        mainThread.captured.invoke()

        verifyOrder {
            router.run(ReservedAction.RequestPushPermission, message, hostActivity)
            inAppMessagingManager.dispatch(InAppMessagingAction.DismissMessage(message = message, shouldLog = true, viaCloseAction = true))
        }
    }

    @Test
    fun tap_givenSettingsUrlWrappedInLoadPage_expectSettingsActionAndNoUrlOpened() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)

        controller.tap(name = "Settings", action = "gist://loadPage?url=customerio://open-notification-settings", system = false)

        assertCalledOnce { router.run(ReservedAction.OpenNotificationSettings, message, hostActivity) }
        assertCalledNever { platformDelegate.openUrl(any(), any()) }
        assertCalledOnce { inAppMessagingManager.dispatch(InAppMessagingAction.DismissMessage(message = message, shouldLog = true, viaCloseAction = true)) }
    }

    @Test
    fun tap_givenRepeatReservedTapInSameDisplay_expectOnlyFirstRunTrackedAndDismissed() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)

        controller.tap(name = "Allow", action = "customerio://request-push-permission", system = true)
        controller.tap(name = "Settings", action = "customerio://open-notification-settings", system = true)
        controller.tap(name = "Allow", action = "customerio://request-push-permission", system = true)

        assertCalledOnce { router.run(any(), any(), any()) }
        // Repeats record no click and send no second dismiss
        assertCalledOnce { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.EngineAction.Tap }) }
        assertCalledOnce { inAppMessagingManager.dispatch(match { it is InAppMessagingAction.DismissMessage }) }
    }

    @Test
    fun tap_givenReservedTapAfterMessageReloaded_expectRunAgain() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)
        controller.tap(name = "Allow", action = "customerio://request-push-permission", system = true)

        controller.loadMessage(message)
        controller.currentRoute = String.random
        controller.tap(name = "Allow", action = "customerio://request-push-permission", system = true)

        verify(exactly = 2) { router.run(ReservedAction.RequestPushPermission, message, hostActivity) }
    }

    @Test
    fun tap_givenNormalButtonsAfterReservedTap_expectStillHandled() {
        val message = createInAppMessage()
        controller.setMessageAndRouteForTest(message = message, route = String.random)
        controller.tap(name = "Allow", action = "customerio://request-push-permission", system = true)

        controller.tap(name = "Link", action = "https://customer.io", system = true)

        assertCalledOnce { platformDelegate.openUrl("https://customer.io", true) }
    }

    @Test
    fun tap_givenOtherActions_expectRouterNotUsed() {
        controller.setMessageAndRouteForTest(message = createInAppMessage(), route = String.random)

        controller.tap(name = String.random, action = "https://customer.io", system = true)
        controller.tap(name = String.random, action = "gist://close", system = false)
        controller.tap(name = String.random, action = "customerio://unknown-action", system = false)

        assertCalledNever { router.run(any(), any(), any()) }
        assertCalledOnce { platformDelegate.openUrl("https://customer.io", true) }
    }
}
