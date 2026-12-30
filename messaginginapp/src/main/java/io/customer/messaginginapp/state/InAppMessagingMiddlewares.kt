package io.customer.messaginginapp.state

import android.content.Intent
import com.google.gson.Gson
import io.customer.messaginginapp.di.anonymousMessageManager
import io.customer.messaginginapp.di.gistQueue
import io.customer.messaginginapp.di.hostWindowModalPresenter
import io.customer.messaginginapp.di.inAppMessagingManager
import io.customer.messaginginapp.di.inAppModuleConfig
import io.customer.messaginginapp.di.inAppSseLogger
import io.customer.messaginginapp.di.modalDisplayHold
import io.customer.messaginginapp.di.pendingQueuePassOnResume
import io.customer.messaginginapp.di.pollingLifecycleManager
import io.customer.messaginginapp.di.processLifecycleOwner
import io.customer.messaginginapp.di.pushPermissionController
import io.customer.messaginginapp.gist.data.listeners.QueueFetchKey
import io.customer.messaginginapp.gist.data.model.InboxMessage
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.isMessageAnonymous
import io.customer.messaginginapp.gist.data.model.matchesRoute
import io.customer.messaginginapp.gist.data.model.response.toLogString
import io.customer.messaginginapp.gist.presentation.GistListener
import io.customer.messaginginapp.gist.presentation.GistModalActivity
import io.customer.messaginginapp.gist.utilities.ModalMessageParser
import io.customer.messaginginapp.type.ModalPresentation
import io.customer.sdk.communication.Event
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.Logger
import io.customer.sdk.core.util.isProcessInForeground
import io.customer.sdk.events.Metric
import java.util.concurrent.atomic.AtomicBoolean
import org.reduxkotlin.Store
import org.reduxkotlin.middleware

/**
 * Middleware to log actions and state changes.
 */
internal fun loggerMiddleware() = middleware<InAppMessagingState> { store, next, action ->
    val logger = SDKComponent.logger
    logger.debug("Store: action: $action")
    logger.debug("Store: state before reducer: ${store.state}")

    // continue passing the original action down the middleware chain
    next(action)
}

/**
 * Middleware to log errors.
 */
internal fun errorLoggerMiddleware() = middleware<InAppMessagingState> { _, next, action ->
    val logger = SDKComponent.logger
    if (action is InAppMessagingAction.ReportError) {
        logger.error("Error: ${action.message}")
    }
    next(action)
}

/**
 * Middleware to handle gist logging for message.
 */
internal fun gistLoggingMessageMiddleware() = middleware<InAppMessagingState> { store, next, action ->
    val logger = SDKComponent.logger
    when (action) {
        is InAppMessagingAction.DismissMessage -> handleMessageDismissal(logger, store, action, next)
        is InAppMessagingAction.DisplayMessage -> handleMessageDisplay(logger, action, next)
        else -> next(action)
    }
}

