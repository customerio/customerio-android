package io.customer.messaginginapp.state

import io.customer.messaginginapp.gist.GistEnvironment
import io.customer.messaginginapp.gist.data.model.InboxMessage
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.matchesRoute
import io.customer.messaginginapp.type.ColorScheme

internal data class InAppMessagingState(
    val siteId: String = "",
    // Public (pk_) API key, used instead of siteId to authenticate in-app requests when set
    val publicKey: String? = null,
    val dataCenter: String = "",
    val environment: GistEnvironment = GistEnvironment.PROD,
    val colorScheme: ColorScheme = ColorScheme.AUTO,
    val pollInterval: Long = 600_000L,
    val userId: String? = null,
    val anonymousId: String? = null,
    val currentRoute: String? = null,
    val sessionId: String = "",
    val modalMessageState: ModalMessageState = ModalMessageState.Initial,
    val queuedInlineMessagesState: QueuedInlineMessagesState = QueuedInlineMessagesState(),
    val messagesInQueue: Set<Message> = emptySet(),
    // Distinguishes a live SSE queue snapshot from an older HTTP fetch still in flight.
    val sseMessageRevision: Long = 0,
    val inboxMessages: Set<InboxMessage> = emptySet(),
    // Same as sseMessageRevision, for inboxMessages.
    val sseInboxRevision: Long = 0,
    // Client-side tombstones: queueIds of inbox messages the user dismissed locally. A subsequent
    // poll's /queue response can still echo a just-deleted message (eventual consistency / cached
    // queue), which would otherwise resurrect it. We filter incoming messages against this set, and
    // prune a tombstone once the server list no longer contains it (server has caught up).
    val deletedInboxMessageIds: Set<String> = emptySet(),
    // Rejected deletes, retried after the next successful queue fetch
    val failedInboxDeletes: Map<String, FailedInboxDelete> = emptyMap(),
    val shownMessageQueueIds: Set<String> = emptySet(),
    val sseEnabled: Boolean = false,
    // Visual inbox enablement gate, driven by the X-CIO-Inbox-Enabled response header.
    // The UI observes this flag to decide whether to surface the visual inbox.
    val isInboxEnabled: Boolean = false,
    val userJwt: UserJwt? = null,
    // The JWT Gist last rejected for a user. Fetches pause while it is still the one in effect.
    val userJwtRejection: UserJwtRejection? = null
) {
    /**
     * The JWT to send, which is only the one handed over for the user identified now. A JWT handed
     * over for a user who isn't identified yet waits until they are.
     */
    val activeUserJwt: String?
        get() = userJwt?.takeIf { it.userId == userId }?.token

    val isPausedByUserJwtRejection: Boolean
        get() = userJwtRejection != null && userJwtRejection.userId == userId && userJwtRejection.token == activeUserJwt

    /**
     * Returns true if the user is identified (has a non-empty userId set).
     * Anonymous users (with only anonymousId or empty userId) are not considered identified.
     * SSE should only be enabled for identified users.
     */
    val isUserIdentified: Boolean
        get() = !userId.isNullOrEmpty()

    /**
     * Returns true if SSE should be used for fetching messages.
     * SSE is only active when BOTH conditions are met:
     * 1. SSE flag is enabled (from server header)
     * 2. User is identified (has userId set)
     *
     * When this returns false, polling should be used instead.
     */
    val shouldUseSse: Boolean
        get() = sseEnabled && isUserIdentified

    override fun toString(): String = buildString {
        append("InAppMessagingState(")
        append("siteId='$siteId',\n")
        append("dataCenter='$dataCenter',\n")
        append("environment=$environment,\n")
        append("colorScheme=$colorScheme,\n")
        append("pollInterval=$pollInterval,\n")
        append("userId=$userId,\n")
        append("anonymousId=$anonymousId,\n")
        append("currentRoute=$currentRoute,\n")
        append("sessionId='$sessionId',\n")
        append("modalMessageState=$modalMessageState,\n")
        append("embeddedMessagesState=$queuedInlineMessagesState,\n")
        append("messagesInQueue=${messagesInQueue.map(Message::queueId)},\n")
        append("sseMessageRevision=$sseMessageRevision,\n")
        append("inboxMessages=${inboxMessages.map(InboxMessage::deliveryId)},\n")
        append("sseInboxRevision=$sseInboxRevision,\n")
        append("deletedInboxMessageIds=$deletedInboxMessageIds,\n")
        append("failedInboxDeletes=${failedInboxDeletes.keys},\n")
        append("shownMessageQueueIds=$shownMessageQueueIds,\n")
        append("sseEnabled=$sseEnabled,\n")
        append("isInboxEnabled=$isInboxEnabled,\n")
        append("userJwt=$userJwt,\n")
        append("isPausedByUserJwtRejection=$isPausedByUserJwtRejection)")
    }

    fun diff(other: InAppMessagingState): Map<String, Pair<Any?, Any?>> {
        return buildMap {
            if (siteId != other.siteId) put("siteId", siteId to other.siteId)
            if (dataCenter != other.dataCenter) put("dataCenter", dataCenter to other.dataCenter)
            if (environment != other.environment) put("environment", environment to other.environment)
            if (colorScheme != other.colorScheme) put("colorScheme", colorScheme to other.colorScheme)
            if (pollInterval != other.pollInterval) put("pollInterval", pollInterval to other.pollInterval)
            if (userId != other.userId) put("userId", userId to other.userId)
            if (anonymousId != other.anonymousId) put("anonymousId", anonymousId to other.anonymousId)
            if (currentRoute != other.currentRoute) put("currentRoute", currentRoute to other.currentRoute)
            if (sessionId != other.sessionId) put("sessionId", sessionId to other.sessionId)
            if (modalMessageState != other.modalMessageState) put("modalMessageState", modalMessageState to other.modalMessageState)
            if (queuedInlineMessagesState != other.queuedInlineMessagesState) put("embeddedMessagesState", queuedInlineMessagesState to other.queuedInlineMessagesState)
            if (messagesInQueue != other.messagesInQueue) put("messagesInQueue", messagesInQueue to other.messagesInQueue)
            if (sseMessageRevision != other.sseMessageRevision) put("sseMessageRevision", sseMessageRevision to other.sseMessageRevision)
            if (inboxMessages != other.inboxMessages) put("inboxMessages", inboxMessages to other.inboxMessages)
            if (sseInboxRevision != other.sseInboxRevision) put("sseInboxRevision", sseInboxRevision to other.sseInboxRevision)
            if (deletedInboxMessageIds != other.deletedInboxMessageIds) put("deletedInboxMessageIds", deletedInboxMessageIds to other.deletedInboxMessageIds)
            if (failedInboxDeletes != other.failedInboxDeletes) put("failedInboxDeletes", failedInboxDeletes.keys to other.failedInboxDeletes.keys)
            if (shownMessageQueueIds != other.shownMessageQueueIds) put("shownMessageQueueIds", shownMessageQueueIds to other.shownMessageQueueIds)
            if (sseEnabled != other.sseEnabled) put("sseEnabled", sseEnabled to other.sseEnabled)
            if (isInboxEnabled != other.isInboxEnabled) put("isInboxEnabled", isInboxEnabled to other.isInboxEnabled)
            if (userJwt != other.userJwt) put("userJwt", userJwt to other.userJwt)
            if (userJwtRejection != other.userJwtRejection) put("userJwtRejection", userJwtRejection to other.userJwtRejection)
        }
    }
}

