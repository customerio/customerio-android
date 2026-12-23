package io.customer.messagingpush.carousel

import io.customer.messagingpush.ModuleMessagingPushFCM

/**
 * The card of a push carousel the user tapped to open a push. Read it with [ModuleMessagingPushFCM.pushCarouselSelection].
 *
 * @property cardId the card's id, which [ModuleMessagingPushFCM.trackCarouselCardOpened] reports.
 * @property deepLink the card's link, or the push's own link when the card has none.
 */
data class PushCarouselSelection(
    val cardId: String,
    val deepLink: String?
)