private fun handleMessageDismissal(logger: Logger, store: Store<InAppMessagingState>, action: InAppMessagingAction.DismissMessage, next: (Any) -> Any) {
    // An anonymous message is recorded as dismissed only when the user dismissed it. A dismissal without
    // logging (skipped at display time, or a loading message cancelled by a route change) leaves it eligible,
    // as on iOS.
    if (action.shouldLog && action.message.isMessageAnonymous() && action.message.queueId != null) {
        logger.debug("Anonymous message dismissed: ${action.message.queueId}")
        try {
            SDKComponent.anonymousMessageManager.markAnonymousAsDismissed(action.message.queueId)
        } catch (e: Exception) {
            logger.debug("Failed to mark anonymous message as dismissed: ${e.message}")
        }
    }
    // Log message close only if message should be tracked as shown on dismiss action
    if (action.shouldMarkMessageAsShown()) {
        logger.debug("Persistent message dismissed, logging view for message: ${action.message}, shouldLog: ${action.shouldLog}, viaCloseAction: ${action.viaCloseAction}")
        SDKComponent.gistQueue.logView(action.message)
        logger.debug("Fetching in-app messages after message dismissal")

        // When SSE is enabled, this won't fetch messages
        SDKComponent.pollingLifecycleManager.fetchInAppMessages()
    } else {
        logger.debug("Message dismissed, not logging view for message: ${action.message}, shouldLog: ${action.shouldLog}, viaCloseAction: ${action.viaCloseAction}")
    }

    // Process the DismissMessage action first so the reducer can update shownMessageQueueIds
    // This ensures the dismissed message is properly marked as shown before processing the queue
    next(action)

    // After the dismissal is processed, dispatch ProcessMessageQueue to show the next message
    // The dismissed message will be filtered out by processMessages() since its queueId is now in shownMessageQueueIds
    // With SSE this always runs. When polling, the queue that is already fetched is the only source of the
    // next message, so it also runs, but only for dismissals that log a view. Dismissals with shouldLog = false
    // hand off to another screen (gist://showMessage, system actions) which must not be covered by a queued modal.
    if (!store.state.shouldUseSse && !action.shouldLog) return

    SDKComponent.inAppSseLogger.logTryDisplayNextMessageAfterDismissal()
    store.dispatch(
        InAppMessagingAction.ProcessMessageQueue(
            messages = store.state.messagesInQueue.toList(),
            shouldReconcileInlineMessages = false
        )
    )
}

private fun handleMessageDisplay(logger: Logger, action: InAppMessagingAction.DisplayMessage, next: (Any) -> Any) {
    // Handle anonymous message tracking
    if (action.message.isMessageAnonymous() && action.message.queueId != null) {
        logger.debug("Anonymous message displayed: ${action.message.queueId}")
        SDKComponent.anonymousMessageManager.markAnonymousAsSeen(action.message.queueId)
    }
    // Log message view only if message should be tracked as shown on display action
    if (action.shouldMarkMessageAsShown()) {
        logger.debug("Message shown, logging view for message: ${action.message}")
        SDKComponent.gistQueue.logView(action.message)
    } else {
        logger.debug("Persistent message shown, not logging view for message: ${action.message}")
    }
    next(action)
}

/**
 * Middleware to handle modal message display actions.
 */
internal fun displayModalMessageMiddleware() = middleware<InAppMessagingState> { store, next, action ->
    val logger = SDKComponent.logger
    val cancelled = store.state.cancelledInstanceIds
    when {
        action is InAppMessagingAction.LoadMessage -> handleModalMessageDisplay(logger, store, action, next)
        action is InAppMessagingAction.DisplayMessage && action.message.instanceId in cancelled -> Unit
        action is InAppMessagingAction.EngineAction.MessageLoadingFailed && action.message.instanceId in cancelled -> Unit
        action is InAppMessagingAction.DismissMessage && action.message.instanceId in cancelled -> Unit
        action is InAppMessagingAction.DisplayMessage && isStaleModalDisplay(store.state.modalMessageState, action.message) -> {
            // A route can finish loading after its message was dismissed (for example by the load timeout) or
            // replaced. Reporting it as displayed would mark a message with no view as on screen, log a view
            // for it, and block every later modal until the app restarts.
            logger.debug("Ignoring display of ${action.message.queueId}: modal state is ${store.state.modalMessageState}")
        }
        action is InAppMessagingAction.DisplayMessage && shouldSkipPushPrimerAtDisplay(action.message) -> {
            // The queue pass already applied the skip rule, but the permission can change while the message
            // loads, for example when the user answers the system prompt that an earlier primer opened. The
            // display is not reported, so no view is logged, and the message is closed without a metric. It
            // stays queued, like a message the queue pass skips.
            logger.debug("Not displaying ${action.message.queueId}: the push primer skip rule applies at display time")
            store.dispatch(InAppMessagingAction.DismissMessage(message = action.message, shouldLog = false))
        }
        else -> next(action)
    }
}