/** A user JWT and the user it was handed over for. [toString] never prints the token. */
internal data class UserJwt(val userId: String, val token: String) {
    override fun toString(): String = "UserJwt(userId=$userId)"
}

/** The user and JWT (null when none was sent) of a rejected request. [toString] never prints the token. */
internal data class UserJwtRejection(val userId: String?, val token: String?) {
    override fun toString(): String = "UserJwtRejection(userId=$userId, hadToken=${token != null})"
}

internal data class FailedInboxDelete(val message: InboxMessage, val retries: Int = 0, val inFlight: Boolean = false) {
    companion object {
        const val MAX_RETRIES = 3
    }
}

internal sealed class InlineMessageState {
    abstract val message: Message

    data class ReadyToEmbed(override val message: Message, val elementId: String) : InlineMessageState() {
        override fun toString() = "ReadyToEmbed(message=${message.queueId}, elementId=$elementId)"
    }

    data class Embedded(
        override val message: Message,
        val elementId: String,
        val isViewAttached: Boolean = true,
        val shouldRetainWhenDetached: Boolean = true
    ) : InlineMessageState() {
        override fun toString() =
            "Embedded(message=${message.queueId}, elementId=$elementId, " +
                "isViewAttached=$isViewAttached, " +
                "shouldRetainWhenDetached=$shouldRetainWhenDetached)"
    }

