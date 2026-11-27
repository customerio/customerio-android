package io.customer.messagingpush.story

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

class PushStoryTest : JUnitTest() {

    // The services contract fixtures. `device` is what services delivers, and `sdk_input`, where it differs,
    // the story as written; each says whether the SDK shows the story or the fallback.
    @TestFactory
    fun parse_givenContractFixtures_expectStoryOnlyWhereTheContractSaysSo(): List<DynamicTest> {
        val fixtures = File(javaClass.getResource("/push_story")!!.toURI()).listFiles()!!.sorted()
        return fixtures.flatMap { file ->
            val fixture = Json.parseToJsonElement(file.readText()).jsonObject
            val route = fixture.getValue("routes").jsonObject.getValue("android_fcm").jsonObject
            listOf("device" to route.string("expect"), "sdk_input" to fixture.string("sdk_expect"))
                .filter { (payload, _) -> payload in route }
                .map { (payload, expected) ->
                    DynamicTest.dynamicTest("${file.nameWithoutExtension} $payload") {
                        val story = route.getValue(payload).jsonObject[PushStory.DATA_KEY]?.jsonPrimitive?.content
                        (if (PushStory.parse(story) != null) "story" else "fallback") shouldBeEqualTo expected
                    }
                }
        }
    }

    @Test
    fun parse_givenFieldsOfTheWrongType_expectStoryRefused() {
        val page2 = """{"id":"p-2","image":"https://cdn.example.com/2.png"}"""
        listOf(
            """{"v":"1","pages":[{"id":"p-1","image":"https://cdn.example.com/1.png"},$page2]}""",
            """{"v":1.5,"pages":[{"id":"p-1","image":"https://cdn.example.com/1.png"},$page2]}""",
            """{"v":1,"pages":[{"id":1,"image":"https://cdn.example.com/1.png"},$page2]}""",
            """{"v":1,"pages":[{"id":"p-1","image":"https://cdn.example.com/1.png","title":3},$page2]}""",
            """{"v":1,"pages":["p-1",$page2]}""",
            """{"v":1,"pages":{"p-1":$page2}}""",
            """{"v":1,"pages":[""",
            "https:// is not a story"
        ).forEach { json -> PushStory.parse(json) shouldBeEqualTo null }
    }

    @Test
    fun parse_givenEmptyOrNullOptionalFields_expectThemAbsent() {
        val story = PushStory.parse(
            """{"v":1,"pages":[
                {"id":"p-1","image":"https://cdn.example.com/1.png","title":"Shoes","subtitle":"New in","link":"app://shoes"},
                {"id":"p-2","image":"https://cdn.example.com/2.png","title":"","subtitle":null,"link":""}
            ]}"""
        )

        story shouldBeEqualTo PushStory(
            listOf(
                PushStory.Page("p-1", "https://cdn.example.com/1.png", title = "Shoes", subtitle = "New in", link = "app://shoes"),
                PushStory.Page("p-2", "https://cdn.example.com/2.png", title = null, subtitle = null, link = null)
            )
        )
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content
}