/** The skip rule again, right before a modal shows. Embedded messages are never skipped, as in the queue pass. */
private fun shouldSkipPushPrimerAtDisplay(message: Message): Boolean =
    !message.isEmbedded && SDKComponent.pushPermissionController.shouldSkip(message)

/**
 * A modal's display is stale when the store no longer shows that message: it was dismissed, or another
 * message is loading or displayed. Initial passes, as does a message without a queue id, which the
 * reducer ignores anyway.
 */
private fun isStaleModalDisplay(state: ModalMessageState, message: Message): Boolean {
    if (message.isEmbedded || message.queueId == null) return false
    return when (state) {
        ModalMessageState.Initial -> false
        is ModalMessageState.Loading -> state.message.queueId != message.queueId
        is ModalMessageState.Displayed -> state.message.queueId != message.queueId
        is ModalMessageState.Dismissed -> true
    }
}

private fun handleModalMessageDisplay(logger: Logger, store: Store<InAppMessagingState>, action: InAppMessagingAction.LoadMessage, next: (Any) -> Any) {
    // A reserved action sent the user to the system prompt or the notification settings. The message stays
    // queued, with the state unchanged, and the hold passes the queue again once the user is back in the app.
    if (SDKComponent.modalDisplayHold.isHeld) {
        logger.debug("Not showing message: ${action.message.queueId}, the user is on a screen a reserved action opened. It stays queued until the app is back in the foreground")
        return
    }
    // A modal needs a visible app. A process that was started without UI (for example by a push, a
    // worker, or an accessibility or keyboard service) must not launch an activity from the background:
    // the OS may block it, which would leave the modal state stuck in Loading, or allow it and show a
    // modal over another app. The action is not forwarded, so the state stays unchanged and the message
    // stays queued until the next queue pass after the app returns to the foreground.
    // The process lifecycle still reports the app as started for about 700 ms after the last activity
    // paused, so an activity must also be resumed: the launch in that window is blocked by the OS or
    // opens the modal over the launcher.
    // An overlay-only process reports IMPORTANCE_VISIBLE without an activity, so visible does not pass here.
    if (!isProcessInForeground(SDKComponent.processLifecycleOwner.lifecycle, countVisibleAsForeground = false, requireResumedActivity = true)) {
        logger.debug("Not showing message: ${action.message.queueId}, app has no started UI. It stays queued until the app is in the foreground")
        processQueueOnNextResume()
        return
    }
    if (store.state.modalMessageState !is ModalMessageState.Displayed) {
        val context = SDKComponent.android().applicationContext
        logger.debug("Showing message: ${action.message} with position: ${action.position} and context: $context")

        // A host whose activity is singleInstance cannot hold a second activity in its task (MBL-2812).
        // Hosts that choose HOST_WINDOW get the modal in their own window. The default keeps the activity.
        if (SDKComponent.inAppModuleConfig.modalPresentation == ModalPresentation.HOST_WINDOW) {
            logger.debug("Showing message in the host window: ${action.message.queueId}")
            // Reduce first: the presenter only shows a message the store reports as loading.
            next(action)
            SDKComponent.hostWindowModalPresenter.present(action.message, action.position ?: action.message.gistProperties.position)
            return
        }

        val intent = GistModalActivity.newIntent(context).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(ModalMessageParser.EXTRA_IN_APP_MESSAGE, Gson().toJson(action.message))
            putExtra(ModalMessageParser.EXTRA_IN_APP_MODAL_POSITION, action.position?.toString())
        }
        context.startActivity(intent)
        next(action)
    } else {
        next(InAppMessagingAction.ReportError("A message is already being shown or cancelled"))
    }
}

/** Whether a queue pass is already waiting for the next resumed activity. See [processQueueOnNextResume]. */
internal class PendingQueuePassOnResume {
    val pending = AtomicBoolean(false)
}

/**
 * A message that the display gate held back stays in the queue, and nothing else is guaranteed to look at
 * the queue again: a poll tick or a screen change may be far away, and with SSE a server event may never
 * come. Pass the queue through the middleware once more as soon as an activity resumes, which is when the
 * gate lets a modal through. One pass is pending at a time, however many messages were held back.
 *
 * It waits on the resume hook, not on the lifecycle event flow, which drops an event when a collector is
 * still busy with the previous one.
 */
