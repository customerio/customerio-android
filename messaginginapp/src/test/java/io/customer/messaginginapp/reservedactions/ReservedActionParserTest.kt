package io.customer.messaginginapp.reservedactions

import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.jupiter.api.Test

/** How a `customerio://` link is read. The iOS SDK has the same cases: change both together. */
class ReservedActionParserTest {
    private fun assertParsed(action: String, host: String, vararg query: Pair<String, String>) {
        ReservedActionParser.parse(action) shouldBeEqualTo ReservedAction(host, mapOf(*query))
    }

    @Test
    fun parse_givenPlainLink_expectHostAndDecodedQuery() {
        assertParsed("customerio://track-event?name=a&properties=%7B%22k%22%3A1%7D", "track-event", "name" to "a", "properties" to """{"k":1}""")
        assertParsed("customerio://some-action", "some-action")
    }

    @Test
    fun parse_givenMixedCaseSchemeAndHost_expectLowercasedHost() {
        assertParsed("CustomerIO://Some-Action?name=Plan", "some-action", "name" to "Plan")
        assertParsed("GIST://LoadPage?url=customerio://some-action", "some-action")
    }

    @Test
    fun parse_givenSurroundingSpaces_expectIgnored() {
        assertParsed("  customerio://some-action?name=a ", "some-action", "name" to "a")
        assertParsed("gist://loadPage?url= customerio://some-action?name=a", "some-action", "name" to "a")
    }

    @Test
    fun parse_givenPathAfterHost_expectPathIgnored() {
        assertParsed("customerio://some-action/", "some-action")
        assertParsed("customerio://some-action/extra?name=a", "some-action", "name" to "a")
    }

    @Test
    fun parse_givenOtherActions_expectNull() {
        listOf(
            "customerio:some-action",
            "customerio://",
            "https://customer.io/some-action",
            "myapp://some-action",
            "gist://close",
            "gist://showMessage?messageId=abc",
            "gist://loadPage?url=https://customer.io",
            "gist://loadPage?curl=customerio://some-action",
            "gist://loadPage?url=",
            "gist://loadPage",
            "",
            "not a uri %%"
        ).forEach { ReservedActionParser.parse(it).shouldBeNull() }
    }

    // As the renderer sent them on a device: wrapped, with only the inner `&` escaped as %26
    @Test
    fun parse_givenCapturedWrappedLinks_expectValuesDecodedOnce() {
        assertParsed(
            "gist://loadPage?url=customerio://track-event?name=wishlist_added%26properties=%7B%22category%22%3A%22sneakers%22%7D",
            "track-event",
            "name" to "wishlist_added",
            "properties" to """{"category":"sneakers"}"""
        )
        assertParsed(
            "gist://loadPage?url=customerio://set-profile-attribute?name=email%26value=%22blocked%40example.com%22",
            "set-profile-attribute",
            "name" to "email",
            "value" to "\"blocked@example.com\""
        )
    }

    @Test
    fun parse_givenEscapedAmpersandInsideWrappedValue_expectAmpersandKept() {
        assertParsed("gist://loadPage?url=customerio://x?name=team%26value=%22R%26D%22", "x", "name" to "team", "value" to "\"R&D\"")
        assertParsed(
            "gist://loadPage?url=customerio://x?name=watched%26properties=%7B%22show%22%3A%22Tom%20%26%20Jerry%22%7D",
            "x",
            "name" to "watched",
            "properties" to """{"show":"Tom & Jerry"}"""
        )
    }

    // Only the renderer's wrapping escapes the separators, so in a plain link `%26` always belongs to a value
    @Test
    fun parse_givenEscapedKeyInsidePlainLinkValue_expectKeptInValue() {
        assertParsed("customerio://x?name=a&value=b%26name=c", "x", "name" to "a", "value" to "b&name=c")
    }

    @Test
    fun parse_givenEscapedAmpersandBeforeKeyInOtherCase_expectNotASeparator() {
        assertParsed("gist://loadPage?url=customerio://x?name=a%26Value=1", "x", "name" to "a&Value=1")
    }

    @Test
    fun parse_givenRawAmpersandInWrappedLink_expectSplit() {
        assertParsed("gist://loadPage?url=customerio://x?name=saved&properties=%7B%22a%22%3A%22x%26y%22%7D", "x", "name" to "saved", "properties" to """{"a":"x&y"}""")
    }

    @Test
    fun parse_givenFullyEncodedWrappedLink_expectValuesDecodedOnce() {
        assertParsed("gist://loadPage?url=customerio%3A%2F%2Fx%3Fname%3Dteam%26value%3D%2522R%2526D%2522", "x", "name" to "team", "value" to "\"R&D\"")
        assertParsed("gist://loadPage?url=customerio%3a%2f%2fx%3fname%3dplan", "x", "name" to "plan")
    }

    @Test
    fun parse_givenUrlNotFirstLoadPageParameter_expectRead() {
        assertParsed("gist://loadPage?source=button&url=customerio%3A%2F%2Fx%3Fname%3Dplan%26value%3D42", "x", "name" to "plan", "value" to "42")
        assertParsed("gist://loadPage?source=button&url=customerio://x?name=plan%26value=42", "x", "name" to "plan", "value" to "42")
    }

    @Test
    fun parse_givenEncodedPercentHashEqualsAndPlus_expectEachDecodedOnce() {
        assertParsed("customerio://x?value=%2250%25%20off%20%23deal%20a%3Db%22", "x", "value" to "\"50% off #deal a=b\"")
        assertParsed("customerio://x?value=%2541", "x", "value" to "%41")
        assertParsed("customerio://x?name=Added%20to%20cart&value=a%2Bb", "x", "name" to "Added to cart", "value" to "a+b")
    }

    @Test
    fun parse_givenRawPlus_expectPlusKept() {
        assertParsed("customerio://x?value=a+b", "x", "value" to "a+b")
    }

    @Test
    fun parse_givenRawFragment_expectFragmentDropped() {
        assertParsed("customerio://x?value=1#section", "x", "value" to "1")
    }

    @Test
    fun parse_givenParameterWithoutEquals_expectMissingAndEmptyValueKept() {
        assertParsed("customerio://x?name=plan&value", "x", "name" to "plan")
        assertParsed("customerio://x?name=plan&value=", "x", "name" to "plan", "value" to "")
    }

    @Test
    fun parse_givenRepeatedParameter_expectFirstKept() {
        assertParsed("customerio://x?name=a&name=b", "x", "name" to "a")
    }

    // java.net.URI rejects both of these
    @Test
    fun parse_givenBrokenEncodingOrRawJson_expectRawValue() {
        assertParsed("customerio://x?value=100%", "x", "value" to "100%")
        assertParsed("""customerio://x?value={"a": "b c"}""", "x", "value" to """{"a": "b c"}""")
    }

    @Test
    fun toString_expectNameButNoValue() {
        ReservedActionParser.parse("customerio://x?name=plan&value=secret").toString() shouldBeEqualTo "x(plan)"
        ReservedActionParser.parse("customerio://x?value=secret").toString() shouldBeEqualTo "x"
    }
}
