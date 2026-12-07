package io.customer.messaginginapp.testutils.extension

import io.customer.messaginginapp.gist.data.model.Message

/**
 * Creates a mock Message object with specified properties for testing.
 */
internal fun createInAppMessage(
    messageId: String = java.util.UUID.randomUUID().toString(),
    elementId: String? = null,
    routeRule: String? = null,
    persistent: Boolean = false,
    priority: Int = 1
): Message {
    val properties = mapOf(
        "gist" to mapOf(
            "elementId" to elementId,
            "routeRuleAndroid" to routeRule,
            "position" to "CENTER",
            "persistent" to persistent
        )
    )

    return Message(
        messageId = messageId,
        properties = properties,
        priority = priority
    )
}
