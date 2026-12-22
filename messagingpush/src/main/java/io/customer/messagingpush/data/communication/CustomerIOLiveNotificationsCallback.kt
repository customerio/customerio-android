package io.customer.messagingpush.data.communication

import android.app.Notification
import android.content.Context
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload

/**
 * Lets the host app render live notifications itself, instead of using the SDK's
 * built-in templates.
 *
 * Registered via
 * [io.customer.messagingpush.MessagingPushModuleConfig.Builder.setLiveNotificationCallback].
 * This is deliberately separate from [CustomerIOPushNotificationCallback] so that
 * implementing live-notification rendering never forces a change on apps that only
 * customise standard push, and vice versa.
 */
interface CustomerIOLiveNotificationsCallback {
    /**
     * Called for every live notification the SDK is about to post. Return a
     * fully-built [Notification] to take complete control of its appearance and
     * intents, or `null` to fall back to the SDK's built-in template.
     *
     * Required for customer-defined activity types (enabled via
     * [io.customer.messagingpush.MessagingPushModuleConfig.Builder.enableCustomLiveNotificationTypes]),
     * which have no built-in template; if this returns `null` for such a type, the
     * notification is dropped.
     *
     * The SDK still owns the posting lifecycle: it posts the returned notification
     * keyed by the activity id, so later updates replace it in place.
     *
     * The SDK fills in its own click and dismiss intents on the returned notification
     * wherever the app left them unset, so a tap reports `opened` and follows the
     * deep link, and a swipe reports `end`, without the app wiring up internal
     * receivers. Setting either intent yourself keeps it — and makes the
     * corresponding reporting your responsibility.
     *
     * On `end` this is called again to render the terminal, non-ongoing state;
     * returning `null` there cancels the notification instead. A terminal
     * notification deliberately carries no dismiss intent, so swiping it away does
     * not report a second `end`. An `end` for an activity this device never showed, or
     * one that arrives after the activity expired, does not call this: the SDK removes
     * the notification and shows no final state.
     *
     * Expiry: payloads may carry `cioExpiresAt` in
     * [CustomerIOParsedPushPayload.extras], the activity's expiry as a Unix time in
     * seconds. Customer.io sends it, and the SDK adds it when your app later updates or
     * ends the activity locally. The SDK drops a start or update that arrives after it,
     * and gives its built-in templates a timeout so Android removes them at that time.
     * It does not change a notification returned from here: to remove it at the expiry,
     * call `setTimeoutAfter` with the time left (Android 8.0, API 26, and later).
     *
     * Called on a background thread. Throwing from here is caught and logged by
     * the SDK, but the notification is then dropped — prefer returning `null`.
     *
     * @param payload parsed live-notification payload (activity id + flattened
     * fields in [CustomerIOParsedPushPayload.extras]).
     * @param context reference to application context.
     */
    fun createLiveNotification(
        payload: CustomerIOParsedPushPayload,
        context: Context
    ): Notification?
}