private fun processQueueOnNextResume() {
    val pendingPass = SDKComponent.pendingQueuePassOnResume.pending
    if (!pendingPass.compareAndSet(false, true)) return
    SDKComponent.activityLifecycleCallbacks.runOnNextResume {
        pendingPass.set(false)
        SDKComponent.logger.debug("An activity resumed, processing the messages that were held back")
        // Through the manager, which takes the store lock. This runs on a background thread, and the store
        // captured by the middleware is the inner one without the lock.
        SDKComponent.inAppMessagingManager.dispatch(InAppMessagingAction.ReprocessMessageQueue)
    }
}

/**
 * Middleware to handle route change actions.
 */
internal fun routeChangeMiddleware() = middleware<InAppMessagingState> { store, next, action ->
    val logger = SDKComponent.logger

    if (action is InAppMessagingAction.SetPageRoute) {
        // update the current route
        next(action)

        // cancel the current message if the route rule does not match
        val currentMessage = when (val currentMessageState = store.state.modalMessageState) {
            is ModalMessageState.Displayed -> currentMessageState.message
            is ModalMessageState.Loading -> currentMessageState.message
            else -> null
        }

        // if there is no active message or the message route matches the current route, continue
        if (currentMessage != null) {
            val currentMessageRouteRule = currentMessage.gistProperties.routeRule
            val isCurrentMessageRouteAllowedOnNewRoute = currentMessageRouteRule == null || runCatching { currentMessageRouteRule.toRegex().matches(action.route) }.getOrNull() ?: true
            if (!isCurrentMessageRouteAllowedOnNewRoute) {
                logger.debug("Dismissing message: ${currentMessage.queueId} because route does not match current route: ${action.route}")
                store.dispatch(InAppMessagingAction.DismissMessage(message = currentMessage, shouldLog = false))
            }
        }

        // process the messages in the queue to check if there is a message to be shown
        store.dispatch(
            InAppMessagingAction.ProcessMessageQueue(
                messages = store.state.messagesInQueue.toList(),
                shouldReconcileInlineMessages = false
            )
        )
    } else {
        next(action)
    }
}

/**
 * Middleware to process messages in the queue.
 */
