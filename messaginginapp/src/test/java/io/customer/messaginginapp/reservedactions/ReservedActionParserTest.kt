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

    @Test
    fun unwrapLoadPage_givenEscapedForms_expectDecodedOnceOnlyWhenPlainlyEscaped() {
        // Renderer format, as captured on a device: only the inner `&` escaped
        ReservedActionParser.unwrapLoadPage("gist://loadPage?url=customerio://set-profile-attribute?name=interest_sneakers%26value=true") shouldBeEqualTo
            "customerio://set-profile-attribute?name=interest_sneakers&value=true"
        // Fully encoded once
        ReservedActionParser.unwrapLoadPage("gist://loadPage?url=customerio%3A%2F%2Ftrack-event%3Fname%3Da%26properties%3D%257B%257D") shouldBeEqualTo
            "customerio://track-event?name=a&properties=%7B%7D"
        // Raw inner URL with its own `&`: kept as it is, its values are decoded later, once
        ReservedActionParser.unwrapLoadPage("gist://loadPage?url=customerio://track-event?name=50%25off&properties=%7B%7D") shouldBeEqualTo
            "customerio://track-event?name=50%25off&properties=%7B%7D"
        // A literal %25 with nothing escaped: never decoded here
        ReservedActionParser.unwrapLoadPage("gist://loadPage?url=customerio://track-event?name=50%25off") shouldBeEqualTo
            "customerio://track-event?name=50%25off"
        ReservedActionParser.unwrapLoadPage("customerio://track-event?name=50%25off") shouldBeEqualTo "customerio://track-event?name=50%25off"
    }

    @Test
    fun parse_givenOtherActions_expectNull() {
        ReservedActionParser.parse("gist://close").shouldBeNull()
        ReservedActionParser.parse("gist://loadPage?url=https://customer.io").shouldBeNull()
        ReservedActionParser.parse("gist://loadPage").shouldBeNull()
        ReservedActionParser.parse("gist://loadPage?url=").shouldBeNull()
        ReservedActionParser.parse("customerio://something-else").shouldBeNull()
        ReservedActionParser.parse("myapp://request-push-permission").shouldBeNull()
        ReservedActionParser.parse("https://request-push-permission").shouldBeNull()
        ReservedActionParser.parse("request-push-permission").shouldBeNull()
        ReservedActionParser.parse("not a uri %%").shouldBeNull()
        ReservedActionParser.parse("").shouldBeNull()
    }
}
