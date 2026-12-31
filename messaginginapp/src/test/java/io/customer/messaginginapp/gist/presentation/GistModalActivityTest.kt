package io.customer.messaginginapp.gist.presentation

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
import io.customer.messaginginapp.gist.utilities.ModalAnimationUtil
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
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeFalse
import org.amshove.kluent.shouldNotBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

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

    // region Full screen

    private fun launchModal(
        fullScreen: Boolean,
        position: MessagePosition = MessagePosition.CENTER,
        parsing: Job? = null
    ): ActivityScenario<GistModalActivity> {
        val messagingManager = initializeModuleMessagingInApp()
        val message = Message(
            messageId = "test-message-id",
            queueId = "test-queue-id",
            properties = mapOf("gist" to mapOf("fullScreen" to fullScreen))
        )
        coEvery { mockMessageParser.parseExtras(any()) } coAnswers {
            parsing?.join()
            ModalMessageExtras(message = message, messagePosition = position)
        }
        every { messagingManager.getCurrentState() } returns mockk(relaxed = true) {
            every { modalMessageState } returns ModalMessageState.Displayed(message)
        }
        val scenario = ActivityScenario.launch<GistModalActivity>(createActivityIntent(message))
        flushCoroutines(scopeProviderStub.inAppLifecycleScope)
        return scenario
    }

    private fun GistModalActivity.dispatchStatusBarInset(top: Int): View {
        val layout = findViewById<View>(R.id.modalGistViewLayout)
        val insets = WindowInsetsCompat.Builder().setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, top, 0, 0)).build()
        ViewCompat.dispatchApplyWindowInsets(layout, insets)
        return layout
    }

    @Test
    @Config(sdk = [35])
    fun fullScreenMessage_expectWindowUnderBarsAndCutoutAndRendererHeightIgnored() {
        val scenario = launchModal(fullScreen = true)

        scenario.onActivity { activity ->
            activity.dispatchStatusBarInset(top = 100).paddingTop shouldBeEqualTo 0
            activity.window.attributes.layoutInDisplayCutoutMode shouldNotBeEqualTo
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            activity.onViewSizeChanged(width = 300, height = 640)
            ShadowLooper.idleMainLooper()
            activity.findViewById<View>(R.id.gistView).layoutParams.height shouldBeEqualTo ViewGroup.LayoutParams.MATCH_PARENT
        }
        scenario.close()
    }

    @Test
    @Config(sdk = [35])
    fun normalMessage_expectOverlayClearOfBarsAndCutoutModeAndRendererHeightAsBefore() {
        val scenario = launchModal(fullScreen = false)

        scenario.onActivity { activity ->
            activity.dispatchStatusBarInset(top = 100).paddingTop shouldBeEqualTo 100
            activity.window.attributes.layoutInDisplayCutoutMode shouldNotBeEqualTo
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            activity.onViewSizeChanged(width = 300, height = 640)
            ShadowLooper.idleMainLooper()
            activity.findViewById<View>(R.id.gistView).layoutParams.height shouldBeEqualTo 640
        }
        scenario.close()
    }

    @Test
    @Config(sdk = [35], qualifiers = "sw800dp-w800dp-h1280dp-mdpi")
    fun fullScreenMessage_givenParsedAfterFirstLayout_expectTabletBox() {
        val parsing = Job()
        val scenario = launchModal(fullScreen = true, parsing = parsing)
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        parsing.complete()
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        scenario.onActivity { activity ->
            // Hidden until the message has loaded.
            activity.findViewById<View>(R.id.modalGistViewLayout).visibility = View.VISIBLE
            ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
            activity.findViewById<View>(R.id.gistView).layoutParams.width shouldBeEqualTo 640
        }
        scenario.close()
    }

    private fun exitAnimationPosition(fullScreen: Boolean): MessagePosition {
        val positions = mutableListOf<MessagePosition>()
        mockkObject(ModalAnimationUtil)
        try {
            every { ModalAnimationUtil.createExitAnimation(any(), capture(positions)) } answers { callOriginal() }
            val scenario = launchModal(fullScreen = fullScreen, position = MessagePosition.TOP)
            scenario.onActivity { it.finish() }
            scenario.close()
        } finally {
            unmockkObject(ModalAnimationUtil)
        }
        return positions.first()
    }

    @Test
    fun finish_givenPositionTop_expectFullScreenMessageAnimatedAsCenteredAndNormalMessageAsTop() {
        exitAnimationPosition(fullScreen = true) shouldBeEqualTo MessagePosition.CENTER
        exitAnimationPosition(fullScreen = false) shouldBeEqualTo MessagePosition.TOP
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
