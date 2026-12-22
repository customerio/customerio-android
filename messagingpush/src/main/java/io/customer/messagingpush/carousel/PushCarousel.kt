package io.customer.messagingpush.carousel

import android.os.Bundle
import androidx.core.os.bundleOf
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A push with several cards, each with its own image, text and link, sent as a JSON string under [DATA_KEY].
 * The push also carries an ordinary title, body, image and link, which is what shows when [parse] refuses the carousel.
 */
internal data class PushCarousel(val cards: List<Card>) {

    data class Card(
        val id: String,
        val image: String,
        val title: String?,
        val subtitle: String?,
        val link: String?
    )

    companion object {
        const val DATA_KEY = "cio_carousel"

        // Names the card in the payload of a card's tap, which the SDK and an app that tracks opens itself both read.
        // It holds a Bundle, which push data (only strings) can't, so a push can never pass for a card tap.
        const val TAPPED_CARD_KEY = "io.customer.messagingpush.carousel.TAPPED_CARD"
        private const val TAPPED_CARD_ID = "id"
        const val MIN_CARDS = 2

        // Services sends 2 to 5 cards. Accepting up to 10 lets it raise that without an app update.
        private const val MAX_CARDS = 10

        /** The payload a tap on [card] opens with: [payload] naming the card, and the card's link when it has one. */
        fun tapped(payload: CustomerIOParsedPushPayload, card: Card): CustomerIOParsedPushPayload = payload.copy(
            extras = Bundle(payload.extras).apply { putBundle(TAPPED_CARD_KEY, bundleOf(TAPPED_CARD_ID to card.id)) },
            deepLink = card.link ?: payload.deepLink
        )

        /** The card a tap opened [payload] with, and the link that tap opens. */
        fun selection(payload: CustomerIOParsedPushPayload): PushCarouselSelection? {
            val cardId = payload.extras.getBundle(TAPPED_CARD_KEY)?.getString(TAPPED_CARD_ID) ?: return null
            return PushCarouselSelection(cardId = cardId, deepLink = payload.deepLink)
        }

        /**
         * The carousel in [json], or null when the SDK can't draw or track it. An entry that isn't a card or has no image
         * is left out, and the rest keep their order. Services checks everything else, such as id and link formats.
         */
        fun parse(json: String?): PushCarousel? {
            json ?: return null
            val carousel = try {
                Json.parseToJsonElement(json) as? JsonObject
            } catch (e: IllegalArgumentException) {
                null
            } ?: return null
            val version = carousel["v"] as? JsonPrimitive
            // The integer 1 as written, so "1", 1.0 and 1e0 all refuse.
            if (version == null || version.isString || version.content != "1") return null
            val entries = carousel["cards"] as? JsonArray ?: return null
            if (entries.size > MAX_CARDS) return null
            val cards = entries.filterIsInstance<JsonObject>()
            // A tap reports its card's id, so every card needs one of its own, even a card that's left out.
            val ids = cards.map { card -> card.string("id") ?: return null }
            if (ids.toSet().size < ids.size) return null
            return cards.zip(ids).mapNotNull { (card, id) -> card.toCard(id) }.takeIf { it.size >= MIN_CARDS }?.let(::PushCarousel)
        }

        private fun JsonObject.toCard(id: String): Card? {
            // Loaded as written: the platform decides which URLs it can load, as it does for a rich push image.
            val image = string("image")?.takeIf(String::isNotBlank) ?: return null
            return Card(id = id, image = image, title = string("title"), subtitle = string("subtitle"), link = string("link"))
        }

        // Empty, null and anything that isn't a string all mean absent.
        private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content?.ifEmpty { null }
    }
}
