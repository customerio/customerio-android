package io.customer.messaginginapp.gist.presentation

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.animation.doOnEnd
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import io.customer.base.internal.InternalCustomerIOApi
import io.customer.messaginginapp.databinding.ActivityGistBinding
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.di.modalMessageParser
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.MessagePosition
import io.customer.messaginginapp.gist.utilities.ElapsedTimer
import io.customer.messaginginapp.gist.utilities.MessageOverlayColorParser
import io.customer.messaginginapp.gist.utilities.ModalAnimationUtil
import io.customer.messaginginapp.gist.utilities.ModalMessageExtras
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.state.InAppMessagingState
import io.customer.messaginginapp.state.ModalMessageState
import io.customer.messaginginapp.ui.bridge.ModalInAppMessageViewCallback
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.tracking.TrackableScreen
import kotlin.math.abs
import kotlin.math.ceil
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@InternalCustomerIOApi
class GistModalActivity : AppCompatActivity(), ModalInAppMessageViewCallback, TrackableScreen {
    private lateinit var binding: ActivityGistBinding
    private var messagePosition: MessagePosition = MessagePosition.CENTER
    private var screenWidthDp: Int = 0

    // The message's width before the last screen width change, in pixels
    private var outdatedMessageWidth: Int? = null

    // Store the message that this activity is displaying to avoid dismissing wrong messages
    // when multiple modal activities exist during transitions (race condition fix)
    private var activityMessage: Message? = null

    private val attributesListenerJob: MutableList<Job> = mutableListOf()
    private val elapsedTimer: ElapsedTimer = ElapsedTimer()
    private val logger = SDKComponent.logger
    private val dispatchersProvider = SDKComponent.dispatchersProvider
    private val modalMessageParser = SDKComponent.modalMessageParser

    // Dependencies requiring ModuleMessagingInApp to be initialized must be accessed lazily,
    // only after confirming the SDK has been initialized.
    private val inAppMessagingManager: InAppMessagingManager?
        get() = kotlin.runCatching {
            SDKComponent.inAppMessagingManager
        }.getOrNull()
    private val state: InAppMessagingState?
        get() = inAppMessagingManager?.getCurrentState()
    private val currentMessageState: ModalMessageState.Displayed?
        get() = state?.modalMessageState as? ModalMessageState.Displayed

    override fun getScreenName(): String? {
        // Return null to prevent this screen from being tracked
        return null
    }

