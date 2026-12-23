package io.customer.messaginginapp.state

import io.customer.messaginginapp.gist.data.listeners.QueueFetchKey
import io.customer.sdk.core.di.SDKComponent
import java.util.UUID
import org.reduxkotlin.Reducer

internal val inAppMessagingReducer: Reducer<InAppMessagingState> = { state, action ->
    val newState = when (action) {
        is InAppMessagingAction.Initialize ->
            state.copy(
                siteId = action.siteId,
                publicKey = action.publicKey,
                dataCenter = action.dataCenter,
                environment = action.environment,
                colorScheme = action.colorScheme,
                sessionId = UUID.randomUUID().toString()
            )

        is InAppMessagingAction.SetColorScheme ->
            state.copy(colorScheme = action.colorScheme)

        is InAppMessagingAction.SetPageRoute ->
            state.copy(currentRoute = action.route)

        is InAppMessagingAction.SetUserIdentifier ->
            state.copy(userId = action.user)

        is InAppMessagingAction.SetAnonymousIdentifier ->
            state.copy(anonymousId = action.anonymousId)

        is InAppMessagingAction.SetUserJwt ->
            state.copy(userJwt = action.userJwt)

        is InAppMessagingAction.UserJwtRejected ->
            // A rejection of a request made for another user or JWT than the one in effect is stale.
            if (action.rejection.userId == state.userId && action.rejection.token == state.activeUserJwt) {
                state.copy(userJwtRejection = action.rejection)
            } else {
                state
            }

        is InAppMessagingAction.ClearMessageQueue -> {
            // A 204 empties the inbox, unless an SSE inbox snapshot arrived after it was requested.
            val clearsInbox = action.isContentEmpty && action.expectedSseInboxRevision.let { it == null || it == state.sseInboxRevision }
            val inboxState = if (clearsInbox) state.copy(inboxMessages = emptySet(), failedInboxDeletes = emptyMap()) else state
            if (action.expectedSseRevision != null && action.expectedSseRevision != state.sseMessageRevision) {
                // The in-app HTTP response is older than an SSE snapshot.
                inboxState
            } else if (action.isContentEmpty) {
                // A no-content (HTTP 204) response is authoritative for messages that have not
                // been displayed. Keep an actively embedded message until dismissal or view
                // release, shown queue IDs so stale data cannot redisplay it, and inbox deletion
                // tombstones until Reset so a stale poll cannot resurrect deleted inbox content.
                inboxState.copy(
                    queuedInlineMessagesState = state.queuedInlineMessagesState.reconcileMessages(
                        messages = emptyList(),
                        authoritativeMessages = emptyList(),
                        shownMessageQueueIds = state.shownMessageQueueIds,
                        currentRoute = state.currentRoute
                    ),
                    messagesInQueue = emptySet()
                )
            } else {
                // A failed poll or an uncached 304 is not authoritative. Retain inline messages so
                // a message that was not eligible for the previous route can still become
                // available after a route change. Modal messages keep their existing clear-on-
                // failure behavior, and inbox messages remain available as stale content.
                state.copy(messagesInQueue = state.messagesInQueue.filter { it.isEmbedded }.toSet())
            }
        }

        is InAppMessagingAction.ProcessMessageQueue ->
            state.copy(
                messagesInQueue = action.messages.toSet(),
                sseMessageRevision = state.sseMessageRevision + if (action.isSseSnapshot) 1 else 0
            )

        is InAppMessagingAction.ProcessInboxMessages -> if (
            (action.expectedSseRevision != null && action.expectedSseRevision != state.sseInboxRevision) ||
            (action.streamKey != null && action.streamKey != QueueFetchKey.from(state))
        ) {
            // A queue response requested before the latest SSE inbox snapshot, or a previous user's stream.
            state
        } else {
            // Drop any server-echoed message the user already dismissed locally (eventual
            // consistency / cached /queue can resurrect a just-deleted message). At the same time,
            // prune tombstones the server has caught up on: a tombstoned id that is NOT in the
            // incoming list is safe to forget, so a future legitimate re-delivery is not suppressed.
            val incomingIds = action.messages.mapTo(HashSet()) { it.queueId }
            // Only a NON-EMPTY poll is authoritative enough to prune tombstones. An empty/transient
            // response (momentary empty, cache miss) carries no "server forgot this id" signal, so
            // keep all tombstones then — otherwise a later poll re-echoing a dismissed id would
            // resurrect it (the very bug the tombstone prevents).
            // A replayed (cached) body leaves out messages deleted here, even ones the server still
            // has, so it can't prune them either.
            val retainedTombstones = if (incomingIds.isEmpty() || action.fromCache) {
                state.deletedInboxMessageIds
            } else {
                state.deletedInboxMessageIds.intersect(incomingIds)
            }
            val filteredMessages = action.messages
                .filterNot { it.queueId in retainedTombstones }
                .toSet()
            state.copy(
                inboxMessages = filteredMessages,
                sseInboxRevision = state.sseInboxRevision + if (action.isSseSnapshot) 1 else 0,
                deletedInboxMessageIds = retainedTombstones,
                failedInboxDeletes = when {
                    action.fromCache -> state.failedInboxDeletes
                    // Don't retry or restore after an empty list
                    incomingIds.isEmpty() -> emptyMap()
                    else -> state.failedInboxDeletes.filterKeys(retainedTombstones::contains)
                }
            )
        }

        is InAppMessagingAction.InboxAction.UpdateOpened -> {
            // Update opened status for given message
            val queueId = action.message.queueId
            val updatedMessages = state.inboxMessages.map { message ->
                if (message.queueId == queueId) {
                    message.copy(opened = action.opened)
                } else {
                    message
                }
            }.toSet()
            state.copy(inboxMessages = updatedMessages)
        }

        is InAppMessagingAction.InboxAction.DeleteMessage -> {
            // Remove deleted message from state and record a tombstone so a subsequent poll whose
            // /queue response still echoes this (already deleted) message cannot resurrect it.
            val queueId = action.message.queueId
            val updatedMessages = state.inboxMessages.filterNot {
                it.queueId == queueId
            }.toSet()
            state.copy(
                inboxMessages = updatedMessages,
                deletedInboxMessageIds = state.deletedInboxMessageIds + queueId
            )
        }

        is InAppMessagingAction.RestoreInboxMessage -> {
            // Skip if a reset or newer poll already dropped it
            val queueId = action.message.queueId
            if (queueId in state.failedInboxDeletes) {
                state.copy(
                    inboxMessages = state.inboxMessages + action.message,
                    deletedInboxMessageIds = state.deletedInboxMessageIds - queueId,
                    failedInboxDeletes = state.failedInboxDeletes - queueId
                )
            } else {
                state
            }
        }

        is InAppMessagingAction.RecordFailedInboxDelete -> {
            val queueId = action.failedDelete.message.queueId
            val isPending = if (action.failedDelete.retries == 0) queueId in state.deletedInboxMessageIds else queueId in state.failedInboxDeletes
            if (isPending) {
                state.copy(failedInboxDeletes = state.failedInboxDeletes + (queueId to action.failedDelete))
            } else {
                state
            }
        }

        is InAppMessagingAction.RetryFailedInboxDeletes ->
            state.copy(failedInboxDeletes = state.failedInboxDeletes.mapValues { it.value.copy(inFlight = true) })

        is InAppMessagingAction.InboxAction.TrackClicked ->
            state // No state changes for tap action

        is InAppMessagingAction.SetPollingInterval ->
            state.copy(pollInterval = action.interval)

        is InAppMessagingAction.SetSseEnabled ->
            state.copy(sseEnabled = action.enabled)

        is InAppMessagingAction.SetInboxEnabled ->
            state.copy(isInboxEnabled = action.enabled)

        is InAppMessagingAction.EngineAction.MessageLoadingFailed -> state.withMessageDismissed(
            message = action.message,
            shouldMarkAsShown = false
        )

        is InAppMessagingAction.LoadMessage ->
            state.copy(modalMessageState = ModalMessageState.Loading(action.message))

        is InAppMessagingAction.Reset -> state.copy(
            userId = null,
            anonymousId = null,
            currentRoute = null,
            sessionId = UUID.randomUUID().toString(),
            modalMessageState = ModalMessageState.Initial,
            queuedInlineMessagesState = QueuedInlineMessagesState(),
            messagesInQueue = emptySet(),
            sseMessageRevision = state.sseMessageRevision + 1,
            inboxMessages = emptySet(),
            sseInboxRevision = state.sseInboxRevision + 1,
            deletedInboxMessageIds = emptySet(),
            failedInboxDeletes = emptyMap(),
            shownMessageQueueIds = emptySet(),
            sseEnabled = false,
            isInboxEnabled = false,
            // Identify and logout reach in-app after the app's own calls, so a JWT the app has already
            // handed over for the next user survives the reset of the previous one.
            userJwt = state.userJwt?.takeIf { it.userId != state.userId },
            userJwtRejection = null
        )

        is InAppMessagingAction.EmbedMessages -> {
            // Handling embedding messages in a single loop for better performance
            val newEmbeddedMessagesState = action.messages.fold(state.queuedInlineMessagesState) { accState, message ->
                message.embeddedElementId?.let { elementId ->
                    accState.addMessage(message, elementId)
                } ?: accState
            }
            state.copy(queuedInlineMessagesState = newEmbeddedMessagesState)
        }

        is InAppMessagingAction.ReconcileInlineMessages -> state.copy(
            queuedInlineMessagesState = state.queuedInlineMessagesState.reconcileMessages(
                messages = action.messages,
                authoritativeMessages = action.authoritativeMessages,
                shownMessageQueueIds = state.shownMessageQueueIds,
                currentRoute = state.currentRoute
            )
        )

        is InAppMessagingAction.SetInlineMessageViewAttached -> {
            action.message.queueId?.let { queueId ->
                state.copy(
                    queuedInlineMessagesState = state.queuedInlineMessagesState.setMessageViewAttached(
                        queueId = queueId,
                        isAttached = action.isAttached
                    )
                )
            } ?: state
        }

        is InAppMessagingAction.DisplayMessage -> {
            action.message.queueId?.let { queueId ->
                // If the message should be tracked shown when it is displayed, add the queueId to shownMessageQueueIds.
                val shownMessageQueueIds = if (action.shouldMarkMessageAsShown()) {
                    state.shownMessageQueueIds + queueId
                } else {
                    state.shownMessageQueueIds
                }

                // Remove the message from the queue
                val filteredQueue = state.messagesInQueue.filterNot { it.queueId == queueId }.toSet()

                if (action.message.isEmbedded) {
                    // Update embedded message state
                    val elementId = action.message.embeddedElementId ?: ""
                    state.withUpdatedEmbeddedMessage(
                        queueId = queueId,
                        newState = InlineMessageState.Embedded(action.message, elementId),
                        shownMessageQueueIds = shownMessageQueueIds,
                        messagesInQueue = filteredQueue
                    )
                } else {
                    // Update modal message state
                    state.copy(
                        modalMessageState = ModalMessageState.Displayed(action.message),
                        shownMessageQueueIds = shownMessageQueueIds,
                        messagesInQueue = filteredQueue
                    )
                }
            } ?: state
        }

        is InAppMessagingAction.DismissMessage -> state.withMessageDismissed(
            message = action.message,
            shouldMarkAsShown = action.shouldMarkMessageAsShown()
        )

        is InAppMessagingAction.EngineAction.Tap ->
            state // No state changes for tap action

        is InAppMessagingAction.ReportError ->
            state // No state changes for error reporting

        else -> {
            // Log unexpected action for debugging
            SDKComponent.logger.debug("Unhandled action received: $action")
            state
        }
    }

    // Log state changes
    val changes = state.diff(newState)
    if (changes.isNotEmpty()) {
        SDKComponent.logger.debug("Store: state changes after action:")
        for ((property, values) in changes) {
            SDKComponent.logger.debug("  $property: ${values.first} -> ${values.second}")
        }
    } else {
        SDKComponent.logger.debug("Store: no state changes after action")
    }

    newState
}
