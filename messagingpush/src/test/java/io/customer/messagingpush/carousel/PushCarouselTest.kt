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

    @Test
    fun parse_givenFieldsOfTheWrongType_expectCarouselRefused() {
        val card2 = """{"id":"p-2","image":"https://cdn.example.com/2.png"}"""
        listOf(
            """{"v":"1","cards":[{"id":"p-1","image":"https://cdn.example.com/1.png"},$card2]}""",
            """{"v":1.5,"cards":[{"id":"p-1","image":"https://cdn.example.com/1.png"},$card2]}""",
            """{"v":1,"cards":[{"id":1,"image":"https://cdn.example.com/1.png"},$card2]}""",
            """{"v":1,"cards":[{"id":"p-1","image":"https://cdn.example.com/1.png","title":3},$card2]}""",
            """{"v":1,"cards":["p-1",$card2]}""",
            """{"v":1,"cards":{"p-1":$card2}}""",
            """{"v":1,"cards":[""",
            "https:// is not a carousel"
        ).forEach { json -> PushCarousel.parse(json) shouldBeEqualTo null }
    }

    @Test
    fun parse_givenEmptyOrNullOptionalFields_expectThemAbsent() {
        val carousel = PushCarousel.parse(
            """{"v":1,"cards":[
                {"id":"p-1","image":"https://cdn.example.com/1.png","title":"Shoes","subtitle":"New in","link":"app://shoes"},
                {"id":"p-2","image":"https://cdn.example.com/2.png","title":"","subtitle":null,"link":""}
            ]}"""
        )

        carousel shouldBeEqualTo PushCarousel(
            listOf(
                PushCarousel.Card("p-1", "https://cdn.example.com/1.png", title = "Shoes", subtitle = "New in", link = "app://shoes"),
                PushCarousel.Card("p-2", "https://cdn.example.com/2.png", title = null, subtitle = null, link = null)
            )
        )
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
}