    data class Dismissed(override val message: Message) : InlineMessageState() {
        override fun toString() = "Dismissed(message=${message.queueId})"
    }
}

internal sealed class ModalMessageState {
    object Initial : ModalMessageState() {
        override fun toString() = "Initial"
    }

    data class Loading(val message: Message) : ModalMessageState() {
        override fun toString() = "Loading(message=${message.queueId})"
    }

    data class Displayed(val message: Message) : ModalMessageState() {
        override fun toString() = "Displayed(message=${message.queueId})"
    }

    data class Dismissed(val message: Message) : ModalMessageState() {
        override fun toString() = "Dismissed(message=${message.queueId})"
    }
}

internal data class QueuedInlineMessagesState(
    internal val messagesByElementId: Map<String, InlineMessageState> = emptyMap()
) {
    fun addMessage(message: Message, elementId: String): QueuedInlineMessagesState {
        val state = InlineMessageState.ReadyToEmbed(message, elementId)
        val updatedMap = buildMap(messagesByElementId.size + 1) {
            putAll(messagesByElementId)
            put(elementId, state)
        }
        return copy(messagesByElementId = updatedMap)
    }

    fun updateMessageState(queueId: String, newState: InlineMessageState): QueuedInlineMessagesState {
        val entry = messagesByElementId.entries.find { (_, state) ->
            state.message.queueId == queueId
        } ?: return this

        return copy(
            messagesByElementId = buildMap(messagesByElementId.size) {
                putAll(messagesByElementId)
                put(entry.key, newState)
            }
        )
    }

    fun setMessageViewAttached(queueId: String, isAttached: Boolean): QueuedInlineMessagesState {
        val entry = messagesByElementId.entries.find { (_, state) ->
            state.message.queueId == queueId
        } ?: return this
        val embeddedState = entry.value as? InlineMessageState.Embedded ?: return this
        val updatedState = embeddedState.copy(isViewAttached = isAttached)

        return copy(
            messagesByElementId = buildMap(messagesByElementId.size) {
                putAll(messagesByElementId)
                if (isAttached || updatedState.shouldRetainWhenDetached) {
                    put(entry.key, updatedState)
                } else {
                    remove(entry.key)
                }
            }
        )
    }

    /**
     * Reconciles messages waiting for a host view with the latest eligible queue snapshot.
     *
     * Messages with an attached view stay active until they are dismissed. A detached embedded
     * message remains available after it has been shown, or while it is still present in the
     * authoritative queue. Route eligibility is evaluated by observers and views without treating
     * a local route replay as an authoritative removal.
     */
    fun reconcileMessages(
        messages: List<Message>,
        authoritativeMessages: List<Message>,
        shownMessageQueueIds: Set<String>,
        currentRoute: String?
    ): QueuedInlineMessagesState {
        val reconciledMessages = buildMap {
            messagesByElementId.forEach { (elementId, state) ->
                if (state is InlineMessageState.Embedded) {
                    val isInAuthoritativeQueue = authoritativeMessages.any { message ->
                        message.queueId != null && message.queueId == state.message.queueId
                    }
                    val wasAlreadyShown = state.message.queueId in shownMessageQueueIds
                    val updatedState = state.copy(
                        shouldRetainWhenDetached = wasAlreadyShown || isInAuthoritativeQueue
                    )
                    if (updatedState.isViewAttached || updatedState.shouldRetainWhenDetached) {
                        put(elementId, updatedState)
                    }
                }
            }

            messages.forEach { message ->
                val elementId = message.embeddedElementId ?: return@forEach
                if (message.matchesRoute(currentRoute) && get(elementId) !is InlineMessageState.Embedded) {
                    put(elementId, InlineMessageState.ReadyToEmbed(message, elementId))
                }
            }
        }

        return copy(messagesByElementId = reconciledMessages)
    }

    fun getMessage(elementId: String): InlineMessageState? = messagesByElementId[elementId]

    fun allMessages(): List<InlineMessageState> = messagesByElementId.values.toList()

    override fun toString() = buildString {
        append("EmbeddedMessagesState(")
        append("messages=${messagesByElementId.size}, ")
        append("ids=${messagesByElementId.keys}, ")
        append("states=${messagesByElementId.values}")
        append(")")
    }
}
