package io.customer.messaginginapp.gist.presentation

import android.content.Intent
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.google.gson.Gson
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.extensions.assertCalledOnce
import io.customer.commontest.extensions.attachToSDKComponent
import io.customer.commontest.extensions.flushCoroutines
import io.customer.commontest.extensions.postOnUiThread
import io.customer.commontest.util.DispatchersProviderStub
import io.customer.commontest.util.ScopeProviderStub
import io.customer.messaginginapp.MessagingInAppModuleConfig
import io.customer.messaginginapp.ModuleMessagingInApp
import io.customer.messaginginapp.R
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.listeners.GistQueue
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.MessagePosition
import io.customer.messaginginapp.gist.utilities.ModalMessageExtras
import io.customer.messaginginapp.gist.utilities.ModalMessageParser
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.state.MessageBuilderMock
import io.customer.messaginginapp.state.ModalMessageState
import io.customer.messaginginapp.testutils.core.IntegrationTest
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.DispatchersProvider
import io.customer.sdk.core.util.Logger
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.delay
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeFalse
import org.amshove.kluent.shouldBeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController

@RunWith(RobolectricTestRunner::class)
class GistModalActivityTest : IntegrationTest() {
    private val mockLogger = mockk<Logger>(relaxed = true)
    private val mockMessageParser = mockk<ModalMessageParser>(relaxed = true)
    private val dispatchersProviderStub = spyk(DispatchersProviderStub())
    private val scopeProviderStub = ScopeProviderStub.Standard()

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfigurationDefault {
                diGraph {
                    sdk {
                        overrideDependency<Logger>(mockLogger)
                        overrideDependency<ModalMessageParser>(mockMessageParser)
                        overrideDependency<DispatchersProvider>(dispatchersProviderStub)
                        overrideDependency<ScopeProvider>(scopeProviderStub)
                        overrideDependency<GistQueue>(mockk(relaxed = true))
                    }
                }
            }
        )
    }

    @Test
    fun onCreate_givenModuleMessagingInAppNotInitialized_expectActivityFinishesEarly() {
        // Create intent with valid message without initializing ModuleMessagingInApp
        val testMessage = createTestMessage()
        val intent = createActivityIntent(testMessage)

        // Launch activity - it should finish immediately due to module not being initialized
        val scenario = ActivityScenario.launch<GistModalActivity>(intent)

        // Now check that it is destroyed immediately
        scenario.state shouldBeEqualTo Lifecycle.State.DESTROYED
        // Verify correct error was logged
        assertCalledOnce {
            mockLogger.error(match { it.contains("ModuleMessagingInApp not initialized") })
        }
        scenario.close()
    }

    @Test
    fun onCreate_givenModuleMessagingInAppInitialized_expectActivityWorksNormally() {
        // Initialize ModuleMessagingInApp
        initializeModuleMessagingInApp()
        // Create intent with valid message with ModuleMessagingInApp initialized
        val testMessage = createTestMessage()
        val intent = createActivityIntent(testMessage)

        // Launch activity - it should work normally
        val scenario = ActivityScenario.launch<GistModalActivity>(intent)

        scenario.onActivity { activity ->
            // Activity should not be finishing immediately
            activity.isFinishing.shouldBeFalse()
            activity.isDestroyed.shouldBeFalse()
        }
        // Now check that it is resumed
        assert(scenario.state == Lifecycle.State.RESUMED)
        // Verify no error was logged
        verify(exactly = 0) { mockLogger.error(any()) }
        scenario.close()
    }

    @Test
    fun onCreate_givenNullMessageWithInitializedModule_expectActivityFinishes() {
        // Initialize ModuleMessagingInApp
        initializeModuleMessagingInApp()
        // Create intent without message (null message) with ModuleMessagingInApp initialized
        val intent = createActivityIntent(message = null)

        // Launch activity - it should finish normally due to null message
        val scenario = ActivityScenario.launch<GistModalActivity>(intent)

        // Wait for async parsing and activity lifecycle to complete before assertions
        postOnUiThread {
            // Now check that it is destroyed immediately
            scenario.state shouldBeEqualTo Lifecycle.State.DESTROYED
            // Verify correct error was logged
            assertCalledOnce {
                mockLogger.error(match { it.contains("Message is null") })
            }
            scenario.close()
        }
    }

    @Test
    fun onCreate_givenInvalidMessageWithInitializedModule_expectActivityFinishes() {
        // Initialize ModuleMessagingInApp
        initializeModuleMessagingInApp()
        // Create intent with invalid message with ModuleMessagingInApp initialized
        val intent = createActivityIntent(message = "test-message-id")

        // Launch activity - it should finish due to null message
        val scenario = ActivityScenario.launch<GistModalActivity>(intent)

        // Wait for async parsing and activity lifecycle to complete before assertions
        postOnUiThread {
            // Now check that it is destroyed immediately
            scenario.state shouldBeEqualTo Lifecycle.State.DESTROYED
            // Verify correct error was logged
            assertCalledOnce {
                mockLogger.error(match { it.contains("Message is null") })
            }
            scenario.close()
        }
    }

    @Test
    fun finish_givenBindingNotInitialized_expectNoExceptionThrown() {
        // Initialize ModuleMessagingInApp
        initializeModuleMessagingInApp()
        val testMessage = createTestMessage()
        val intent = createActivityIntent(testMessage)

        // Mock parser to delay, giving us time to call finish() before binding initialization
        coEvery { mockMessageParser.parseExtras(any()) } coAnswers {
            delay(100) // Delay to simulate async parsing
            null // Return null to trigger early finish after delay
        }

        val scenario = ActivityScenario.launch<GistModalActivity>(intent)

        // Call finish immediately after launch, during the parsing delay
        scenario.onActivity { activity ->
            activity.finish() // This should not crash due to binding check
        }

        scenario.close()
    }

    // region onDestroy race condition prevention tests

    @Test
    fun onDestroy_givenActivityMessageMatchesMessageInQueue_expectDismissDispatched() {
        // Initialize ModuleMessagingInApp
        val messagingManager = initializeModuleMessagingInApp()
        val testMessage = MessageBuilderMock.createMessage(
            queueId = "test-queue-id",
            persistent = false
        )

        // Setup parser to return the test message
        coEvery { mockMessageParser.parseExtras(any()) } returns ModalMessageExtras(
            message = testMessage,
            messagePosition = MessagePosition.CENTER
        )

        // Set the modal state to Displayed with the SAME message (matching queueId)
        every { messagingManager.getCurrentState() } returns mockk(relaxed = true) {
            every { modalMessageState } returns ModalMessageState.Displayed(testMessage)
        }

        val intent = createActivityIntent(testMessage)
        val scenario = ActivityScenario.launch<GistModalActivity>(intent)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        // Destroy the activity
        scenario.moveToState(Lifecycle.State.DESTROYED)

        // Verify dismiss was dispatched since the activity's message matches the one in queue
        assertCalledOnce {
            messagingManager.dispatch(
                match<InAppMessagingAction.DismissMessage> {
                    it.message == testMessage && it.shouldLog
                }
            )
        }

        scenario.close()
    }

    @Test
    fun onDestroy_givenActivityMessageDifferentFromMessageInQueue_expectDismissNotDispatched() {
        // Initialize ModuleMessagingInApp
        val messagingManager = initializeModuleMessagingInApp()
        val activityMessage = MessageBuilderMock.createMessage(
            queueId = "activity-queue-id",
            persistent = false
        )
        val queueMessage = MessageBuilderMock.createMessage(
            queueId = "different-queue-id",
            persistent = false
        )

        // Setup parser to return the activity's message
        coEvery { mockMessageParser.parseExtras(any()) } returns ModalMessageExtras(
            message = activityMessage,
            messagePosition = MessagePosition.CENTER
        )

        // Set the modal state to Displayed with a DIFFERENT message (different queueId)
        // This simulates the race condition where Activity2 is already showing
        every { messagingManager.getCurrentState() } returns mockk(relaxed = true) {
            every { modalMessageState } returns ModalMessageState.Displayed(queueMessage)
        }

        val intent = createActivityIntent(activityMessage)
        val scenario = ActivityScenario.launch<GistModalActivity>(intent)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        // Destroy the activity
        scenario.moveToState(Lifecycle.State.DESTROYED)

        // Verify dismiss was NOT dispatched since the messages don't match (race condition prevention)
        verify(exactly = 0) {
            messagingManager.dispatch(match<InAppMessagingAction.DismissMessage> { true })
        }

        scenario.close()
    }

    @Test
    fun onDestroy_givenPersistentMessage_expectDismissDispatchedWithShouldLogFalse() {
        // Initialize ModuleMessagingInApp
        val messagingManager = initializeModuleMessagingInApp()
        val testMessage = MessageBuilderMock.createMessage(
            queueId = "test-queue-id",
            persistent = true // Persistent message
        )

        // Setup parser to return the test message
        coEvery { mockMessageParser.parseExtras(any()) } returns ModalMessageExtras(
            message = testMessage,
            messagePosition = MessagePosition.CENTER
        )

        // Set the modal state to Displayed with the SAME message
        every { messagingManager.getCurrentState() } returns mockk(relaxed = true) {
            every { modalMessageState } returns ModalMessageState.Displayed(testMessage)
        }

        val intent = createActivityIntent(testMessage)
        val scenario = ActivityScenario.launch<GistModalActivity>(intent)
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        // Destroy the activity
        scenario.moveToState(Lifecycle.State.DESTROYED)

        // Verify dismiss was dispatched with shouldLog = false for persistent message
        assertCalledOnce {
            messagingManager.dispatch(
                match<InAppMessagingAction.DismissMessage> {
                    it.message == testMessage && !it.shouldLog
                }
            )
        }

        scenario.close()
    }

    // endregion

    // region Rotation

    @Test
    fun configurationChange_givenRotation_expectSameActivityKeptAndMessageNotDismissed() {
        val (controller, messagingManager) = displayedModal()
        val activity = controller.get()
        val current = activity.resources.configuration

        controller.configurationChange(
            Configuration(current).apply {
                orientation = Configuration.ORIENTATION_LANDSCAPE
                screenWidthDp = current.screenHeightDp
                screenHeightDp = current.screenWidthDp
            }
        )

        // A recreated activity would dismiss the message from onDestroy.
        (controller.get() === activity).shouldBeTrue()
        activity.isDestroyed.shouldBeFalse()
        verify(exactly = 0) { messagingManager.dispatch(match<InAppMessagingAction.DismissMessage> { true }) }
        // The height reported for the old screen size no longer applies.
        activity.messageHeight shouldBeEqualTo ViewGroup.LayoutParams.MATCH_PARENT

        // Sent before the rotation (width 300) and delivered after it: before the new layout, then after it.
        activity.onViewSizeChanged(width = 301, height = 640)
        activity.messageHeight shouldBeEqualTo ViewGroup.LayoutParams.MATCH_PARENT
        activity.findViewById<View>(R.id.gistView).layout(0, 0, 470, 320)
        activity.onViewSizeChanged(width = 301, height = 640)
        activity.messageHeight shouldBeEqualTo ViewGroup.LayoutParams.MATCH_PARENT
        activity.onViewSizeChanged(width = 470, height = 200)
        activity.messageHeight shouldBeEqualTo 200
        controller.destroy()
    }

    @Test
    fun configurationChange_givenSmallWidthChange_expectNewReportApplied() {
        val (controller, _) = displayedModal()
        val activity = controller.get()
        val current = activity.resources.configuration

        controller.configurationChange(Configuration(current).apply { screenWidthDp = current.screenWidthDp + 1 })
        activity.findViewById<View>(R.id.gistView).layout(0, 0, 301, 900)
        activity.onViewSizeChanged(width = 301, height = 200)

        activity.messageHeight shouldBeEqualTo 200
        controller.destroy()
    }

    @Test
    fun configurationChange_givenWidthUnchanged_expectMessageHeightKept() {
        val (controller, _) = displayedModal()
        val current = controller.get().resources.configuration

        controller.configurationChange(
            Configuration(current).apply {
                screenHeightDp = current.screenHeightDp - 100
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            }
        )

        controller.get().messageHeight shouldBeEqualTo 640
        controller.destroy()
    }

    private val GistModalActivity.messageHeight: Int
        get() = findViewById<View>(R.id.gistView).layoutParams.height

    /** A displayed modal, 300 wide, whose renderer reported a height of 640. */
    private fun displayedModal(): Pair<ActivityController<GistModalActivity>, InAppMessagingManager> {
        val messagingManager = initializeModuleMessagingInApp()
        val testMessage = MessageBuilderMock.createMessage(queueId = "test-queue-id", persistent = false)
        coEvery { mockMessageParser.parseExtras(any()) } returns ModalMessageExtras(
            message = testMessage,
            messagePosition = MessagePosition.CENTER
        )
        every { messagingManager.getCurrentState() } returns mockk(relaxed = true) {
            every { modalMessageState } returns ModalMessageState.Displayed(testMessage)
        }
        val controller = Robolectric.buildActivity(GistModalActivity::class.java, createActivityIntent(testMessage)).setup()
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
        controller.get().findViewById<View>(R.id.gistView).layout(0, 0, 300, 640)
        controller.get().onViewSizeChanged(width = 300, height = 640)
        return controller to messagingManager
    }

    // endregion

    private fun initializeModuleMessagingInApp(): InAppMessagingManager {
        val moduleConfig = MessagingInAppModuleConfig.Builder(
            siteId = "test-site-id"
        ).build()
        ModuleMessagingInApp(config = moduleConfig).attachToSDKComponent()

        val messagingManager = spyk(SDKComponent.inAppMessagingManager).also {
            SDKComponent.overrideDependency<InAppMessagingManager>(it)
        }
        messagingManager.dispatch(
            InAppMessagingAction.Initialize(
                siteId = moduleConfig.siteId,
                dataCenter = moduleConfig.dataCenter,
                environment = GistEnvironment.LOCAL
            )
        ).flushCoroutines(scopeProviderStub.inAppLifecycleScope)

        return messagingManager
    }

    private fun createTestMessage(): Message = Message(
        messageId = "test-message-id",
        priority = 1
    )

    private fun createActivityIntent(message: Any? = null, position: MessagePosition? = null): Intent {
        return GistModalActivity.newIntent(ApplicationProvider.getApplicationContext()).apply {
            message?.let { putExtra(ModalMessageParser.EXTRA_IN_APP_MESSAGE, Gson().toJson(it)) }
            position?.let { putExtra(ModalMessageParser.EXTRA_IN_APP_MODAL_POSITION, it.name) }
        }
    }
}
