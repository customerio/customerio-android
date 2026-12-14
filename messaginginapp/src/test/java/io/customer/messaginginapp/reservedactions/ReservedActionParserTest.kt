package io.customer.messaginginapp.reservedactions

import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.jupiter.api.Test

class ReservedActionParserTest {

    @Test
    fun parse_givenRawReservedUrls_expectMatchingActions() {
        ReservedActionParser.parse("customerio://request-push-permission") shouldBe ReservedAction.RequestPushPermission
        ReservedActionParser.parse("customerio://open-notification-settings") shouldBe ReservedAction.OpenNotificationSettings
    }

    @Test
    fun parse_givenCaseWhitespaceTrailingSlashOrQuery_expectStillRecognized() {
        ReservedActionParser.parse("  CustomerIO://Request-Push-Permission/ ") shouldBe ReservedAction.RequestPushPermission
        ReservedActionParser.parse("customerio://open-notification-settings?source=primer") shouldBe ReservedAction.OpenNotificationSettings
    }

    @Test
    fun parse_givenLoadPageWrappedUrl_expectUnwrapped() {
        ReservedActionParser.parse("gist://loadPage?url=customerio://request-push-permission") shouldBe ReservedAction.RequestPushPermission
        ReservedActionParser.parse("gist://loadPage?url=customerio%3A%2F%2Fopen-notification-settings") shouldBe ReservedAction.OpenNotificationSettings
        ReservedActionParser.parse("gist://loadPage?url= customerio://request-push-permission") shouldBe ReservedAction.RequestPushPermission
        // The renderer's own format: the inner URL's query separators escaped once
        ReservedActionParser.parse("gist://loadPage?url=customerio://open-notification-settings?source=primer%26step=2") shouldBe ReservedAction.OpenNotificationSettings
    }

    private fun query(action: String): Map<String, String>? = ReservedActionParser.reservedUrl(action)?.query

    @Test
    fun reservedUrl_givenCapturedDeviceStrings_expectEachValueDecodedOnce() {
        // As the renderer sent them on a device: wrapped, with only the inner `&` escaped as %26
        query("gist://loadPage?url=customerio://track-event?name=wishlist_added%26properties=%7B%22category%22%3A%22sneakers%22%7D") shouldBeEqualTo
            mapOf("name" to "wishlist_added", "properties" to """{"category":"sneakers"}""")
        query("gist://loadPage?url=customerio://set-profile-attribute?name=interest_sneakers%26value=true") shouldBeEqualTo
            mapOf("name" to "interest_sneakers", "value" to "true")
        query("gist://loadPage?url=customerio://set-profile-attribute?name=email%26value=%22blocked%40example.com%22") shouldBeEqualTo
            mapOf("name" to "email", "value" to "\"blocked@example.com\"")
    }

    @Test
    fun reservedUrl_givenAmpersandInsideWrappedValue_expectValueKept() {
        query("gist://loadPage?url=customerio://set-profile-attribute?name=team%26value=%22R%26D%22") shouldBeEqualTo
            mapOf("name" to "team", "value" to "\"R&D\"")
        query("gist://loadPage?url=customerio://track-event?name=show_liked%26properties=%7B%22title%22%3A%22Tom%20%26%20Jerry%22%7D") shouldBeEqualTo
            mapOf("name" to "show_liked", "properties" to """{"title":"Tom & Jerry"}""")
    }

    @Test
    fun reservedUrl_givenEncodedSpecialCharacters_expectDecodedExactlyOnce() {
        // Raw form, wrapped form and fully encoded form of the same values
        val expected = mapOf("name" to "50%off", "value" to "\"R&D #1 a=b %41\"")
        query("customerio://set-profile-attribute?name=50%25off&value=%22R%26D%20%231%20a%3Db%20%2541%22") shouldBeEqualTo expected
        query("gist://loadPage?url=customerio://set-profile-attribute?name=50%25off%26value=%22R%26D%20%231%20a%3Db%20%2541%22") shouldBeEqualTo expected
        query("gist://loadPage?url=customerio%3A%2F%2Fset-profile-attribute%3Fname%3D50%2525off%26value%3D%2522R%2526D%2520%25231%2520a%253Db%2520%252541%2522") shouldBeEqualTo expected
        // A raw `=` inside a value stays in the value
        query("customerio://set-profile-attribute?name=formula&value=a=b") shouldBeEqualTo mapOf("name" to "formula", "value" to "a=b")
    }

    @Test
    fun reservedUrl_givenRawFragment_expectDroppedButEncodedHashKept() {
        query("customerio://track-event?name=a#ignored") shouldBeEqualTo mapOf("name" to "a")
        query("customerio://track-event?name=a%23b") shouldBeEqualTo mapOf("name" to "a#b")
    }

    @Test
    fun parse_givenValueJavaUriRejects_expectActionStillRecognized() {
        ReservedActionParser.parse("""customerio://request-push-permission?source={"a": "b c"}""") shouldBe ReservedAction.RequestPushPermission
        ReservedActionParser.parse("customerio://open-notification-settings?bad=%zz") shouldBe ReservedAction.OpenNotificationSettings
    }

