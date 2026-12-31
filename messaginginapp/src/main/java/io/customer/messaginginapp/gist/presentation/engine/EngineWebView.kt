package io.customer.messaginginapp.gist.presentation.engine

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.net.http.SslError
import android.os.Build
import android.util.AttributeSet
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import com.google.gson.Gson
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.gist.data.model.engine.EngineWebConfiguration
import io.customer.messaginginapp.gist.data.model.engine.RendererSafeAreaInsets
import io.customer.messaginginapp.gist.utilities.ElapsedTimer
import io.customer.messaginginapp.state.InAppMessagingState
import io.customer.messaginginapp.type.ColorScheme
import io.customer.messaginginapp.type.InAppMessageError
import io.customer.messaginginapp.type.InAppMessageErrorReason
import io.customer.messaginginapp.ui.bridge.EngineWebViewDelegate
import io.customer.sdk.core.di.SDKComponent
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job

internal class EngineWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs), EngineWebViewListener, DefaultLifecycleObserver, EngineWebViewDelegate {

    override var listener: EngineWebViewListener? = null
    private var timer: Timer? = null

    /**
     * Guards [timer], [timerTask], [isAwaitingFirstRoute] and [hasTimedOut]. They are touched from the UI
     * thread (setup, pause, resume, stop), the JavaScript bridge thread (bootstrapped, routeLoaded) and the
     * timer's own thread, so every read-then-write on them happens under this lock.
     */
    private val timerLock = Any()

    /**
     * True between the renderer's bootstrap and its first route load. The load timeout is cleared at
     * bootstrap, and a route load that arrives while the engine is paused is dropped with the detached
     * bridge, so a resume in this window re-arms the timeout. Otherwise the message stays loading for good
     * and no other modal can show.
     */
    private var isAwaitingFirstRoute: Boolean = false

    /** True once the load timeout fired for the current message. A route load after that is stale. */
    private var hasTimedOut: Boolean = false
    private var timerTask: TimerTask? = null
    private var webView: WebView? = null
    private var elapsedTimer: ElapsedTimer = ElapsedTimer()
    private val engineWebViewInterface = EngineWebViewInterface(this)
    private val logger = SDKComponent.logger
    private var lastResolvedColorScheme: String? = null

    /** Resent once the page loads, as a value sent before the renderer listens is lost. */
    private var lastSafeAreaInsets: RendererSafeAreaInsets? = null
    private var colorSchemeJob: Job? = null

    /**
     * The renderer document this view loaded.
     *
     * `onReceivedSslError` gives no [WebResourceRequest], so this is the only way to tell a
     * certificate failure on the message itself from one on an image or font it pulls in.
     */
    private var documentUrl: String? = null

    /**
     * Set once the first failure is reported. An engine renders one message, so it fails at most
     * once.
     *
     * Atomic because three threads reach [reportFailure]: the bootstrap [TimerTask] on the timer's
     * own thread, renderer errors on the WebView's JS bridge thread, and [WebViewClient] callbacks
     * on the UI thread. A plain read-then-write lets two of them both observe false and both
     * notify, and a non-volatile field gives no guarantee the write is ever seen by the others.
     */
    private val hasReportedFailure = AtomicBoolean(false)

    private val inAppMessagingManager = SDKComponent.inAppMessagingManager

    private val state: InAppMessagingState
        get() = inAppMessagingManager.getCurrentState()
    private val viewLifecycleOwner: Lifecycle?
        get() = findViewTreeLifecycleOwner()?.lifecycle

    /**
     * The lifecycle this engine observes, or null while it has no message to keep the JavaScript
     * interface attached for (before [setup], and after [stopLoading] / [releaseResources]).
     *
     * Held explicitly because the owner found through the view tree can change while this view
     * lives on: a Fragment's *view* lifecycle is replaced whenever the Fragment's view is destroyed
     * and recreated, and hosts such as React Native keep the same engine across that (react-native-
     * screens removes the Fragment below a pushed screen and re-adds it on pop, re-parenting the
     * same native views). Unsubscribing must target the lifecycle actually subscribed to, not
     * whichever one happens to be current.
     */
    private var observedLifecycle: Lifecycle? = null

