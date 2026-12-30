package io.customer.messaginginapp.reservedactions

import android.app.Activity
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.state.InAppMessagingAction

/** Product defaults for reserved actions. Each one lives here only. */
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
 * Knows the reserved actions this SDK version can run. Called from the tap hub
 * (InAppMessageViewController.handleTap), which owns the tap metric, the repeat-tap gate and the
 * dismissal; this class only knows what each action does.
 */
internal class ReservedActionRouter(private val tapActions: InAppTapActions) {
    /**
     * Reads what [action], tapped in [message], needs from the moment of the tap (such as the identified
     * profile), and returns the work that runs it, or null when it does not know the action. The tap hub
     * calls it on the WebView bridge thread before the host's listeners hear about the tap, since a listener
     * could identify another profile, and runs the work on the main thread.
     *
     * Everything with an effect, logging included, belongs in the returned work: the work of a repeat tap is
     * dropped. The work gets the activity showing the message, null when the message view has none.
     */
    fun prepare(action: ReservedAction, message: Message): ((Activity?) -> Unit)? = when (action.host) {
        TRACK_EVENT_HOST -> withoutActivity(tapActions.prepareTrackEvent(action))
        SET_PROFILE_ATTRIBUTE_HOST -> withoutActivity(tapActions.prepareSetProfileAttribute(action))
        else -> null
    }

    private fun withoutActivity(work: () -> Unit): (Activity?) -> Unit = { work() }

    companion object {
        /** `customerio://track-event?name=<event>&properties=<url-encoded JSON object, optional>` */
        const val TRACK_EVENT_HOST = "track-event"

        /** `customerio://set-profile-attribute?name=<attribute>&value=<url-encoded JSON literal>` */
        const val SET_PROFILE_ATTRIBUTE_HOST = "set-profile-attribute"
    }
}
