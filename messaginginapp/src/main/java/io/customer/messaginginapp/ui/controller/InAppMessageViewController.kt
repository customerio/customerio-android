package io.customer.messaginginapp.ui.controller

import android.app.Activity
import android.content.ActivityNotFoundException
import androidx.annotation.CallSuper
import androidx.annotation.UiThread
import androidx.annotation.VisibleForTesting
import io.customer.messaginginapp.di.gistCustomAttributes
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.di.reservedActionRouter
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.engine.EngineWebConfiguration
import io.customer.messaginginapp.gist.presentation.engine.EngineWebViewListener
import io.customer.messaginginapp.reservedactions.RESERVED_ACTION_LOG_TAG
import io.customer.messaginginapp.reservedactions.ReservedAction
import io.customer.messaginginapp.reservedactions.ReservedActionParser
import io.customer.messaginginapp.reservedactions.ReservedActionPolicy
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.type.InAppMessage
import io.customer.messaginginapp.type.InAppMessageError
import io.customer.messaginginapp.type.InAppMessageErrorReason
import io.customer.messaginginapp.type.InlineMessageActionListener
import io.customer.messaginginapp.ui.bridge.EngineWebViewDelegate
import io.customer.messaginginapp.ui.bridge.InAppHostViewDelegate
import io.customer.messaginginapp.ui.bridge.InAppMessageViewCallback
import io.customer.messaginginapp.ui.bridge.InAppPlatformDelegate
import io.customer.sdk.core.di.SDKComponent
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Base controller class for managing in-app message view behavior.
 * Encapsulates logic for view state transitions, sizing, lifecycle, and WebView interaction.
 * Designed to decouple business logic from Android view classes for better testability and reuse.
 */