    init {
        // exception handling is required for webview in-case webview is not supported in the device
        try {
            webView = WebView(context)
            this.addView(webView)
            logger.debug("EngineWebView created")
        } catch (e: Exception) {
            logger.error("Error while creating EngineWebView: ${e.message}")
        }
    }

    override fun getView(): EngineWebView {
        return this
    }

    /**
     * Follows the lifecycle owner that is current when this view (re-)enters the window.
     *
     * When the owner found through the view tree is not the one in [observedLifecycle] — the host
     * Fragment's view was destroyed and recreated while this engine stayed alive — the old owner
     * has already paused us, which detached the JavaScript interface, and it will never resume us.
     * Without moving the subscription, [EngineWebViewInterface] drops every renderer event — taps
     * included — until the message is re-embedded. Subscribing to the new owner replays its current
     * state, so a resumed owner re-attaches the interface immediately.
     *
     * Temporary detaches under a live owner (a RecyclerView item scrolled off-screen, say) drop the
     * subscription in [onDetachedFromWindow] and get it back here: the replayed `ON_RESUME` calls
     * [onLifecycleResumed], which re-attaches the JavaScript interface and restarts the load
     * timeout, both paused on detach. This mirrors what
     * [io.customer.messaginginapp.ui.core.BaseInlineInAppMessageView] already does with its own
     * observer.
     *
     * Two cases get no `ON_RESUME` replay, so they resume here directly, the same way [setup]
     * keeps the bridge attached before the owner resumes:
     * - no owner in the new tree (a plain `Dialog` or `PopupWindow`), so nothing would resume it;
     * - an owner that is visible but not resumed yet (`STARTED`).
     *
     * An owner below `STARTED` (the app is in the background) leaves the bridge detached until it
     * resumes.
     */
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (observedLifecycle == null) return
        if (!observeCurrentLifecycle() || observedLifecycle?.currentState == Lifecycle.State.STARTED) {
            onLifecycleResumed()
        }
    }

    override fun onDetachedFromWindow() {
        // Keep observedLifecycle: it records that there is a message to re-subscribe for.
        observedLifecycle?.let {
            // Without the subscription this engine misses a later ON_PAUSE, so pause now: otherwise
            // the bridge stays attached and the load timeout can dismiss a loading message while the
            // app is in the background. A resumed owner re-attaches both on the next window attach.
            onLifecyclePaused()
            it.removeObserver(this)
        }
        super.onDetachedFromWindow()
    }

    /**
     * Subscribes to the lifecycle owner currently reachable through the view tree, moving the
     * subscription if it differs from [observedLifecycle]. Returns false when there is no owner.
     */
    private fun observeCurrentLifecycle(): Boolean {
        val lifecycle = viewLifecycleOwner ?: return false
        if (lifecycle !== observedLifecycle) {
            observedLifecycle?.removeObserver(this)
            observedLifecycle = lifecycle
        }
        // No-op when already observing this lifecycle.
        lifecycle.addObserver(this)
        return true
    }

    private fun stopObservingLifecycle() {
        observedLifecycle?.removeObserver(this)
        observedLifecycle = null
    }

    override fun onResume(owner: LifecycleOwner) {
        super.onResume(owner)
        onLifecycleResumed()
    }

    fun onLifecycleResumed() {
        logger.info("EngineWebView onLifecycleResumed")
        webView?.let { engineWebViewInterface.attach(webView = it) }
        // Under the lock: a route load on the bridge thread lands either before this check, so nothing is
        // re-armed, or after it, and then it cancels the timer armed here.
        synchronized(timerLock) {
            // If timerTask exists but timer doesn't, we were paused mid-load
            // Restart the timer with a fresh timeout duration
            if (timerTask != null && timer == null) {
                logger.debug("Resuming timeout timer after lifecycle resume")
                setupTimeout()
            } else if (isAwaitingFirstRoute && timer == null) {
                // The route may have loaded while paused, and that call was dropped with the detached bridge.
                logger.debug("Re-arming timeout after resume: bootstrapped but no route loaded yet")
                setupTimeout(detail = "Route did not load within ${TIMEOUT_DURATION}ms after the app resumed")
            }
        }
    }

    override fun onPause(owner: LifecycleOwner) {
        super.onPause(owner)
        onLifecyclePaused()
    }

    fun onLifecyclePaused() {
        logger.info("EngineWebView onLifecyclePaused")
        webView?.let { engineWebViewInterface.detach(webView = it) }
        pauseTimer()
    }

    /**
     * Releases resources associated with EngineWebView.
     * This method should be called when EngineWebView instance is no longer needed
     * and the view is already removed from the parent.
     * It stops loading WebView, removes JavaScript interface, and clears reference to WebView.
     */
    override fun releaseResources() {
        colorSchemeJob?.cancel()
        colorSchemeJob = null
        try {
            if (this.parent != null) {
                logger.debug("EngineWebView is still attached to parent, skipping cleanup")
                return
            }
            // Before the early return below: a WebView already released after a renderer crash
            // must not leave this engine subscribed.
            stopObservingLifecycle()
            val view = webView ?: return
            logger.debug("Cleaning up EngineWebView")

            webView = null
            if (view.parent != null) {
                logger.debug("Removing WebView from parent before cleanup")
                this.removeView(view)
            }

            logger.debug("Detaching JavaScript interface from EngineWebView")
            engineWebViewInterface.detach(webView = view)

            logger.debug("Stopping EngineWebView loading")
            view.stopLoading()
            // Calling destroy() on WebView to release resources.
            // This call may log errors like following on some (or most) devices:
            // [ERROR:aw_browser_terminator.cc(165)] Renderer process ($id) crash detected (code -1).
            // This is likely a Chromium/WebView issue, but calling destroy() remains the correct way
            // to properly clean up and prevent WebView from attempting further JS calls
            // or keeping the webpage alive unnecessarily in the background.
            view.destroy()
        } catch (ex: Exception) {
            logger.error("Error while releasing resources: ${ex.message}")
        }
    }

    override fun stopLoading() {
        webView?.stopLoading()
        colorSchemeJob?.cancel()
        colorSchemeJob = null
        // stop receiving lifecycle events, and make sure a later window re-attach does not
        // subscribe again
        onLifecyclePaused()
        stopObservingLifecycle()
        // stop the timer and clean up
        bootstrapped()
        // A stopped engine waits for nothing, so a later resume must not re-arm the timeout.
        synchronized(timerLock) { isAwaitingFirstRoute = false }
    }

    override fun updateColorScheme(scheme: String) {
        lastResolvedColorScheme = scheme
        val json = Gson().toJson(mapOf("action" to "updateColorScheme", "colorScheme" to scheme))
        webView?.evaluateJavascript(
            "window.dispatchEvent(new MessageEvent('message', { data: $json }));",
            null
        )
    }

    override fun updateSafeAreaInsets(insets: RendererSafeAreaInsets) {
        if (insets == lastSafeAreaInsets) return
        lastSafeAreaInsets = insets
        postSafeAreaInsets(insets)
    }

    private fun postSafeAreaInsets(insets: RendererSafeAreaInsets) {
        val json = Gson().toJson(mapOf("action" to "updateSafeAreaInsets", "safeAreaInsets" to insets))
        webView?.evaluateJavascript(
            "window.dispatchEvent(new MessageEvent('message', { data: $json }));",
            null
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val colorSchemeMode = state.colorScheme
        if (colorSchemeMode != ColorScheme.AUTO) return

        val resolved = colorSchemeMode.resolve(newConfig.uiMode)
        if (resolved != lastResolvedColorScheme) {
            updateColorScheme(resolved)
        }
    }

    private fun subscribeToColorSchemeChanges() {
        colorSchemeJob?.cancel()
        colorSchemeJob = inAppMessagingManager.subscribeToAttribute(
            selector = { it.colorScheme }
        ) { colorScheme ->
            val resolved = colorScheme.resolve(context.resources.configuration.uiMode)
            post {
                if (resolved != lastResolvedColorScheme) {
                    updateColorScheme(resolved)
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun setup(configuration: EngineWebConfiguration) {
        val initialColorScheme = configuration.colorScheme
        lastResolvedColorScheme = initialColorScheme
        subscribeToColorSchemeChanges()
        synchronized(timerLock) {
            isAwaitingFirstRoute = false
            hasTimedOut = false
            setupTimeout()
        }
        elapsedTimer.start("Engine render for message: ${configuration.messageId}")
        val messageData = buildMap {
            put("options", configuration)
            if (configuration.capabilities.isNotEmpty()) put("capabilities", configuration.capabilities)
        }
        val jsonString = Gson().toJson(messageData)
        val messageUrl = "${state.environment.getGistRendererUrl()}/index.html"
        documentUrl = messageUrl
        logger.debug("Rendering message with URL: $messageUrl")
        webView?.let {
            it.settings.javaScriptEnabled = true
            // File and content access are disabled as defense-in-depth: the renderer only loads our
            // first-party HTTPS page (navigation is locked to that origin), so it never needs to read
            // local file:// or content:// resources. These default to false on API 30+ anyway.
            it.settings.allowFileAccess = false
            it.settings.allowContentAccess = false
            it.settings.domStorageEnabled = true
            it.settings.textZoom = 100
            it.setBackgroundColor(Color.TRANSPARENT)

            // The renderer can start before the owning Activity reaches RESUMED, especially while
            // a Compose tab transition is still settling. Attach the bridge before loadUrl so the
            // first document can bootstrap instead of waiting for a later lifecycle callback.
            engineWebViewInterface.attach(webView = it)
            if (!observeCurrentLifecycle()) {
                logger.debug("Lifecycle owner not found; keeping the renderer bridge attached")
            }

            it.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String?) {
                    val script = """
                        // Post the JSON message to the current frame's listeners
                        // Ensures internal JavaScript communication via window.addEventListener('message') remains functional
                        window.postMessage($jsonString, '*');

                        // Override window.parent.postMessage to route messages to the native Android interface
                        // This is necessary only for legacy message because WebView can only attach one native interface
                        // and we have already added it as ${EngineWebViewInterface.JAVASCRIPT_INTERFACE_NAME}.
                        window.parent.postMessage = function(message) {
                            window.${EngineWebViewInterface.JAVASCRIPT_INTERFACE_NAME}.postMessage(JSON.stringify(message));
                        }
                    """.trim()
                    view.evaluateJavascript(script) { result ->
                        logger.debug("JavaScript execution result: $result")
                    }
                    // If color scheme changed during page load (e.g. system theme toggled
                    // between loadUrl and onPageFinished), send the current value so it
                    // overrides the stale one baked into the initial options JSON.
                    val currentScheme = lastResolvedColorScheme
                    if (currentScheme != null && currentScheme != initialColorScheme) {
                        updateColorScheme(currentScheme)
                    }
                    lastSafeAreaInsets?.let { postSafeAreaInsets(it) }
                }

                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                    return !url.startsWith("https://code.gist.build")
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: SslError?
                ) {
                    // Cancel unconditionally, whatever the resource. Overriding this removes the
                    // platform default's cancel(), so the handler has to be resolved here or the
                    // request stays suspended, and we never continue past a certificate error.
                    handler?.cancel()

                    // Reporting is gated separately. This fires for every resource, so a bad
                    // certificate on an image would otherwise dismiss a renderable message. There
                    // is no WebResourceRequest here, so the document has to be identified by URL.
                    //
                    // We cannot lean on onReceivedError instead: Android only promises
                    // ERROR_FAILED_SSL_HANDSHAKE for non-recoverable SSL failures, while the
                    // recoverable ones — expired, untrusted, hostname mismatch — arrive here and
                    // nowhere else. Dropping this override made those surface as a 5s TIMEOUT.
                    val failedUrl = error?.url
                    if (failedUrl == null || failedUrl != documentUrl) return

                    reportFailure(
                        InAppMessageError(
                            reason = InAppMessageErrorReason.NETWORK,
                            detail = "SSL error loading the renderer",
                            code = error.primaryError
                        )
                    )
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    // Also fired per resource: a 404 on an image is not a message-level failure.
                    if (request?.isForMainFrame != true) return

                    reportFailure(
                        InAppMessageError(
                            reason = InAppMessageErrorReason.NETWORK,
                            detail = errorResponse?.reasonPhrase,
                            code = errorResponse?.statusCode
                        )
                    )
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    // Fired for every resource, not just the page — images, fonts, iframes. Only a
                    // main-frame failure means the message cannot render; reporting a subresource
                    // would dismiss a message that was otherwise fine.
                    if (request?.isForMainFrame != true) return

                    reportFailure(
                        InAppMessageError(
                            reason = InAppMessageErrorReason.NETWORK,
                            detail = error?.description?.toString(),
                            code = error?.errorCode
                        )
                    )
                }

                /**
                 * The WebView's renderer process died, so the message can never finish loading.
                 *
                 * Returning `true` is the point of overriding this: it tells the platform we have
                 * handled the loss. Without it the default behaviour kills the host app's process
                 * along with the renderer, so a message that crashes its renderer would take the
                 * whole app down. Before this the SDK had no override at all, which left a blank
                 * WebView and no failure callback.
                 */
                override fun onRenderProcessGone(
                    view: WebView?,
                    detail: RenderProcessGoneDetail?
                ): Boolean {
                    val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        detail?.didCrash()
                    } else {
                        null
                    }
                    // Tear the dead view down before reporting. The platform treats it as unusable
                    // once the renderer is gone, and normal teardown cannot do it: releaseResources()
                    // bails out while the view is still attached, and the modal path never calls it
                    // at all. Doing it here also makes the later stopLoading()/releaseResources()
                    // calls on the dismissal path no-ops, since webView is already null.
                    releaseCrashedWebView()
                    reportFailure(
                        InAppMessageError(
                            reason = InAppMessageErrorReason.WEB_VIEW_CRASHED,
                            detail = "WebView render process gone (didCrash: $didCrash)"
                        )
                    )
                    return true
                }
            }

            it.loadUrl(messageUrl)
        }
    }

    private fun setupTimeout(detail: String = "Engine did not bootstrap within ${TIMEOUT_DURATION}ms") = synchronized(timerLock) {
        val task = object : TimerTask() {
            override fun run() {
                // Only the current task may fire: a route load or a re-arm may have replaced or cleared it
                // after this run was already scheduled.
                val isCurrent = synchronized(timerLock) {
                    (timerTask === this && timer != null).also { if (it) hasTimedOut = true }
                }
                if (!isCurrent) return
                reportFailure(
                    InAppMessageError(
                        reason = InAppMessageErrorReason.TIMEOUT,
                        detail = detail
                    )
                )
                cleanupTimer()
            }
        }
        timerTask = task
        timer = Timer().also { it.schedule(task, TIMEOUT_DURATION) }
    }

    /**
     * Pauses the timeout timer when the app goes to background.
     * Cancels the timer but keeps timerTask as a signal that we need to restart on resume.
     */
    private fun pauseTimer() = synchronized(timerLock) {
        if (timer == null) return@synchronized
        logger.debug("Pausing timeout timer")
        timer?.cancel()
        timer?.purge()
        timer = null
        // Note: timerTask remains non-null as signal that we need to restart on resume
    }

    companion object {
        private const val TIMEOUT_DURATION = 5000L
    }

    override fun bootstrapped() {
        synchronized(timerLock) {
            cleanupTimer()
            // After a timeout the message is already failed, so there is no first route to wait for.
            if (!hasTimedOut) isAwaitingFirstRoute = true
        }
        listener?.bootstrapped()
    }

    override fun tap(name: String, action: String, system: Boolean) {
        listener?.tap(name, action, system)
    }

    override fun routeChanged(newRoute: String) {
        elapsedTimer.start("Engine render for message: $newRoute")
        listener?.routeChanged(newRoute)
    }

    override fun routeError(route: String) {
        listener?.routeError(route)
    }

    override fun routeLoaded(route: String) {
        val isStale = synchronized(timerLock) {
            if (!hasTimedOut) {
                isAwaitingFirstRoute = false
                cleanupTimer()
            }
            hasTimedOut
        }
        if (isStale) {
            // The timeout already failed this message; showing it now would revive a dismissed message.
            logger.debug("Ignoring route loaded after the load timed out: $route")
            return
        }
        elapsedTimer.end()
        listener?.routeLoaded(route)
    }

    override fun sizeChanged(width: Double, height: Double) {
        listener?.sizeChanged(width, height)
    }

    override fun error() {
        listener?.error()
    }

    override fun error(error: InAppMessageError) {
        reportFailure(error)
    }

    /**
     * Tears down a WebView whose render process has died.
     *
     * Separate from [releaseResources] on purpose. That path is for orderly teardown: it refuses to
     * run while the view is still attached, and it drives the WebView (stopLoading, then destroy) in
     * a way the platform no longer supports once the renderer is gone. Here the view is already
     * unusable, so the only safe actions are to detach it and destroy it — and it has to happen
     * while still attached, because that is the state a renderer crash leaves us in.
     */
    private fun releaseCrashedWebView() {
        colorSchemeJob?.cancel()
        colorSchemeJob = null
        cleanupTimer()

        val view = webView ?: return
        webView = null

        // Guarded step by step: the renderer is already gone, so any of these can throw and none of
        // them should stop the rest from running.
        runCatching { engineWebViewInterface.detach(webView = view) }
            .onFailure { logger.error("Error detaching JS interface from crashed WebView: ${it.message}") }
        runCatching { if (view.parent != null) removeView(view) }
            .onFailure { logger.error("Error removing crashed WebView from parent: ${it.message}") }
        runCatching { view.destroy() }
            .onFailure { logger.error("Error destroying crashed WebView: ${it.message}") }
    }

    /**
     * Single exit for every failure in this view: classify, then notify the listener.
     */
    private fun reportFailure(error: InAppMessageError) {
        // First failure wins, and the latch — not the cancel — is what makes that deterministic.
        // The bootstrap TimerTask runs independently of the WebView callbacks, so cancelling the
        // timer alone still races with a task that has already started. Without this the host could
        // be told NETWORK and then TIMEOUT about the same message, the second overwriting the real
        // cause. The compare-and-set has to be atomic because those callers are on different
        // threads; iOS can use a plain flag only because everything there is on the main thread.
        if (!hasReportedFailure.compareAndSet(false, true)) return
        cleanupTimer()

        val listener = this.listener
        if (listener == null) {
            // Nothing downstream will see this one, so it has to be logged here. The timeout timer
            // can still fire after the view is detached and the listener cleared.
            logger.error("In-app message failed with no listener attached: ${error.describeForLogs()}")
            return
        }
        // Deliberately not logged on this path: the controller logs the same failure straight after,
        // with the message id and route attached, so logging here too would double up on every one.
        listener.error(error)
    }

    /**
     * Fully cleans up the timeout timer.
     * Called when loading completes (success or timeout).
     * Nulls out both timer and timerTask to indicate we're no longer waiting for load.
     */
    private fun cleanupTimer() = synchronized(timerLock) {
        timerTask?.cancel()
        timerTask = null
        timer?.cancel()
        timer?.purge()
        timer = null
    }
}