    companion object {
        fun newIntent(context: Context): Intent {
            return Intent(context, GistModalActivity::class.java)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Draw behind the system bars so the overlay covers the whole screen, matching host apps
        // that use edge-to-edge (and every app targeting Android 15+). A fixed (non-auto) style keeps
        // Android from painting its contrast scrim behind 3-button navigation, which would cover the
        // overlay with a solid bar.
        enableEdgeToEdge(navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        prepareActivity()
    }

    private fun prepareActivity() = lifecycleScope.launch(dispatchersProvider.main) {
        val result = validateAndParseIntentExtras()

        if (result == null || result.message.instanceId in state?.cancelledInstanceIds.orEmpty()) {
            // Finish the activity immediately to avoid running animations or further processing
            finishImmediately()
            return@launch
        }

        val (message, modalPosition) = result
        messagePosition = modalPosition

        initializeActivity()
        setupMessage(message)
        subscribeToAttributes()
        setupBackPressedCallback(message)
    }

    private suspend fun validateAndParseIntentExtras(): ModalMessageExtras? {
        // Check if the SDK is initialized before parsing the intent
        if (inAppMessagingManager == null) {
            logger.error("GistModalActivity onCreate: ModuleMessagingInApp not initialized")
            return null
        }

        return modalMessageParser.parseExtras(intent = intent)
    }

    private fun initializeActivity() {
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        binding = ActivityGistBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.applySystemBarInsets()
        screenWidthDp = resources.configuration.screenWidthDp
    }

    /**
     * Rotation and resizing keep this activity, and with it the message's current state. The message can
     * be measured against the view height, so a height from the old orientation would keep limiting it.
     * Go back to full height and let the renderer report the new one. Only for a width change: some
     * messages report again only when their own size changes, and a height change alone may not do that.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::binding.isInitialized || newConfig.screenWidthDp == screenWidthDp) return
        screenWidthDp = newConfig.screenWidthDp
        outdatedMessageWidth = binding.gistView.width.takeIf { it > 0 }
        binding.gistView.updateLayoutParams { height = ViewGroup.LayoutParams.MATCH_PARENT }
    }

    // A report sent just before the width changed can arrive after it. It has the old width, and not the
    // current one once the view is laid out again. The renderer reports whole CSS pixels, so its width
    // can differ from the view's by up to one of them.
    private fun isOutdatedReport(width: Int): Boolean {
        val outdatedWidth = outdatedMessageWidth ?: return false
        val tolerance = ceil(resources.displayMetrics.density)
        val view = binding.gistView
        return abs(width - outdatedWidth) <= tolerance &&
            (view.isLayoutRequested || abs(width - view.width) > tolerance)
    }

    private fun setupMessage(message: Message) {
        // Store the message this activity is displaying
        activityMessage = message

        logger.debug("GistModelActivity onCreate: $message")
        elapsedTimer.start("Displaying modal for message: ${message.messageId}")

        // Configure GistView
        binding.gistView.setViewCallback(this)
        binding.gistView.setup(message)

        // Apply pre-parsed message position
        binding.applyMessagePosition(messagePosition)
    }

    private fun setupBackPressedCallback(message: Message?) {
        val onBackPressedCallback = object : OnBackPressedCallback(isPersistentMessage(message)) {
            override fun handleOnBackPressed() {}
        }
        onBackPressedDispatcher.addCallback(this, onBackPressedCallback)
    }

    private fun subscribeToAttributes() {
        val inAppManager = inAppMessagingManager ?: return

        attributesListenerJob.add(
            inAppManager.subscribeToAttribute(
                selector = { if (activityMessage?.instanceId in it.cancelledInstanceIds) null else it.modalMessageState },
                areEquivalent = { old, new ->
                    when {
                        old == null && new == null -> true
                        old is ModalMessageState.Initial && new is ModalMessageState.Initial -> true
                        old is ModalMessageState.Displayed && new is ModalMessageState.Displayed -> old.message == new.message
                        old is ModalMessageState.Dismissed && new is ModalMessageState.Dismissed -> old.message == new.message
                        old is ModalMessageState.Loading && new is ModalMessageState.Loading -> old.message == new.message
                        else -> false
                    }
                }
            ) { state ->
                if (state == null) {
                    runOnUiThread {
                        binding.gistView.stopLoading()
                        finishImmediately()
                    }
                }

                if (state is ModalMessageState.Displayed) {
                    onMessageShown(state.message)
                }

                if (state is ModalMessageState.Dismissed) {
                    cleanUp()
                }
            }
        )
    }

    override fun onPause() {
        super.onPause()
        overridePendingTransition(0, 0)
    }

    override fun finish() {
        logger.debug("GistModelActivity finish")
        // Prevent crash if finish() called before binding initialization (e.g., from back press during onCreate)
        if (!::binding.isInitialized) {
            logger.debug("GistModelActivity finish: binding not initialized, finishing immediately")
            finishImmediately()
            return
        }

        runOnUiThread {
            val animationSet = ModalAnimationUtil.createExitAnimation(binding.modalGistViewLayout, messagePosition)
            animationSet.start()
            animationSet.doOnEnd {
                logger.debug("GistModelActivity finish animation completed")
                finishImmediately()
            }
        }
    }

    // Completes finish process by calling super and handling cleanup without further actions
    private fun finishImmediately() {
        super.finish()
    }

    override fun onDestroy() {
        logger.debug("GistModelActivity onDestroy")
        for (job in attributesListenerJob) {
            job.cancel()
        }

        // Only dispatch dismiss if THIS activity's message is still the currently displayed message.
        // This prevents a race condition where Activity1 finishes while Activity2 is already showing,
        // which would cause Activity1's onDestroy to incorrectly dismiss Activity2's message.
        val displayedMessage = activityMessage
        val messageInQueue = currentMessageState?.message
        val inAppManager = inAppMessagingManager

        if (displayedMessage != null && inAppManager != null && displayedMessage.queueId == messageInQueue?.queueId) {
            if (!isPersistentMessage(displayedMessage)) {
                inAppManager.dispatch(InAppMessagingAction.DismissMessage(message = displayedMessage))
            } else {
                inAppManager.dispatch(InAppMessagingAction.DismissMessage(message = displayedMessage, shouldLog = false))
            }
        }
        super.onDestroy()
    }

    private fun isPersistentMessage(message: Message?): Boolean {
        return message?.gistProperties?.persistent ?: false
    }

    private fun onMessageShown(message: Message) {
        logger.debug("GistModelActivity Message Shown: $message")
        runOnUiThread {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            binding.modalGistViewLayout.visibility = View.VISIBLE

            val overlayColor = MessageOverlayColorParser.parseColor(message.gistProperties.overlayColor)
                ?: ModalAnimationUtil.FALLBACK_COLOR_STRING
            val animatorSet = ModalAnimationUtil.createEnterAnimation(binding.modalGistViewLayout, overlayColor, messagePosition)
            animatorSet.start()
            animatorSet.doOnEnd {
                logger.debug("GistModelActivity Message Animation Completed: $message")
                elapsedTimer.end()
            }
        }
    }

    private fun cleanUp() {
        // stop loading the message
        runOnUiThread {
            binding.gistView.stopLoading()
        }
        // and finish the activity without performing any further actions
        finish()
    }

    override fun onViewSizeChanged(width: Int, height: Int) {
        logger.debug("GistModelActivity Size changed: $width x $height")
        runOnUiThread {
            if (isOutdatedReport(width)) return@runOnUiThread
            val params = binding.gistView.layoutParams
            params.height = height
            binding.modalGistViewLayout.updateViewLayout(binding.gistView, params)
        }
    }
}