internal abstract class InAppMessageViewController<ViewCallback : InAppMessageViewCallback>(
    protected val type: String,
    protected val platformDelegate: InAppPlatformDelegate,
    val viewDelegate: InAppHostViewDelegate
) : ThreadSafeController(), EngineWebViewListener {
    private val logger = SDKComponent.logger
    protected val inAppMessagingManager = SDKComponent.inAppMessagingManager
    protected var shouldDispatchDisplayEvent: Boolean = true

    /** True until the first route of the current message has loaded. */
    @Volatile
    @ThreadSafeProperty("Reset on the UI thread in loadMessage, read in routeLoaded on the WebView bridge thread")
    private var isFirstRouteOfMessage: Boolean = true

    /**
     * True once [stopLoading] ran for the current message. A route-loaded call can still be on its way
     * from the WebView's bridge thread when the view is torn down, and must not report the message as
     * displayed for a view that is gone (for example after the host window moved to a recreated activity).
     */
    @Volatile
    @ThreadSafeProperty("Set on the UI thread in loadMessage and stopLoading, read in routeLoaded on the WebView bridge thread")
    private var isStopped: Boolean = false

    /** Set by the first reserved action tapped in the current display of the message; see [ReservedActionPolicy.FIRST_TAP_ONLY]. */
    private val reservedActionTaken = AtomicBoolean(false)

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    var engineWebViewDelegate: EngineWebViewDelegate? by threadSafe()

    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    @ThreadSafeProperty("Accessed from UI thread writes and background WebView callbacks")
    var currentMessage: Message? by threadSafe()

    @ThreadSafeProperty("Accessed from UI and background threads during route changes")
    var currentRoute: String? by threadSafe()

    var viewCallback: ViewCallback? by threadSafe()

    /**
     * Listener to handle action clicks from inline in-app messages.
     * Set this property to receive callbacks when actions are triggered.
     */
    var actionListener: InlineMessageActionListener? = null

    protected fun logViewEvent(message: String) {
        logger.debug("[InApp][$type] $message")
    }

    /**
     * Attaches a new EngineWebView instance to the view hierarchy if not already attached.
     * Initializes the delegate, sets its alpha and listener, and adds it to the view.
     * @return true if a new EngineWebView was attached, false if already attached.
     */
    @UiThread
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    internal open fun attachEngineWebView(): Boolean {
        logViewEvent("Attaching EngineWebView")
        if (engineWebViewDelegate != null) {
            logViewEvent("EngineWebView already attached, skipping")
            return false
        }

        engineWebViewDelegate = viewDelegate.createEngineWebViewInstance().also { engine ->
            engine.setAlpha(0.0f)
            engine.listener = this
            viewDelegate.addView(engine)
        }
        return true
    }

    /**
     * Detaches and cleans up currently attached EngineWebView instance, if present.
     * Clears listeners, removes the view from hierarchy, and sets the delegate to null.
     * @return true if an EngineWebView was detached, false if already detached.
     */
    @UiThread
    @VisibleForTesting(otherwise = VisibleForTesting.PROTECTED)
    internal open fun detachEngineWebView(): Boolean {
        logViewEvent("Detaching EngineWebView")
        val delegate = engineWebViewDelegate
        if (delegate == null) {
            logViewEvent("EngineWebView already detached, skipping")
            return false
        }

        engineWebViewDelegate = null
        delegate.listener = null
        viewDelegate.removeView(delegate)
        return true
    }

    /**
     * @param shouldDispatchDisplayEvent when not null, overrides whether this view reports the message
     * as displayed once its route loads. Null keeps the current value, so callers that set the flag
     * themselves (the inline controller) are unaffected.
     */
    @UiThread
    internal fun loadMessage(message: Message, shouldDispatchDisplayEvent: Boolean? = null) {
        shouldDispatchDisplayEvent?.let { this.shouldDispatchDisplayEvent = it }
        isFirstRouteOfMessage = true
        isStopped = false
        reservedActionTaken.set(false)
        val store = inAppMessagingManager.getCurrentState()
        val uiMode = engineWebViewDelegate?.getView()?.context
            ?.resources?.configuration?.uiMode ?: 0
        val config = EngineWebConfiguration(
            siteId = store.siteId,
            dataCenter = store.dataCenter,
            messageId = message.messageId,
            instanceId = message.instanceId,
            endpoint = store.environment.getEngineApiUrl(),
            properties = message.properties,
            customAttributes = SDKComponent.gistCustomAttributes.toMap(),
            colorScheme = store.colorScheme.resolve(uiMode),
            key = store.publicKey
        )

        currentMessage = message
        engineWebViewDelegate?.setup(config)
    }

    @UiThread
    internal fun stopLoading() {
        logViewEvent("Stopping EngineWebView loading")
        isStopped = true
        stopEngineWebViewLoading()
    }

    protected fun stopEngineWebViewLoading() {
        engineWebViewDelegate?.stopLoading()
    }

    private fun handleTap(name: String, action: String, system: Boolean) {
        val message = currentMessage ?: return
        val route = currentRoute ?: return

        val reservedAction = ReservedActionParser.parse(action)
        // Prepared before the tap is dispatched: the host's listeners could identify another profile
        val runReservedAction = reservedAction?.let { SDKComponent.reservedActionRouter.prepare(it, message) }
        // Only the action's type and name are logged: its values can hold profile data.
        val actionForLogs = reservedAction?.toString() ?: action
        if (runReservedAction != null) {
            logger.debug("Tap on reserved action $reservedAction", RESERVED_ACTION_LOG_TAG)
        } else if (reservedAction != null) {
            logger.debug("Tap on $reservedAction, a ${ReservedAction.SCHEME}:// action this SDK does not handle", RESERVED_ACTION_LOG_TAG)
        }
        if (runReservedAction != null && ReservedActionPolicy.FIRST_TAP_ONLY && reservedActionTaken.getAndSet(true)) {
            logger.debug("Ignoring repeat reserved action tap: $reservedAction on message ${message.queueId}", RESERVED_ACTION_LOG_TAG)
            return
        }

        var shouldLogAction = true

        // Dispatch the tap event to track metric and send a global callback
        inAppMessagingManager.dispatch(
            InAppMessagingAction.EngineAction.Tap(
                message = message,
                route = route,
                name = name,
                action = action
            )
        )

        // Check if we have a listener to handle the action
        actionListener?.let { listener ->
            val inAppMessage = InAppMessage.getFromGistMessage(message)
            logViewEvent("Listener handling action: $actionForLogs, name: ${if (reservedAction == null) name else actionForLogs}")
            listener.onActionClick(
                message = inAppMessage,
                actionValue = action,
                actionName = name
            )
        }

        // Before the gist:// branch: the renderer wraps an "open URL" link as gist://loadPage?url=<url>.
        if (runReservedAction != null) {
            handleReservedAction(actionForLogs, message, runReservedAction)
            return
        }

        when {
            action.startsWith("gist://") -> {
                val gistAction = platformDelegate.parseJavaURI(action)
                val urlQuery = platformDelegate.sanitizeUrlQuery(action)
                when (gistAction.host) {
                    "close" -> {
                        shouldLogAction = false
                        logViewEvent("Dismissing from action: $action")
                        inAppMessagingManager.dispatch(
                            InAppMessagingAction.DismissMessage(
                                message = message,
                                viaCloseAction = true
                            )
                        )
                    }

                    "loadPage" -> {
                        // Preserve the previous tolerance for whitespace before the URL scheme.
                        val url = urlQuery.getValue("url").trimStart()
                        logViewEvent("Opening URL: $url")
                        platformDelegate.openUrl(url = url, useLaunchFlags = false)
                    }

                    "showMessage" -> {
                        inAppMessagingManager.dispatch(
                            InAppMessagingAction.DismissMessage(
                                message = message,
                                shouldLog = false
                            )
                        )
                        val messageId = urlQuery.getValue("messageId")
                        val propertiesBase64 = urlQuery.getValue("properties")
                        val properties = platformDelegate.parsePropertiesFromJson(propertiesBase64)
                        logViewEvent("Showing message: $messageId")
                        inAppMessagingManager.dispatch(
                            InAppMessagingAction.LoadMessage(
                                Message(
                                    messageId = messageId,
                                    properties = properties
                                )
                            )
                        )
                    }

                    else -> {
                        shouldLogAction = false
                        logViewEvent("Action unhandled: $action")
                    }
                }
            }

            system -> {
                try {
                    shouldLogAction = false
                    logViewEvent("Dismissing from system action: $action")
                    platformDelegate.openUrl(url = action, useLaunchFlags = true)

                    // launch system action first otherwise there is a possibility
                    // that due to lifecycle change and message still being in queue to be displayed
                    // the message will be displayed again, putting GistActivity before the system action in stack
                    inAppMessagingManager.dispatch(
                        InAppMessagingAction.DismissMessage(
                            message = message,
                            shouldLog = false
                        )
                    )
                } catch (e: ActivityNotFoundException) {
                    logViewEvent("System action not handled: $action")
                }
            }
        }

        if (shouldLogAction) {
            logViewEvent("Action selected: $action")
        }
    }

    /**
     * Runs a reserved action and closes the message. The tap was already dispatched, so the click metric
     * and the host's action callbacks fire as for any button. The action runs first: one that opens
     * a screen starts its own activity, which stays up while the message animates out. The message then
     * closes the way its close button closes it (see [ReservedActionPolicy.dismissAfterAction]).
     */
    private fun handleReservedAction(actionForLogs: String, message: Message, runAction: (Activity?) -> Unit) {
        // Taps arrive on the WebView bridge thread. An action can start an activity, so it runs on the
        // main thread, and the dismissal follows it in the same block.
        // The posted block runs outside tap()'s catch-all, so it catches for itself: a failed activity start
        // (for example an activity stripped by a manifest merge) must not crash the main thread.
        viewDelegate.post {
            try {
                runAction(viewDelegate.findActivity())
                if (ReservedActionPolicy.DISMISS_AFTER_ACTION) {
                    logViewEvent("Dismissing after reserved action: $actionForLogs")
                    inAppMessagingManager.dispatch(ReservedActionPolicy.dismissAfterAction(message))
                }
            } catch (ex: Exception) {
                logViewEvent("Error running reserved action $actionForLogs: ${ex.message}")
            }
        }
    }

    override fun tap(name: String, action: String, system: Boolean) {
        try {
            handleTap(name, action, system)
        } catch (ex: Exception) {
            logViewEvent("Error handling tap: ${ex.message}")
        }
    }

    override fun routeError(route: String) {
        // The renderer has not emitted `routeError` since the 3.0 bundle, so this path is
        // effectively unreachable today. Classified anyway so it behaves like the live sites if a
        // future renderer brings it back.
        val error = InAppMessageError(
            reason = InAppMessageErrorReason.RENDER_FAILED,
            detail = "Failed to load route: $route"
        )
        this.error(error)
    }

    final override fun routeLoaded(route: String) {
        if (isStopped) {
            logViewEvent("Ignoring route loaded after stop: $route")
            return
        }
        logViewEvent("Route loaded: $route")
        currentRoute = route
        val message = currentMessage ?: return
        val isFirstRoute = isFirstRouteOfMessage
        isFirstRouteOfMessage = false
        if (!shouldDispatchDisplayEvent) {
            // Already reported as displayed, for example a message restored in another host window.
            // The view still has to be revealed once its first route is ready.
            if (isFirstRoute) onRouteLoadedWithoutDisplayEvent(message = message, route = route)
            return
        }

        // Dispatch the display event to track metrics
        // The display event should be dispatched only once for each message
        shouldDispatchDisplayEvent = false
        onRouteLoaded(message = message, route = route)
    }

    @CallSuper
    protected open fun onRouteLoaded(message: Message, route: String) {
        inAppMessagingManager.dispatch(InAppMessagingAction.DisplayMessage(message))
    }

    /**
     * Called for the first route of a message whose display event is suppressed ([shouldDispatchDisplayEvent]
     * is false). Subclasses reveal their view here. Does nothing by default.
     */
    protected open fun onRouteLoadedWithoutDisplayEvent(message: Message, route: String) = Unit

    override fun error() {
        // Only reachable from an implementation that predates the classified callback. EngineWebView
        // always classifies, so treat an unlabelled failure as an SDK-side gap rather than inventing
        // a cause.
        error(
            InAppMessageError(
                reason = InAppMessageErrorReason.INTERNAL_ERROR,
                detail = "Engine reported a failure with no reason"
            )
        )
    }

    override fun error(error: InAppMessageError) {
        logViewEvent(
            "In-app message ${currentMessage?.messageId} failed on route $currentRoute: " +
                error.describeForLogs()
        )
        currentMessage?.let { message ->
            inAppMessagingManager.dispatch(
                InAppMessagingAction.EngineAction.MessageLoadingFailed(message, error)
            )
        }
    }

    override fun bootstrapped() {
        logViewEvent("Engine bootstrapped")
    }

    override fun routeChanged(newRoute: String) {
        logViewEvent("Route changed: $newRoute")
    }

    override fun sizeChanged(width: Double, height: Double) {
        logViewEvent("Size changed: $width x $height")
        onWebViewSizeUpdated(width, height)
    }

    protected open fun onWebViewSizeUpdated(widthInDp: Double, heightInDp: Double) {
        val widthInPx = platformDelegate.dpToPx(widthInDp)
        val heightInPx = platformDelegate.dpToPx(heightInDp)
        viewCallback?.onViewSizeChanged(widthInPx, heightInPx)
    }
}
