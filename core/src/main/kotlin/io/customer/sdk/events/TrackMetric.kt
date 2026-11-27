package io.customer.sdk.events

/**
 * Event wrapper for tracking metrics like push, in-app, etc. with
 * additional properties like deliveryId, deviceToken, metadata, etc.
 */
sealed interface TrackMetric {
    val metric: Metric
    val deliveryId: String

    /**
     * Event class for tracking push metrics
     *
     * @param metric Metric event to be tracked
     * @param deliveryId Delivery ID of push notification
     * @param deviceToken Device token to which the push notification was sent
     */
    data class Push(
        override val metric: Metric,
        override val deliveryId: String,
        val deviceToken: String
    ) : TrackMetric

    /**
     * The `opened` metric for a tap on one page of a push story. Use it in place of [Push] with
     * [Metric.Opened] when your app tracks push metrics itself and the user tapped a story page.
     *
     * @param deliveryId Delivery ID of push notification
     * @param deviceToken Device token to which the push notification was sent
     * @param pageId The `id` of the page the user tapped
     */
    data class PushStoryPageOpened(
        override val deliveryId: String,
        val deviceToken: String,
        val pageId: String
    ) : TrackMetric {
        override val metric: Metric get() = Metric.Opened
    }

    /**
     * Event class for tracking in-app metrics
     *
     * @property metric Metric event to be tracked
     * @property deliveryId Delivery ID of in-app message
     * @property metadata Additional metadata for the in-app message
     */
    data class InApp @JvmOverloads constructor(
        override val metric: Metric,
        override val deliveryId: String,
        val metadata: Map<String, String> = emptyMap()
    ) : TrackMetric
}
