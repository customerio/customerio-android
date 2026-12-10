package io.customer.messaginginapp.inbox

import androidx.annotation.MainThread
import io.customer.messaginginapp.gist.data.listeners.QueueFetchKey
import io.customer.messaginginapp.gist.data.model.InboxMessage
import io.customer.messaginginapp.inbox.data.InboxSelection
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.state.InAppMessagingState
import io.customer.sdk.core.util.DispatchersProvider
import io.customer.sdk.core.util.Logger
import java.util.Date
import java.util.concurrent.CopyOnWriteArraySet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Manages inbox messages for the current user.
 *
 * Inbox messages are persistent messages that users can view, mark as read/unread, and delete.
 * Messages are automatically fetched and kept in sync for identified users.
 *
 * Example usage:
 * ```
 * val inbox = CustomerIO.instance().inAppMessaging().inbox()
 *
 * // Get messages synchronously
 * inbox.getMessages()
 * ```
 */
class NotificationInbox internal constructor(
    private val logger: Logger,
    private val coroutineScope: CoroutineScope,
    private val dispatchersProvider: DispatchersProvider,
    private val inAppMessagingManager: InAppMessagingManager,
    // Tests pass a fake clock to expire messages without waiting.
    private val clock: () -> Date
) {
    // Kept as its own constructor, not a default argument, so its JVM signature stays as before.
    internal constructor(
        logger: Logger,
        coroutineScope: CoroutineScope,
        dispatchersProvider: DispatchersProvider,
        inAppMessagingManager: InAppMessagingManager
    ) : this(logger, coroutineScope, dispatchersProvider, inAppMessagingManager, { Date() })

    private val currentState: InAppMessagingState
        get() = inAppMessagingManager.getCurrentState()

    // CopyOnWriteArraySet provides thread safe iteration without blocking
    // Ideal for this use case where iteration (on state changes) is more frequent than add/remove
    private val listeners = CopyOnWriteArraySet<ListenerRegistration>()
    private val countListeners = CopyOnWriteArraySet<CountListenerRegistration>()

    init {
        // Subscribe to inbox messages on initialization to simplify listener management
        // and eliminate race conditions from conditional subscription
        inAppMessagingManager.subscribeToAttribute(
            selector = { state -> state.inboxMessages },
            areEquivalent = { old, new -> old == new }
        ) { inboxMessages ->
            val messages = inboxMessages.toList()
            notifyAllListeners(messages = messages)
            notifyAllCountListeners()
        }
    }

    /**
     * Retrieves the current list of inbox messages synchronously.
     *
     * @param topic Optional topic filter. If provided, listener only receives messages
     *              that have this topic in their topics list. If null, all messages are delivered.
     * @return List of inbox messages for the current user
     */
    @JvmOverloads
    @Suppress("RedundantSuspendModifier")
    suspend fun getMessages(topic: String? = null): List<InboxMessage> {
        // Intentionally suspend for API stability
        val messages = currentState.inboxMessages.toList()
        return filterMessagesByTopic(messages, topic)
    }

    /**
     * Fetches all inbox messages asynchronously via callback.
     *
     * @param callback Called with [Result] containing the list of messages or an error
     * if failed to retrieve
     */
    fun fetchMessages(callback: (Result<List<InboxMessage>>) -> Unit) {
        fetchMessagesWithCallback(null, callback)
    }

    /**
     * Fetches inbox messages for a specific topic asynchronously via callback.
     *
     * @param topic Optional topic filter. If provided, listener only receives messages
     *              that have this topic in their topics list. If null, all messages are delivered.
     * @param callback Called with [Result] containing the list of messages or an error
     * if failed to retrieve
     */
    fun fetchMessages(topic: String?, callback: (Result<List<InboxMessage>>) -> Unit) {
        fetchMessagesWithCallback(topic, callback)
    }

    // Internal helper to avoid code duplication between callback-based overloads
    private fun fetchMessagesWithCallback(topic: String?, callback: (Result<List<InboxMessage>>) -> Unit) {
        coroutineScope.launch {
            try {
                val messages = getMessages(topic)
                callback(Result.success(messages))
            } catch (ex: Exception) {
                callback(Result.failure(ex))
            }
        }
    }

    /**
     * Returns how many inbox messages the current user has, from local state (no network call).
     * Counts the messages [getMessages] returns for the same [topic], leaving out any whose
     * [InboxMessage.expiry] has passed.
     *
     * @param topic Optional topic filter, matched the same way as [getMessages] (case-insensitive).
     *              If null, all messages are counted.
     */
    @JvmOverloads
    @Suppress("RedundantSuspendModifier") // suspend like getMessages, for API stability
    suspend fun getTotalCount(topic: String? = null): Int {
        val now = clock()
        return currentState.inboxMessages.count { countsTowardBadge(it, topic, now) }
    }

    /**
     * Returns how many of the current user's inbox messages are unopened, from local state
     * (no network call). Counts the messages [getMessages] returns for the same [topic] that
     * have [InboxMessage.opened] == false, leaving out any whose [InboxMessage.expiry] has passed.
     * Use it to drive an app icon or tab badge.
     *
     * @param topic Optional topic filter, matched the same way as [getMessages] (case-insensitive).
     *              If null, all messages are counted.
     */
    @JvmOverloads
    @Suppress("RedundantSuspendModifier") // suspend like getMessages, for API stability
    suspend fun getUnopenedCount(topic: String? = null): Int = countUnopened(currentState.inboxMessages, topic)

    /**
     * Callback variant of [getTotalCount] for Java callers.
     *
     * @param callback Called with the total message count.
     */
    fun fetchTotalCount(callback: (Int) -> Unit) {
        fetchCountWithCallback(callback) { getTotalCount(null) }
    }

    /**
     * Callback variant of [getTotalCount] for Java callers.
     *
     * @param topic Optional topic filter, matched the same way as [getMessages].
     * @param callback Called with the total message count for the topic.
     */
    fun fetchTotalCount(topic: String?, callback: (Int) -> Unit) {
        fetchCountWithCallback(callback) { getTotalCount(topic) }
    }

    /**
     * Callback variant of [getUnopenedCount] for Java callers.
     *
     * @param callback Called with the unopened message count.
     */
    fun fetchUnopenedCount(callback: (Int) -> Unit) {
        fetchCountWithCallback(callback) { getUnopenedCount(null) }
    }

    /**
     * Callback variant of [getUnopenedCount] for Java callers.
     *
     * @param topic Optional topic filter, matched the same way as [getMessages].
     * @param callback Called with the unopened message count for the topic.
     */
    fun fetchUnopenedCount(topic: String?, callback: (Int) -> Unit) {
        fetchCountWithCallback(callback) { getUnopenedCount(topic) }
    }

    // Counts come from local state and cannot fail, so the callback gets a plain Int.
    // An exception thrown by the app's callback is logged so it can't break the SDK scope.
    private fun fetchCountWithCallback(callback: (Int) -> Unit, count: suspend () -> Int) {
        coroutineScope.launch {
            val value = count()
            try {
                callback(value)
            } catch (ex: Exception) {
                logger.error("Error in inbox count callback: ${ex.message}")
            }
        }
    }

    private fun countUnopened(messages: Collection<InboxMessage>, topic: String?): Int {
        val now = clock()
        return messages.count { !it.opened && countsTowardBadge(it, topic, now) }
    }

    // The messages the counts and mark all act on: the topic's list without expired messages,
    // the same expiry rule as the visual inbox.
    private fun countsTowardBadge(message: InboxMessage, topic: String?, now: Date): Boolean =
        matchesTopic(message, topic) && !InboxSelection.isExpired(message, now)

    /**
     * Registers a listener for inbox changes.
     *
     * Must be called from main thread. The listener is immediately notified with current state,
     * then receives all future updates.
     *
     * IMPORTANT: Call [removeChangeListener] when done (e.g., in Activity.onDestroy or Fragment.onDestroyView)
     * to prevent memory leaks.
     *
     * @param listener The listener to receive inbox updates
     * @param topic Optional topic filter. If provided, listener only receives messages
     *              that have this topic in their topics list. If null, all messages are delivered.
     */
    @JvmOverloads
    @MainThread
    fun addChangeListener(listener: NotificationInboxChangeListener, topic: String? = null) {
        val registration = ListenerRegistration(listener, topic)
        listeners.add(registration)

        // Notify immediately with current state
        // Since we're on main thread and subscription coroutines are queued on main dispatcher,
        // this should be completed atomically before any queued subscription notifications can execute
        val messages = currentState.inboxMessages.toList()
        val filteredMessages = filterMessagesByTopic(messages, topic)
        notifyListener(listener, filteredMessages)
    }

    /**
     * Unregisters a listener for inbox changes.
     * Removes all registrations of this listener, regardless of topic filters.
     */
    fun removeChangeListener(listener: NotificationInboxChangeListener) {
        listeners.forEach { registration ->
            if (registration.listener == listener) {
                listeners.remove(registration)
            }
        }
    }

    /**
     * Registers a listener for the number of unopened inbox messages, for example to drive a badge.
     *
     * Must be called from main thread. The listener is immediately called with the current count,
     * then again only when the count changes (including 0 when the user is reset or logs out, unless
     * the next user's inbox loads first, in which case it goes straight to that user's count).
     * The count always equals [getUnopenedCount] for the same [topic], so expired messages are
     * left out. A message expiring is not an inbox change on its own: the count catches up at the
     * next change, so add the listener again (for example when the app comes to the foreground)
     * for a fresh value.
     *
     * IMPORTANT: Call [removeUnopenedCountListener] when done (e.g., in Activity.onDestroy or
     * Fragment.onDestroyView) to prevent memory leaks.
     *
     * @param listener The listener to receive unopened counts
     * @param topic Optional topic filter, matched the same way as [getMessages] (case-insensitive).
     *              If null, all messages are counted.
     */
    @JvmOverloads
    @MainThread
    fun addUnopenedCountListener(listener: NotificationInboxUnopenedCountListener, topic: String? = null) {
        // Like addChangeListener, adding the same listener and topic again keeps one registration.
        val registration = countListeners.firstOrNull { it.listener == listener && it.topic == topic }
            ?: CountListenerRegistration(listener, topic).also { countListeners.add(it) }
        registration.lastDeliveredCount = null

        // Same ordering guarantee as addChangeListener: this runs on main before any queued
        // subscription delivery, which then only calls back if the count differs from this one.
        deliverCount(registration, countUnopened(currentState.inboxMessages, topic))
    }

    /**
     * Unregisters an unopened count listener.
     * Removes all registrations of this listener, regardless of topic filters.
     * No callback is delivered to it after this returns when called on the main thread.
     */
    fun removeUnopenedCountListener(listener: NotificationInboxUnopenedCountListener) {
        countListeners.filter { it.listener == listener }.forEach(countListeners::remove)
    }

    /**
     * Delivers the current count on the main thread to each count listener still registered
     * whose count changed. Each listener's count is worked out from the inbox right before its
     * delivery, so a queued delivery, or an earlier listener's change, can't leave a stale count.
     */
    private fun notifyAllCountListeners() {
        if (countListeners.isEmpty()) return
        val registrations = countListeners.toList()
        coroutineScope.launch(dispatchersProvider.main) {
            registrations.forEach { registration ->
                if (registration in countListeners) {
                    // Read per listener: an earlier listener's callback can change the inbox.
                    deliverCount(registration, countUnopened(currentState.inboxMessages, registration.topic))
                }
            }
        }
    }

    @MainThread
    private fun deliverCount(registration: CountListenerRegistration, count: Int) {
        if (registration.lastDeliveredCount == count) return
        registration.lastDeliveredCount = count
        try {
            registration.listener.onUnopenedCountChanged(count)
        } catch (ex: Exception) {
            // Log and continue to prevent one bad listener from breaking others
            logger.error("Error notifying inbox unopened count listener: ${ex.message}")
        }
    }

    /**
     * Notifies all registered listeners with filtered messages.
     * Prepares notifications on background thread, then switches to main thread for callbacks.
     */
    private fun notifyAllListeners(messages: List<InboxMessage>) {
        // Prepare all data on background thread to avoid blocking main thread
        val notificationsToSend = listeners.map { (listener, topic) ->
            listener to filterMessagesByTopic(messages, topic)
        }

        // Switch to main thread for notifications
        coroutineScope.launch(dispatchersProvider.main) {
            notificationsToSend.forEach { (listener, filteredMessages) ->
                notifyListener(listener, filteredMessages)
            }
        }
    }

    /**
     * Filters messages by topic if specified and sorts by sentAt (newest first).
     * Topic matching is case-insensitive.
     *
     * @param messages The messages to filter
     * @param topic The topic filter, or null to return all messages
     * @return Filtered and sorted list of messages
     */
    private fun filterMessagesByTopic(messages: List<InboxMessage>, topic: String?): List<InboxMessage> {
        val filteredMessages = if (topic == null) messages else messages.filter { matchesTopic(it, topic) }
        return filteredMessages.sortedByDescending { it.sentAt }
    }

    // Shared by the message lists and the counts, so a count always matches its list.
    private fun matchesTopic(message: InboxMessage, topic: String?): Boolean =
        topic == null || message.topics.any { it.equals(topic, ignoreCase = true) }

    /**
     * Notifies a single listener with messages, handling errors gracefully.
     * Must be called on main thread (callers are responsible for dispatching to main).
     *
     * @param listener The listener to notify
     * @param messages The messages to send to the listener
     */
    @MainThread
    private fun notifyListener(listener: NotificationInboxChangeListener, messages: List<InboxMessage>) {
        try {
            listener.onMessagesChanged(messages)
        } catch (ex: Exception) {
            // Log and continue to prevent one bad listener from breaking others
            logger.error("Error notifying inbox listener: ${ex.message}")
        }
    }

    /**
     * Marks an inbox message as opened/read.
     * Updates local state immediately and syncs with the server.
     *
     * @param message The inbox message to mark as opened
     */
    fun markMessageOpened(message: InboxMessage) {
        inAppMessagingManager.dispatch(
            InAppMessagingAction.InboxAction.UpdateOpened(
                message = message,
                opened = true
            )
        )
    }

    /**
     * Marks all of the current user's unopened inbox messages as opened/read.
     *
     * Acts on the messages that are unopened when called, the same ones [getUnopenedCount] counts,
     * so expired messages are left as they are; messages that arrive during or after
     * the call are left alone. Each message goes through [markMessageOpened], so each one is synced
     * with the server and tracks its opened metric. Local state, and so [getUnopenedCount], is
     * updated by the time this returns; the server calls finish in the background.
     *
     * If the user changes (logout, reset or identify) while this runs, it stops, so no message is
     * marked for a different user.
     *
     * @param topic Optional topic filter, matched the same way as [getMessages] (case-insensitive).
     *              If null, all unopened messages are marked.
     */
    @JvmOverloads
    fun markAllMessagesOpened(topic: String? = null) {
        val snapshot = currentState
        // Includes the session, so a logout and login as the same user also counts as a change.
        val identity = QueueFetchKey.from(snapshot)
        val now = clock()
        val unopened = snapshot.inboxMessages.filter { !it.opened && countsTowardBadge(it, topic, now) }
        for (message in unopened) {
            val state = currentState
            if (QueueFetchKey.from(state) != identity) {
                logger.debug("Inbox user changed while marking all messages opened, stopping")
                return
            }
            // Checked again on the current copy, so a message that expired since it was picked
            // is left alone, as on web.
            val current = state.inboxMessages.firstOrNull { it.queueId == message.queueId } ?: message
            if (InboxSelection.isExpired(current, clock())) continue
            markMessageOpened(message)
        }
    }

    /**
     * Marks an inbox message as unopened/unread.
     * Updates local state immediately and syncs with the server.
     *
     * @param message The inbox message to mark as unopened
     */
    fun markMessageUnopened(message: InboxMessage) {
        inAppMessagingManager.dispatch(
            InAppMessagingAction.InboxAction.UpdateOpened(
                message = message,
                opened = false
            )
        )
    }

    /**
     * Marks an inbox message as deleted.
     * Removes the message from local state and syncs with the server.
     *
     * @param message The inbox message to mark as deleted
     */
    fun markMessageDeleted(message: InboxMessage) {
        inAppMessagingManager.dispatch(
            InAppMessagingAction.InboxAction.DeleteMessage(message)
        )
    }

    /**
     * Tracks a click event for an inbox message.
     * Sends metric event to data pipelines to track message interaction.
     *
     * @param message The inbox message that was clicked
     * @param actionName Optional name of the action clicked (e.g., "view_details", "dismiss")
     */
    @JvmOverloads
    fun trackMessageClicked(message: InboxMessage, actionName: String? = null) {
        trackMessageClicked(message, actionName, actionValue = null)
    }

    /**
     * Tracks a click event for an inbox message, including the clicked action's value.
     * Sends metric event to data pipelines to track message interaction.
     *
     * This is a separate overload rather than a third defaulted parameter on the two-arg method
     * above: adding a default to that method would change its generated `$default` synthetic
     * signature and break precompiled Kotlin integrations that call `trackMessageClicked(message)`
     * / `trackMessageClicked(message, actionName)` against a released SDK (`NoSuchMethodError`).
     *
     * @param message The inbox message that was clicked
     * @param actionName Name of the action clicked (e.g., "view_details", "dismiss")
     * @param actionValue Value of the action clicked (e.g., the deep link / URL). Included in the
     *   `Report Delivery Event` (metric: clicked) alongside the name, matching web.
     */
    fun trackMessageClicked(message: InboxMessage, actionName: String?, actionValue: String?) {
        inAppMessagingManager.dispatch(
            InAppMessagingAction.InboxAction.TrackClicked(
                message = message,
                actionName = actionName,
                actionValue = actionValue
            )
        )
    }

    /**
     * A count listener with its topic filter and the last count it was given.
     * [lastDeliveredCount] is only read and written on the main thread.
     */
    private class CountListenerRegistration(
        val listener: NotificationInboxUnopenedCountListener,
        val topic: String?
    ) {
        var lastDeliveredCount: Int? = null
    }

    /**
     * Wrapper class to store listener with optional topic filter.
     */
    private data class ListenerRegistration(
        val listener: NotificationInboxChangeListener,
        val topic: String? = null
    )
}
