package io.customer.messaginginapp.reservedactions

import android.app.Activity
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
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

    private val blockedAttributeNames = setOf("id", "email", "cio_id")
    private val blockedAttributePrefixes = listOf("cio_", "_")

    /** Whether a message may set the profile attribute [name]: not empty, not an identifier, not reserved. */
    fun isAttributeNameAllowed(name: String): Boolean {
        val normalized = name.trim().lowercase()
        if (normalized.isEmpty() || normalized in blockedAttributeNames) return false
        return blockedAttributePrefixes.none { normalized.startsWith(it) }
    }

    /** Whether a message may track the event [name]: anything but an empty name. */
    fun isEventNameAllowed(name: String): Boolean = name.isNotBlank()
}

/**
 * Runs a [ReservedAction] tapped in a message. Called from the tap hub
 * (InAppMessageViewController.handleTap), which owns the tap metric, the repeat-tap gate and the
 * dismissal; this class only knows what each action does.
 */
internal class ReservedActionRouter(
    private val pushPermission: PushPermissionController,
    private val eventBus: EventBus,
    private val logger: Logger,
    /**
     * The id of the profile identified now, or null when it is anonymous. Read at tap time and carried
     * in the event, so the data pipelines module writes to the profile that tapped or drops the write.
     */
    private val identifiedUserId: () -> String?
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
            is ReservedAction.TrackEvent -> trackEvent(action)
            is ReservedAction.SetProfileAttribute -> setProfileAttribute(action)
        }
    }

    private fun ignore(action: ReservedAction, reason: String) {
        logger.info("Ignoring $action: $reason", RESERVED_ACTION_LOG_TAG)
    }

    /** The tapping profile's id; null (and logged) when it is anonymous, since tap actions only write to an identified profile. */
    private fun tappingUserId(action: ReservedAction): String? {
        val userId = identifiedUserId()
        if (userId == null) ignore(action, "the profile is not identified")
        return userId
    }

    /** Tracking goes through the event bus, which the data pipelines module subscribes to. */
    private fun trackEvent(action: ReservedAction.TrackEvent) {
        val userId = tappingUserId(action) ?: return
        if (!ReservedActionPolicy.isEventNameAllowed(action.name)) return ignore(action, "the event name is empty")
        val properties = when (val json = action.propertiesJson) {
            null, "" -> emptyMap()
            else -> ReservedActionJson.parseObject(json) ?: return ignore(action, "properties is not a JSON object")
        }
        // The guard checked the trimmed name, so that is the name sent
        val name = action.name.trim()
        eventBus.publish(Event.InAppTrackEvent(userId = userId, name = name, properties = properties))
        logger.debug("Tracked event '$name' from an in-app message", RESERVED_ACTION_LOG_TAG)
    }

    private fun setProfileAttribute(action: ReservedAction.SetProfileAttribute) {
        val userId = tappingUserId(action) ?: return
        if (!ReservedActionPolicy.isAttributeNameAllowed(action.name)) return ignore(action, "the attribute name is not allowed")
        val raw = action.rawValue ?: return ignore(action, "it has no value")
        val value = ReservedActionJson.parseLiteralOrString(raw) ?: return ignore(action, "the value is null")
        val name = action.name.trim()
        eventBus.publish(Event.InAppProfileAttributesEvent(userId = userId, attributes = mapOf(name to value)))
        logger.debug("Set profile attribute '$name' from an in-app message", RESERVED_ACTION_LOG_TAG)
    }
}
