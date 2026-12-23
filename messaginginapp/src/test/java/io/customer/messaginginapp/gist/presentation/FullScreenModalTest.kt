package io.customer.messaginginapp.gist.presentation

import android.view.ViewGroup
import com.google.gson.Gson
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.messaginginapp.gist.data.model.MessagePosition
import io.customer.messaginginapp.gist.utilities.ModalMessageGsonParser
import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** The full-screen flag, the one sizing decision, and how older parsing treats the new key. */
class FullScreenModalTest {

    private fun message(gist: Map<String, Any?>?): Message =
        Message(messageId = "message-id", queueId = "queue-id", properties = gist?.let { mapOf("gist" to it) })

    @Test
    fun isFullScreen_givenFlagTrue_expectTrue() {
        message(mapOf("fullScreen" to true)).isFullScreen shouldBe true
    }

    @Test
    fun isFullScreen_givenFlagFalseMissingOrNotABoolean_expectFalse() {
        message(mapOf("fullScreen" to false)).isFullScreen shouldBe false
        message(mapOf("position" to "center")).isFullScreen shouldBe false
        message(mapOf("fullScreen" to "true")).isFullScreen shouldBe false
        message(mapOf("fullScreen" to 1)).isFullScreen shouldBe false
        message(mapOf("fullScreen" to null)).isFullScreen shouldBe false
        message(null).isFullScreen shouldBe false
        Message(properties = mapOf("gist" to "not-a-map")).isFullScreen shouldBe false
    }

    @Test
    fun shouldFillScreen_givenFullScreenMessage_expectFills() {
        shouldFillScreen(message(mapOf("fullScreen" to true))) shouldBe true
        shouldFillScreen(message(mapOf("fullScreen" to true, "position" to "bottom"))) shouldBe true
        shouldFillScreen(message(mapOf("position" to "center"))) shouldBe false
    }

    @Test
    fun modalViewHeight_givenFillScreen_expectMatchParentInsteadOfContentHeight() {
        modalViewHeight(fillScreen = true, contentHeight = 640) shouldBeEqualTo ViewGroup.LayoutParams.MATCH_PARENT
        modalViewHeight(fillScreen = false, contentHeight = 640) shouldBeEqualTo 640
    }

    @Test
    fun isFullScreen_givenMessageSentToTheActivityAsJson_expectFlagSurvivesTheRoundTrip() {
        // GistModalActivity receives the message as Gson JSON in its intent.
        val gson = Gson()
        val json = gson.toJson(message(mapOf("fullScreen" to true, "position" to "center")))

        val parsed = ModalMessageGsonParser(gson).parseMessageFromJson(json)

        parsed?.isFullScreen shouldBe true
    }

    @Test
    fun gistProperties_givenFullScreenKeyWithKnownPosition_expectParsedAsBefore() {
        // What an SDK without full-screen support sees: the extra key is ignored, a normal modal shows.
        val gistProperties = message(mapOf("fullScreen" to true, "position" to "bottom")).gistProperties

        gistProperties.position shouldBeEqualTo MessagePosition.BOTTOM
    }

    @Test
    fun gistProperties_givenUnknownPosition_expectThrows() {
        // Why full screen is its own key and not a new position value: an unknown position throws here.
        assertThrows<IllegalArgumentException> {
            message(mapOf("position" to "fullscreen")).gistProperties
        }
    }
}
