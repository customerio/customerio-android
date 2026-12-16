package io.customer.messagingpush.carousel

import io.customer.messagingpush.testutils.core.JUnitTest
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory

class PushCarouselTest : JUnitTest() {

    // The services contract fixtures. `device` is what services delivers, and `sdk_input`, where it differs,
    // the carousel as written; each says whether the SDK shows the carousel or the fallback.
    @TestFactory
    fun parse_givenContractFixtures_expectCarouselOnlyWhereTheContractSaysSo(): List<DynamicTest> {
        val fixtures = File(javaClass.getResource("/push_carousel")!!.toURI()).listFiles { file -> file.extension == "json" }!!.sorted()
        return fixtures.flatMap { file ->
            val fixture = Json.parseToJsonElement(file.readText()).jsonObject
            val route = fixture.getValue("routes").jsonObject.getValue("android_fcm").jsonObject
            listOf("device" to route.string("expect"), "sdk_input" to fixture.string("sdk_expect"))
                .filter { (payload, _) -> payload in route }
                .map { (payload, expected) ->
                    DynamicTest.dynamicTest("${file.nameWithoutExtension} $payload") {
                        val carousel = route.getValue(payload).jsonObject[PushCarousel.DATA_KEY]?.jsonPrimitive?.content
                        (if (PushCarousel.parse(carousel) != null) "carousel" else "fallback") shouldBeEqualTo expected
                    }
                }
        }
    }

    // The contract fixtures cover the other versions, a missing one and a carousel of more than 10 cards.
    @Test
    fun parse_givenCarouselTheSdkCantDrawOrTrack_expectNull() {
        val cards = """{"id":"p-1","image":"https://cdn.example.com/1.png"},{"id":"p-2","image":"https://cdn.example.com/2.png"}"""
        listOf(
            "https:// is not a carousel",
            """{"v":1,"cards":[""",
            """[$cards]""",
            """{"v":1e0,"cards":[$cards]}""",
            """{"v":01,"cards":[$cards]}""",
            """{"v":1}""",
            """{"v":1,"cards":{"p-1":{"id":"p-1","image":"https://cdn.example.com/1.png"}}}""",
            // More than 10 entries as written, even though only two of them are cards.
            """{"v":1,"cards":[$cards,1,2,3,4,5,6,7,8,9]}""",
            // Ids are checked on every card, including one that's left out, so two cards that could show don't save it.
            """{"v":1,"cards":[$cards,{"image":"https://cdn.example.com/3.png"}]}""",
            """{"v":1,"cards":[$cards,{"id":3,"image":"https://cdn.example.com/3.png"}]}""",
            """{"v":1,"cards":[$cards,{"id":"","image":"https://cdn.example.com/3.png"}]}""",
            """{"v":1,"cards":[$cards,{"id":"p-1","title":"No image"}]}""",
            """{"v":1,"cards":[{"id":"p-1","image":"https://cdn.example.com/1.png"},{"id":"p-2","title":"No image"},"p-3"]}"""
        ).forEach { json -> PushCarousel.parse(json) shouldBeEqualTo null }
    }

    @Test
    fun parse_givenEntriesTheSdkCantDraw_expectThemLeftOutAndTheRestInOrder() {
        val carousel = PushCarousel.parse(
            """{"v":1,"cards":[
                {"id":"p-1","image":"https://cdn.example.com/1.png"},
                "p-2",
                {"id":"p-3","title":"No image"},
                {"id":"p-4","image":4},
                {"id":"p-5","image":"https://cdn.example.com/5.png"},
                {"id":"p-6","image":"  "},
                null,
                {"id":"p-7","image":"https://cdn.example.com/7.png"}
            ]}"""
        )

        carousel?.cards?.map { it.id } shouldBeEqualTo listOf("p-1", "p-5", "p-7")
    }

    @Test
    fun parse_givenOptionalFieldsEmptyOrNotStrings_expectThemAbsent() {
        val carousel = PushCarousel.parse(
            """{"v":1,"cards":[
                {"id":"p-1","image":"https://cdn.example.com/1.png","title":"Shoes","subtitle":"New in","link":"app://shoes","badge":3},
                {"id":"p-2","image":"https://cdn.example.com/2.png","title":"","subtitle":null,"link":""},
                {"id":"p-3","image":"https://cdn.example.com/3.png","title":7,"subtitle":{"text":"New"},"link":true}
            ]}"""
        )

        carousel shouldBeEqualTo PushCarousel(
            listOf(
                PushCarousel.Card("p-1", "https://cdn.example.com/1.png", title = "Shoes", subtitle = "New in", link = "app://shoes"),
                PushCarousel.Card("p-2", "https://cdn.example.com/2.png", title = null, subtitle = null, link = null),
                PushCarousel.Card("p-3", "https://cdn.example.com/3.png", title = null, subtitle = null, link = null)
            )
        )
    }

    // Services checks these formats before it sends. The SDK draws and reports what it gets.
    @Test
    fun parse_givenIdsImagesAndLinksInAnyFormat_expectThemKeptAsWritten() {
        val carousel = PushCarousel.parse(
            """{"v":1,"cards":[
                {"id":"Summer Sale / Shoes & Bags","image":"http://cdn.example.com/1.png","link":"https:///sale"},
                {"id":"${"x".repeat(100)}","image":"not a url","link":"/relative/path"}
            ]}"""
        )

        carousel shouldBeEqualTo PushCarousel(
            listOf(
                PushCarousel.Card("Summer Sale / Shoes & Bags", "http://cdn.example.com/1.png", title = null, subtitle = null, link = "https:///sale"),
                PushCarousel.Card("x".repeat(100), "not a url", title = null, subtitle = null, link = "/relative/path")
            )
        )
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
}