internal fun processMessages() = middleware<InAppMessagingState> { store, next, action ->
    if (action is InAppMessagingAction.SetMessageDisplayPaused) {
        if (store.state.messageDisplayPaused == action.paused) return@middleware store.state
        next(action)
        if (!action.paused) store.dispatch(InAppMessagingAction.ReprocessMessageQueue)
        return@middleware store.state
    }
    if (action is InAppMessagingAction.ReprocessMessageQueue) {
        // Runs inside the store lock, so the queue read here is the one a concurrent clear or reset leaves
        store.dispatch(
            InAppMessagingAction.ProcessMessageQueue(
                messages = store.state.messagesInQueue.toList(),
                shouldReconcileInlineMessages = false
            )
        )
        return@middleware store.state
    }
    if (action is InAppMessagingAction.ProcessMessageQueue) {
        // A stream opened before a reset can still deliver a snapshot; it belongs to the previous identity.
        if (action.streamKey != null && action.streamKey != QueueFetchKey.from(store.state)) {
            return@middleware store.state
        }
        // A live SSE snapshot wins over an HTTP response requested before it arrived.
        if (action.expectedSseRevision != null && action.expectedSseRevision != store.state.sseMessageRevision) {
            return@middleware store.state
        }
        val notShownMessages = action.messages
            .mapNotNull { message ->
                when {
                    message.queueId == null || message.queueId in store.state.shownMessageQueueIds -> null
                    // The retry of a cancelled load is an instance of its own, so late results of the old one can't count for it.
                    message.instanceId in store.state.cancelledInstanceIds -> message.copy()
                    else -> message
                }
            }
            .distinctBy(Message::queueId)
            .sortedWith(compareBy(nullsLast()) { it.priority })

        val modalMessages = notShownMessages.filter { it.gistProperties.elementId == null }
            // A push permission message the user no longer needs stays queued, unlogged, and is decided
            // again on the next pass (for example after a change in Settings).
            .filterNot { SDKComponent.pushPermissionController.shouldSkip(it) }
        val inlineMessages = notShownMessages.filter { it.gistProperties.elementId != null }

        val isCurrentMessageDisplaying = store.state.modalMessageState is ModalMessageState.Displayed
        val isCurrentMessageBeingProcessed = store.state.modalMessageState is ModalMessageState.Loading

        // update the state with the messages in the queue that are not shown
        // because in the next steps we will check if there is a message to be shown and display them
        next(
            InAppMessagingAction.ProcessMessageQueue(
                messages = notShownMessages,
                isSseSnapshot = action.isSseSnapshot
            )
        )

        // Reconcile all route-eligible inline messages before notifying views. This both adds newly
        // available elements and removes stale ready states from earlier queue snapshots.
        val availableInlineMessages = inlineMessages
            .filter { it.matchesRoute(store.state.currentRoute) }
            .distinctBy(Message::embeddedElementId)

        if (action.shouldReconcileInlineMessages) {
            store.dispatch(
                InAppMessagingAction.ReconcileInlineMessages(
                    messages = availableInlineMessages,
                    authoritativeMessages = action.messages.filter { it.isEmbedded }
                )
            )
        }

        // Handle embedded messages
        val inLineMessagesToBeShown = availableInlineMessages
            .filter { message ->
                // Ensure no duplicate embedded messages for the same elementId in the active state
                val elementId = message.gistProperties.elementId ?: return@filter true
                val existingState = store.state.queuedInlineMessagesState.getMessage(elementId)
                existingState !is InlineMessageState.Embedded
            }

        if (inLineMessagesToBeShown.isNotEmpty()) {
            store.dispatch(InAppMessagingAction.EmbedMessages(inLineMessagesToBeShown))
        }

        // Handle modal messages
        if (store.state.messageDisplayPaused) return@middleware store.state
        val modalMessageToBeShown = modalMessages.firstOrNull { it.matchesRoute(store.state.currentRoute) }

        if (modalMessageToBeShown != null && !isCurrentMessageDisplaying && !isCurrentMessageBeingProcessed) {
            // Load the message to be shown
            store.dispatch(InAppMessagingAction.LoadMessage(modalMessageToBeShown))
        } else {
            // Handle the case where no message matches the criteria.
            // This might involve logging, dispatching another action, or simply doing nothing.
            SDKComponent.logger.debug("No message matched the criteria.")
        }
    } else {
        // Continue passing the original action down the middleware chain
        next(action)
    }
}

/**
 * Middleware for processing inbox messages and inbox-related actions.
 * Deduplicates messages by queueId and syncs InboxAction updates to the server.
 */
