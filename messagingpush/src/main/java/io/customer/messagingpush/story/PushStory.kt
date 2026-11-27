package io.customer.messagingpush.story

import java.net.URL
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * A push with several pages, each with its own image, text and link, sent as a JSON string under [DATA_KEY].
 * The push also carries an ordinary title, body, image and link, which is what shows when [parse] refuses the story.
 */
internal data class PushStory(val pages: List<Page>) {

    data class Page(
        val id: String,
        val image: String,
        val title: String?,
        val subtitle: String?,
        val link: String?
    )

    companion object {
        const val DATA_KEY = "cio_story"
        const val MIN_PAGES = 2

        // Services sends 2 to 5 pages. Accepting up to 10 lets it raise that without an app update.
        private val PAGE_COUNT = MIN_PAGES..10

        // The id travels back as the opened event's action name, which the backend checks with this rule.
        private val PAGE_ID = Regex("[a-z0-9_-]{1,32}")

        /** The story in [json], or null when it breaks any v1 rule. A story is refused whole, never page by page. */
        fun parse(json: String?): PushStory? {
            json ?: return null
            return try {
                val story = Json.parseToJsonElement(json) as? JsonObject ?: return null
                val version = story["v"] as? JsonPrimitive
                if (version == null || version.isString || version.intOrNull != 1) return null
                val pages = (story["pages"] as? JsonArray)?.map { page -> (page as? JsonObject)?.toPage() ?: return null }
                pages?.takeIf { it.size in PAGE_COUNT && it.distinctBy(Page::id).size == it.size }?.let(::PushStory)
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        private fun JsonObject.toPage(): Page? {
            val id = string("id")?.takeIf(PAGE_ID::matches) ?: return null
            val image = string("image")?.takeIf(::isHttpsUrl) ?: return null
            return Page(id = id, image = image, title = string("title"), subtitle = string("subtitle"), link = string("link"))
        }

        // Empty and null mean absent. Any other type refuses the story, as it does in services and on iOS.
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
