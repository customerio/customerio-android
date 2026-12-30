package io.customer.messaginginapp.reservedactions

import io.customer.commontest.extensions.assertCalledNever
import io.customer.commontest.extensions.assertCalledOnce
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.customer.sdk.core.util.Logger
import io.mockk.every
import io.mockk.mockk
import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.amshove.kluent.shouldContain
import org.junit.jupiter.api.Test

/** When a tap action reads who tapped, and what it logs. [ReservedActionFixturesTest] covers what each link does. */
class InAppTapActionsTest {
    private val eventBus: EventBus = mockk(relaxed = true)
    private val logger: Logger = mockk(relaxed = true)
    private var profile: TappingProfile? = TappingProfile(userId = "user-1", anonymousId = "anonymous-1")
    private val router = ReservedActionRouter(InAppTapActions(eventBus, logger) { profile })

    private fun prepare(action: String) =
        requireNotNull(router.prepare(requireNotNull(ReservedActionParser.parse(action)), Message(messageId = "message-1")))

    @Test
    fun prepare_givenProfileSwitchedBeforeTheWorkRuns_expectTappingProfile() {
        val trackEvent = prepare("customerio://track-event?name=opened_offer")
        val setAttribute = prepare("customerio://set-profile-attribute?name=tier&value=gold")
        profile = TappingProfile(userId = "user-2", anonymousId = "anonymous-2")

        trackEvent(null)
        setAttribute(null)

        assertCalledOnce { eventBus.publish(Event.InAppTrackEvent("user-1", "anonymous-1", "opened_offer", emptyMap())) }
        assertCalledOnce { eventBus.publish(Event.InAppProfileAttributesEvent("user-1", mapOf("tier" to "gold"))) }
    }

    @Test
    fun prepare_givenAnonymousPersonIdentifiedBeforeTheWorkRuns_expectEventStaysAnonymous() {
        profile = TappingProfile(userId = null, anonymousId = "anonymous-1")
        val trackEvent = prepare("customerio://track-event?name=opened_offer")
        profile = TappingProfile(userId = "user-1", anonymousId = "anonymous-1")

        trackEvent(null)

        assertCalledOnce { eventBus.publish(Event.InAppTrackEvent(null, "anonymous-1", "opened_offer", emptyMap())) }
    }

    @Test
    fun prepare_givenWorkNotRun_expectNothingPublishedOrLogged() {
        prepare("customerio://track-event?name=opened_offer")
        prepare("customerio://track-event?name=")

        assertCalledNever { eventBus.publish(any()) }
        assertCalledNever { logger.info(any(), any()) }
    }

    @Test
    fun prepare_givenDataPipelinesNotSetUp_expectIgnored() {
        profile = null

        prepare("customerio://track-event?name=opened_offer")(null)
        prepare("customerio://set-profile-attribute?name=tier&value=gold")(null)

        assertCalledNever { eventBus.publish(any()) }
    }

    @Test
    fun prepare_givenUnknownAction_expectNull() {
        router.prepare(ReservedAction("unknown-action"), Message(messageId = "message-1")).shouldBeNull()
    }

    @Test
    fun run_givenIgnoredAction_expectLogWithNameButNoValue() {
        val messages = mutableListOf<String>()
        every { logger.info(capture(messages), any()) } returns Unit
        profile = TappingProfile(userId = null, anonymousId = "anonymous-1")

        prepare("customerio://set-profile-attribute?name=nickname&value=%22secret-value%22")(null)
        prepare("customerio://track-event?name=wishlist_added&properties=secret-value")(null)

        messages.size shouldBeEqualTo 2
        messages.none { it.contains("secret-value") } shouldBe true
        messages[0] shouldContain "nickname"
        messages[1] shouldContain "wishlist_added"
    }
}