internal fun processInboxMessages() = middleware<InAppMessagingState> { store, next, action ->
    when (action) {
        is InAppMessagingAction.ProcessInboxMessages -> {
            if (action.messages.isNotEmpty()) {
                // Deduplicate by queueId - keep first occurrence of each unique queueId.
                // NOTE: tombstone filtering (suppressing server-echoed, just-dismissed messages) and
                // tombstone pruning (forgetting a tombstone once the server's list no longer contains
                // it) are intentionally NOT done here — both decisions need the RAW incoming list
                // compared against prior state, so they live solely in the reducer
                // (InAppMessageReducer.kt). Filtering here would hide tombstoned ids from the reducer
                // and cause it to prune tombstones prematurely.
                val uniqueMessages = action.messages.distinctBy(InboxMessage::queueId)
                next(action.copy(messages = uniqueMessages))
            } else {
                next(action)
            }
        }

        is InAppMessagingAction.RetryFailedInboxDeletes -> {
            // Taken under the store lock, so a retry still in flight is never sent twice
            val failedDeletes = store.state.failedInboxDeletes.values.filterNot(FailedInboxDelete::inFlight)
            next(action)
            failedDeletes.forEach(SDKComponent.gistQueue::retryDelete)
        }

        is InAppMessagingAction.InboxAction -> {
            val logger = SDKComponent.logger
            val queueId = action.message.queueId
            val currentMessage = store.state.inboxMessages.find { it.queueId == queueId }

            // Only proceed if message exists in state
            if (currentMessage == null) {
                logger.debug("Skipping inbox message update for ${action.message.toLogString()} - message not found in state")
            } else {
                // Handle all inbox related actions
                when (action) {
                    is InAppMessagingAction.InboxAction.UpdateOpened -> {
                        // Only proceed if state is actually changing
                        if (currentMessage.opened == action.opened) {
                            logger.debug("Skipping inbox message update for ${currentMessage.toLogString()} - already in desired state (opened=${action.opened})")
                        } else {
                            // Call API to update opened status on server using current message from state
                            SDKComponent.gistQueue.logOpenedStatus(currentMessage, action.opened)

                            // Track metric when transitioning from unopened to opened
                            if (action.opened) {
                                logger.debug("Inbox message opened: ${currentMessage.toLogString()}")
                                currentMessage.deliveryId?.let { deliveryId ->
                                    SDKComponent.eventBus.publish(
                                        Event.TrackInAppMetricEvent(
                                            deliveryID = deliveryId,
                                            event = Metric.Opened
                                        )
                                    )
                                }
                            }
                        }
                    }

                    is InAppMessagingAction.InboxAction.DeleteMessage -> {
                        // Call API to delete message on server
                        logger.debug("Deleting inbox message: ${currentMessage.toLogString()}")
                        SDKComponent.gistQueue.logDeleted(currentMessage)
                    }

                    is InAppMessagingAction.InboxAction.TrackClicked -> {
                        // Track click metric for analytics via the generic "Report Delivery Event"
                        // (metric: clicked), carrying the action name AND value to match web — the CDP
                        // backend renders it as "Clicked Inbox Message" for an inbox delivery.
                        // Omit empty name/value so a value-less action doesn't emit `actionValue: ""`
                        // — web omits the field entirely when there is no value.
                        val params = buildMap {
                            action.actionName?.takeIf { it.isNotEmpty() }?.let { put("actionName", it) }
                            action.actionValue?.takeIf { it.isNotEmpty() }?.let { put("actionValue", it) }
                        }

                        logger.debug("Inbox message clicked: ${currentMessage.toLogString()}")
                        currentMessage.deliveryId?.let { deliveryId ->
                            SDKComponent.eventBus.publish(
                                Event.TrackInAppMetricEvent(
                                    deliveryID = deliveryId,
                                    event = Metric.Clicked,
                                    params = params
                                )
                            )
                        }
                    }
                }
            }

            // Always pass action to reducer to update local state
            next(action)
        }

        else -> next(action)
    }
}

/**
 * Middleware to handle Gist listener actions.
 *
 * @param gistListener The Gist listener.
 */
internal fun gistListenerMiddleware(gistListener: GistListener?) = middleware<InAppMessagingState> { _, next, action ->
    when (action) {
        is InAppMessagingAction.EmbedMessages -> {
            for (message in action.messages) {
                message.embeddedElementId?.let { elementId ->
                    gistListener?.embedMessage(message, elementId)
                }
            }
        }

        is InAppMessagingAction.DisplayMessage -> {
            gistListener?.onMessageShown(action.message)
        }

        is InAppMessagingAction.DismissMessage -> {
            gistListener?.onMessageDismissed(action.message)
        }

        is InAppMessagingAction.EngineAction.MessageLoadingFailed -> {
            gistListener?.onError(action.message, action.error)
        }

        is InAppMessagingAction.EngineAction.Tap -> {
            gistListener?.onAction(action.message, action.route, action.action, action.name)
        }
    }
    next(action)
}
