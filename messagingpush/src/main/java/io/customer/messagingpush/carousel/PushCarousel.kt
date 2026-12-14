package io.customer.messagingpush.carousel

import android.os.Bundle
import androidx.core.os.bundleOf
import io.customer.messagingpush.data.model.CustomerIOParsedPushPayload
import java.net.URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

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
        private val CARD_COUNT = MIN_CARDS..10

        // The id travels back as the opened event's action name, which the backend checks with this rule.
        private val CARD_ID = Regex("[a-z0-9_-]{1,32}")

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

        /** The carousel in [json], or null when it breaks any v1 rule. A carousel is refused whole, never card by card. */
        fun parse(json: String?): PushCarousel? {
            json ?: return null
            return try {
                val carousel = Json.parseToJsonElement(json) as? JsonObject ?: return null
                val version = carousel["v"] as? JsonPrimitive
                if (version == null || version.isString || version.intOrNull != 1) return null
                val cards = (carousel["cards"] as? JsonArray)?.map { card -> (card as? JsonObject)?.toCard() ?: return null }
                cards?.takeIf { it.size in CARD_COUNT && it.distinctBy(Card::id).size == it.size }?.let(::PushCarousel)
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        private fun JsonObject.toCard(): Card? {
            val id = string("id")?.takeIf(CARD_ID::matches) ?: return null
            val image = string("image")?.takeIf(::isHttpsUrl) ?: return null
            return Card(id = id, image = image, title = string("title"), subtitle = string("subtitle"), link = string("link"))
        }

        // Empty and null mean absent. Any other type refuses the carousel, as it does in services and on iOS.
        private fun JsonObject.string(key: String): String? {
            val value = get(key) ?: return null
            if (value is JsonNull) return null
            require(value is JsonPrimitive && value.isString)
            return value.content.ifEmpty { null }
        }

        // Lowercase scheme only: services checks the prefix as written.
        private fun isHttpsUrl(url: String): Boolean =
            url.startsWith("https://") && runCatching { URL(url).host }.getOrNull().isNullOrEmpty().not()
    }
}
