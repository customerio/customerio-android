package io.customer.messaginginapp.reservedactions

import android.app.Activity
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.sdk.core.util.Logger

/**
 * Product defaults for reserved actions that are still open decisions. Each one lives here only, and
 * each is strict by default.
 */
internal object ReservedActionPolicy {
    /** Close the message after its reserved action runs. */
    const val DISMISS_AFTER_ACTION = true

    /**
     * Close it the way a close button does: a persistent message is recorded as shown and an anonymous
     * one as dismissed, so neither comes back on the next fetch. iOS does the same.
     */
    const val DISMISS_WITH_CLOSE_SEMANTICS = true

    /** Run only the first reserved action tapped in one display of a message; later taps are logged and ignored. */
    const val FIRST_TAP_ONLY = true

    /** The dismissal that follows a reserved action, built from [DISMISS_WITH_CLOSE_SEMANTICS]. */
    fun dismissAfterAction(message: Message): InAppMessagingAction.DismissMessage = InAppMessagingAction.DismissMessage(
        message = message,
        shouldLog = DISMISS_WITH_CLOSE_SEMANTICS,
        viaCloseAction = DISMISS_WITH_CLOSE_SEMANTICS
    )
}

/**
 * Runs a [ReservedAction] tapped in a message. Called from the tap hub
 * (InAppMessageViewController.handleTap), which owns the tap metric, the repeat-tap gate and the
 * dismissal; this class only knows what each action does.
 */
internal class ReservedActionRouter(
    private val pushPermission: PushPermissionController,
    private val logger: Logger
) {
    /**
     * @param activity the activity showing the message, needed to ask for a permission; null when the
     * message view has none.
     */
    fun run(action: ReservedAction, message: Message, activity: Activity?) {
        logger.debug("Running $action from message ${message.queueId ?: message.messageId}", RESERVED_ACTION_LOG_TAG)
        when (action) {
            ReservedAction.RequestPushPermission -> pushPermission.requestPermission(activity)
            ReservedAction.OpenNotificationSettings -> pushPermission.openNotificationSettings(activity)
        }
    }
}
