package io.customer.messaginginapp.state

import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.listeners.QueueFetchKey
import io.customer.messaginginapp.gist.data.model.InboxMessage
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.MessagePosition
import io.customer.messaginginapp.reservedactions.ReservedActionParser
import io.customer.messaginginapp.type.ColorScheme
import io.customer.messaginginapp.type.InAppMessageError

internal sealed class InAppMessagingAction {
    data class Initialize(val siteId: String, val dataCenter: String, val environment: GistEnvironment, val colorScheme: ColorScheme = ColorScheme.AUTO, val publicKey: String? = null) : InAppMessagingAction()
    data class SetMessageDisplayPaused(val paused: Boolean) : InAppMessagingAction()
    data class SetColorScheme(val colorScheme: ColorScheme) : InAppMessagingAction()
    data class SetPollingInterval(val interval: Long) : InAppMessagingAction()
    data class SetSseEnabled(val enabled: Boolean) : InAppMessagingAction()
    data class SetInboxEnabled(val enabled: Boolean) : InAppMessagingAction()
    data class SetPageRoute(val route: String) : InAppMessagingAction()
    data class LoadMessage(val message: Message, val position: MessagePosition? = null) : InAppMessagingAction()
    data class EmbedMessages(val messages: List<Message>) : InAppMessagingAction()
    data class ReconcileInlineMessages(
        val messages: List<Message>,
        val authoritativeMessages: List<Message>
    ) : InAppMessagingAction()
    data class SetInlineMessageViewAttached(val message: Message, val isAttached: Boolean) : InAppMessagingAction()
    data class SetUserIdentifier(val user: String) : InAppMessagingAction()
    data class SetAnonymousIdentifier(val anonymousId: String) : InAppMessagingAction()
    data class ProcessMessageQueue(
        val messages: List<Message>,
        val shouldReconcileInlineMessages: Boolean = true,
        val isSseSnapshot: Boolean = false,
        val expectedSseRevision: Long? = null,
        val streamKey: QueueFetchKey? = null
    ) : InAppMessagingAction()

    /**
     * Passes the queue through the middleware again, with the queue as it is when this action is processed.
     * It carries no messages, so a caller outside the store lock never writes back a queue it read earlier.
     */
    object ReprocessMessageQueue : InAppMessagingAction()
    data class ProcessInboxMessages(
        val messages: List<InboxMessage>,
        val fromCache: Boolean = false,
        val isSseSnapshot: Boolean = false,
        val expectedSseRevision: Long? = null,
        val streamKey: QueueFetchKey? = null
    ) : InAppMessagingAction()
    data class RestoreInboxMessage(val message: InboxMessage) : InAppMessagingAction()
    data class RecordFailedInboxDelete(val failedDelete: FailedInboxDelete) : InAppMessagingAction()
    object RetryFailedInboxDeletes : InAppMessagingAction()
    data class DisplayMessage(val message: Message) : InAppMessagingAction()
    data class DismissMessage(val message: Message, val shouldLog: Boolean = true, val viaCloseAction: Boolean = true) : InAppMessagingAction()
    data class ReportError(val message: String) : InAppMessagingAction()

    sealed class EngineAction {
        data class Tap(val message: Message, val route: String, val name: String, val action: String) : InAppMessagingAction() {
            /** The store logs every action. A reserved link can hold profile values, and the renderer can pass it as the name too. */
            override fun toString(): String {
                val reservedAction = ReservedActionParser.parse(action)
                return "Tap(message=$message, route=$route, name=${reservedAction ?: name}, action=${reservedAction ?: action})"
            }
        }
        data class MessageLoadingFailed(
            val message: Message,
            val error: InAppMessageError
        ) : InAppMessagingAction()
    }

    sealed class InboxAction(open val message: InboxMessage) : InAppMessagingAction() {
        data class UpdateOpened(override val message: InboxMessage, val opened: Boolean) : InboxAction(message)
        data class DeleteMessage(override val message: InboxMessage) : InboxAction(message)
        data class TrackClicked(override val message: InboxMessage, val actionName: String?, val actionValue: String? = null) : InboxAction(message)
    }

    data class ClearMessageQueue(
        val isContentEmpty: Boolean,
        val expectedSseRevision: Long? = null,
        val expectedSseInboxRevision: Long? = null
    ) : InAppMessagingAction()
    object Reset : InAppMessagingAction()
}

internal fun InAppMessagingAction.shouldMarkMessageAsShown(): Boolean {
    return when (this) {
        is InAppMessagingAction.DisplayMessage -> {
            // Mark the message as shown if it's not persistent
            !message.gistProperties.persistent
        }

        is InAppMessagingAction.DismissMessage -> {
            // Mark the message as shown if it's persistent and should be logged and dismissed via close action only
            message.gistProperties.persistent && shouldLog && viaCloseAction
        }

        else -> false
    }
}
