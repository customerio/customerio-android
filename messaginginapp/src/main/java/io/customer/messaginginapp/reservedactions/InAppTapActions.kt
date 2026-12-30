package io.customer.messaginginapp.reservedactions

import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.customer.sdk.core.util.Logger

/** Who tapped: the identified profile, or an anonymous person when [userId] is null. */
internal data class TappingProfile(val userId: String?, val anonymousId: String)

/** Which names a message button may use. The editor blocks the same ones; this guards hand-written links. */
internal object TapActionPolicy {
    private val blockedAttributeNames = setOf("id", "email", "cio_id")
    private val blockedAttributePrefixes = listOf("cio_", "_")

    /** Whether a message may set the profile attribute [name]: not empty, not an identifier, not reserved. */
    fun isAttributeNameAllowed(name: String): Boolean {
        val normalized = name.trim().lowercase()
        if (normalized.isEmpty() || normalized in blockedAttributeNames) return false
        return blockedAttributePrefixes.none { normalized.startsWith(it) }
    }
}

/**
 * Runs `customerio://track-event` and `customerio://set-profile-attribute` by publishing an event that the
 * data pipelines module handles.
 *
 * Each `prepare` function checks the link and reads who tapped right away, then returns the work that
 * publishes the event, or that logs why the link is ignored. Logs hold names only, never values.
 *
 * An event is tracked for anyone. An attribute is only set on an identified profile: the server rejects
 * attributes of anonymous people.
 */
internal class InAppTapActions(
    private val eventBus: EventBus,
    private val logger: Logger,
    /** Who would be tapping now; null when the data pipelines module is not set up. */
    private val tappingProfile: () -> TappingProfile?
) {
    fun prepareTrackEvent(action: ReservedAction): () -> Unit {
        val name = action.query[ReservedAction.PARAM_NAME].orEmpty().trim()
        if (name.isEmpty()) return ignore(action, "the event name is empty")
        val json = action.query[ReservedAction.PARAM_PROPERTIES]
        val properties = if (json.isNullOrEmpty()) emptyMap() else ReservedActionJson.parseObject(json)
        if (properties == null) return ignore(action, "the properties are not a JSON object")
        val profile = tappingProfile() ?: return ignore(action, NO_DATA_PIPELINE)

        return publish(action, Event.InAppTrackEvent(userId = profile.userId, anonymousId = profile.anonymousId, name = name, properties = properties))
    }

    fun prepareSetProfileAttribute(action: ReservedAction): () -> Unit {
        val name = action.query[ReservedAction.PARAM_NAME].orEmpty().trim()
        if (!TapActionPolicy.isAttributeNameAllowed(name)) return ignore(action, "the attribute name is empty or reserved")
        val raw = action.query[ReservedAction.PARAM_VALUE] ?: return ignore(action, "the value is missing")
        val value = ReservedActionJson.parseLiteralOrString(raw) ?: return ignore(action, "the value is null")
        val profile = tappingProfile() ?: return ignore(action, NO_DATA_PIPELINE)
        val userId = profile.userId ?: return ignore(action, "the profile is not identified")

        return publish(action, Event.InAppProfileAttributesEvent(userId = userId, attributes = mapOf(name to value)))
    }

    private fun publish(action: ReservedAction, event: Event): () -> Unit = {
        logger.debug("Sending $action to data pipelines", RESERVED_ACTION_LOG_TAG)
        eventBus.publish(event)
    }

    private fun ignore(action: ReservedAction, reason: String): () -> Unit = {
        logger.info("Ignoring $action: $reason", RESERVED_ACTION_LOG_TAG)
    }

    private companion object {
        const val NO_DATA_PIPELINE = "the data pipelines module is not set up"
    }
}
