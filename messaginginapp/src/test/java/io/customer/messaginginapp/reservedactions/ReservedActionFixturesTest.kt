package io.customer.messaginginapp.reservedactions

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.mockk.every
import io.mockk.mockk
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldNotBeNull
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * What each link does, from a file the iOS SDK keeps an identical copy of (`reserved-action-fixtures.json`).
 * Change both copies together. Every link runs as written and as the renderer wraps it.
 */
class ReservedActionFixturesTest {
    private val fixtures: List<JsonObject> = Gson().fromJson(
        requireNotNull(javaClass.classLoader?.getResource("reserved-action-fixtures.json")).readText(),
        Array<JsonObject>::class.java
    ).toList()

    @TestFactory
    fun links(): List<DynamicTest> = fixtures.flatMap { fixture ->
        val link = fixture["link"].asString
        listOf(link, "gist://loadPage?url=${link.replace("&", "%26")}").map { action ->
            DynamicTest.dynamicTest("$action anonymous=${fixture.has("anonymous")}") { check(fixture, action) }
        }
    }

    private fun check(fixture: JsonObject, action: String) {
        val published = mutableListOf<Event>()
        val eventBus: EventBus = mockk(relaxed = true)
        every { eventBus.publish(capture(published)) } returns Unit
        val userId = if (fixture.has("anonymous")) null else "user-1"
        val router = ReservedActionRouter(InAppTapActions(eventBus, mockk(relaxed = true)) { TappingProfile(userId, "anonymous-1") })

        val work = router.prepare(ReservedActionParser.parse(action).shouldNotBeNull(), Message(messageId = "message-1"))
        work.shouldNotBeNull().invoke(null)

        published shouldBeEqualTo when {
            fixture.has("event") -> listOf(
                Event.InAppTrackEvent(
                    userId = userId,
                    anonymousId = "anonymous-1",
                    name = fixture["event"].asString,
                    properties = fixture["properties"].asJsonObject.entrySet().associate { (key, value) -> key to value.asSdkValue() }
                )
            )
            fixture.has("attribute") -> listOf(
                Event.InAppProfileAttributesEvent("user-1", mapOf(fixture["attribute"].asString to fixture["value"].asSdkValue()))
            )
            else -> emptyList()
        }
    }

    private fun JsonElement.asSdkValue(): Any = with(asJsonPrimitive) {
        when {
            isBoolean -> asBoolean
            isString -> asString
            asString.contains('.') -> asDouble
            else -> asLong
        }
    }
}