    @Test
    fun parse_givenOtherActions_expectNull() {
        ReservedActionParser.parse("gist://close").shouldBeNull()
        ReservedActionParser.parse("gist://loadPage?url=https://customer.io").shouldBeNull()
        ReservedActionParser.parse("gist://loadPage").shouldBeNull()
        ReservedActionParser.parse("gist://loadPage?url=").shouldBeNull()
        ReservedActionParser.parse("customerio://something-else").shouldBeNull()
        ReservedActionParser.parse("customerio://").shouldBeNull()
        ReservedActionParser.parse("myapp://request-push-permission").shouldBeNull()
        ReservedActionParser.parse("https://request-push-permission").shouldBeNull()
        ReservedActionParser.parse("request-push-permission").shouldBeNull()
        ReservedActionParser.parse("not a uri %%").shouldBeNull()
        ReservedActionParser.parse("").shouldBeNull()
    }

    @Test
    fun parse_givenTrackEvent_expectNameAndDecodedProperties() {
        val expected = ReservedAction.TrackEvent(name = "wishlist_added", propertiesJson = """{"category":"sneakers"}""")

        ReservedActionParser.parse("customerio://track-event?name=wishlist_added&properties=%7B%22category%22%3A%22sneakers%22%7D") shouldBeEqualTo expected
        // Wrapped raw by the renderer's openUrl
        ReservedActionParser.parse("gist://loadPage?url=customerio://track-event?name=wishlist_added&properties=%7B%22category%22%3A%22sneakers%22%7D") shouldBeEqualTo expected
        // The renderer's own format, captured on device: only the inner `&` escaped
        ReservedActionParser.parse("gist://loadPage?url=customerio://track-event?name=wishlist_added%26properties=%7B%22category%22%3A%22sneakers%22%7D") shouldBeEqualTo expected
        // Wrapped percent-encoded
        ReservedActionParser.parse("gist://loadPage?url=customerio%3A%2F%2Ftrack-event%3Fname%3Dwishlist_added%26properties%3D%257B%2522category%2522%253A%2522sneakers%2522%257D") shouldBeEqualTo expected
        // JSON that arrives already decoded
        ReservedActionParser.parse("""customerio://track-event?name=wishlist_added&properties={"category":"sneakers"}""") shouldBeEqualTo expected
    }

    @Test
    fun parse_givenTrackEventWithoutParameters_expectEmptyNameAndNoProperties() {
        ReservedActionParser.parse("customerio://track-event") shouldBeEqualTo ReservedAction.TrackEvent(name = "", propertiesJson = null)
        ReservedActionParser.parse("customerio://track-event?name=a&name=b") shouldBeEqualTo ReservedAction.TrackEvent(name = "a", propertiesJson = null)
    }

    @Test
    fun parse_givenLiteralPercentInValue_expectDecodedOnlyOnce() {
        val expected = ReservedAction.TrackEvent(name = "50%off", propertiesJson = null)

        ReservedActionParser.parse("customerio://track-event?name=50%25off") shouldBeEqualTo expected
        ReservedActionParser.parse("gist://loadPage?url=customerio://track-event?name=50%25off") shouldBeEqualTo expected
        ReservedActionParser.parse("gist://loadPage?url=customerio://track-event?name=50%25off&properties=%7B%7D") shouldBeEqualTo
            ReservedAction.TrackEvent(name = "50%off", propertiesJson = "{}")
    }

    @Test
    fun parse_givenPlusSign_expectKeptAsPlus() {
        ReservedActionParser.parse("customerio://track-event?name=a+b") shouldBeEqualTo ReservedAction.TrackEvent(name = "a+b", propertiesJson = null)
        ReservedActionParser.parse("customerio://track-event?name=a%20b") shouldBeEqualTo ReservedAction.TrackEvent(name = "a b", propertiesJson = null)
    }

    @Test
    fun parse_givenSetProfileAttribute_expectNameAndRawValue() {
        ReservedActionParser.parse("customerio://set-profile-attribute?name=interest_sneakers&value=true") shouldBeEqualTo
            ReservedAction.SetProfileAttribute(name = "interest_sneakers", rawValue = "true")
        ReservedActionParser.parse("gist://loadPage?url=customerio://set-profile-attribute?name=email&value=%22blocked%40example.com%22") shouldBeEqualTo
            ReservedAction.SetProfileAttribute(name = "email", rawValue = "\"blocked@example.com\"")
        ReservedActionParser.parse("gist://loadPage?url=customerio://set-profile-attribute?name=interest_sneakers%26value=true") shouldBeEqualTo
            ReservedAction.SetProfileAttribute(name = "interest_sneakers", rawValue = "true")
        ReservedActionParser.parse("gist://loadPage?url=customerio://set-profile-attribute?name=email%26value=%22blocked%40example.com%22") shouldBeEqualTo
            ReservedAction.SetProfileAttribute(name = "email", rawValue = "\"blocked@example.com\"")
        ReservedActionParser.parse("customerio://set-profile-attribute?name=tier") shouldBeEqualTo
            ReservedAction.SetProfileAttribute(name = "tier", rawValue = null)
    }
}
