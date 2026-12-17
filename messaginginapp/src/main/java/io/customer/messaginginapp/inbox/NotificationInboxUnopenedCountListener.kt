package io.customer.messaginginapp.inbox

/**
 * Listener for the number of unopened notification inbox messages, for example to drive an
 * app icon or tab badge.
 *
 * Callbacks are invoked on the main thread.
 *
 * **Important:** Call [NotificationInbox.removeUnopenedCountListener] when done (e.g., in `onDestroy()`)
 * to prevent memory leaks.
 */
fun interface NotificationInboxUnopenedCountListener {
    /**
     * Called with the current unopened count when the listener is registered, then again only
     * when the count changes. Called with 0 when the user is reset or logs out; if the next user's
     * inbox loads before that update is delivered, it goes straight to the next user's count.
     *
     * @param count Number of unopened messages, filtered by topic if one was given at registration.
     */
    fun onUnopenedCountChanged(count: Int)
}
