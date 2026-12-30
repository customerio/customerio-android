package io.customer.messaginginapp.gist.data.model

import io.customer.messaginginapp.testutils.core.JUnitTest
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeFalse
import org.amshove.kluent.shouldBeTrue
import org.junit.jupiter.api.Test

class MessageFullScreenTest : JUnitTest() {
    private fun message(gist: Map<String, Any?>?): Message =
        Message(messageId = "message-id", queueId = "queue-id", properties = gist?.let { mapOf("gist" to it) })

    @Test
    fun isFullScreen_givenTrue_expectTrue() {
        message(mapOf("fullScreen" to true)).isFullScreen.shouldBeTrue()
    }

    @Test
    fun isFullScreen_givenFalse_expectFalse() {
        message(mapOf("fullScreen" to false)).isFullScreen.shouldBeFalse()
    }

    @Test
    fun isFullScreen_givenSettingMissing_expectFalse() {
        message(mapOf("position" to "center")).isFullScreen.shouldBeFalse()
    }

    @Test
    fun isFullScreen_givenNoGistProperties_expectFalse() {
        message(null).isFullScreen.shouldBeFalse()
    }

    @Test
    fun isFullScreen_givenNonBooleanValue_expectFalse() {
        message(mapOf("fullScreen" to "true")).isFullScreen.shouldBeFalse()
        message(mapOf("fullScreen" to 1)).isFullScreen.shouldBeFalse()
    }

    @Test
    fun gistProperties_givenFullScreenWithPosition_expectPositionStillParsed() {
        message(mapOf("fullScreen" to true, "position" to "bottom")).gistProperties.position shouldBeEqualTo MessagePosition.BOTTOM
    }
}
