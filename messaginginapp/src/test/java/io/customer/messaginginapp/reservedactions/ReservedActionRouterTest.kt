package io.customer.messaginginapp.reservedactions

import android.app.Activity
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
import org.amshove.kluent.shouldContain
import org.junit.jupiter.api.Test

/** What each reserved action does, and the strict defaults that block tap actions. */
class ReservedActionRouterTest {
    private val pushPermission: PushPermissionController = mockk(relaxed = true)
    private val eventBus: EventBus = mockk(relaxed = true)
    private val activity: Activity = mockk(relaxed = true)
    private val message = Message(messageId = "message-id", queueId = "queue-id")
    private var identifiedUserId: String? = "user-1"
    private val router = ReservedActionRouter(pushPermission, eventBus, mockk<Logger>(relaxed = true)) { identifiedUserId }

    private fun run(action: String) = router.run(requireNotNull(ReservedActionParser.parse(action)), message, activity)

    @Test
    fun run_givenPushActions_expectDelegatedToPushPermission() {
        run(ReservedActionUrls.REQUEST_PUSH_PERMISSION)
        run(ReservedActionUrls.OPEN_NOTIFICATION_SETTINGS)

        assertCalledOnce { pushPermission.requestPermission(activity) }
        assertCalledOnce { pushPermission.openNotificationSettings(activity) }
    }

    @Test
    fun run_givenTrackEventWithProperties_expectEventPublished() {
        run("customerio://track-event?name=wishlist_added&properties=%7B%22category%22%3A%22sneakers%22%7D")

        assertCalledOnce { eventBus.publish(Event.InAppTrackEvent(userId = "user-1", name = "wishlist_added", properties = mapOf("category" to "sneakers"))) }
    }

    @Test
    fun run_givenTrackEventWithoutProperties_expectEventPublishedWithNone() {
        run("customerio://track-event?name=opened_offer")

        assertCalledOnce { eventBus.publish(Event.InAppTrackEvent(userId = "user-1", name = "opened_offer", properties = emptyMap())) }
    }

    @Test
    fun run_givenTrackEventWithEmptyName_expectIgnored() {
        run("customerio://track-event?name=")
        run("customerio://track-event?name=%20%20")
        run("customerio://track-event")

        assertCalledNever { eventBus.publish(any()) }
    }

    @Test
    fun run_givenTrackEventWithInvalidProperties_expectIgnored() {
        run("customerio://track-event?name=wishlist_added&properties=not-json")
        run("customerio://track-event?name=wishlist_added&properties=%5B1%5D")

        assertCalledNever { eventBus.publish(any()) }
    }

    @Test
    fun run_givenSetProfileAttribute_expectJsonLiteralPublished() {
        run("customerio://set-profile-attribute?name=interest_sneakers&value=true")
        run("customerio://set-profile-attribute?name=shoe_size&value=42")
        run("customerio://set-profile-attribute?name=tier&value=gold")
        run("customerio://set-profile-attribute?name=nickname&value=%22Momo%22")

        assertCalledOnce { eventBus.publish(Event.InAppProfileAttributesEvent("user-1", mapOf("interest_sneakers" to true))) }
        assertCalledOnce { eventBus.publish(Event.InAppProfileAttributesEvent("user-1", mapOf("shoe_size" to 42L))) }
        assertCalledOnce { eventBus.publish(Event.InAppProfileAttributesEvent("user-1", mapOf("tier" to "gold"))) }
        assertCalledOnce { eventBus.publish(Event.InAppProfileAttributesEvent("user-1", mapOf("nickname" to "Momo"))) }
    }

    @Test
    fun run_givenNamesWithSurroundingSpaces_expectTrimmedNamesPublished() {
        run("customerio://track-event?name=%20opened_offer%20")
        run("customerio://set-profile-attribute?name=%20tier%20&value=gold")

        assertCalledOnce { eventBus.publish(Event.InAppTrackEvent(userId = "user-1", name = "opened_offer", properties = emptyMap())) }
        assertCalledOnce { eventBus.publish(Event.InAppProfileAttributesEvent("user-1", mapOf("tier" to "gold"))) }
    }

    @Test
    fun run_givenGuardedAttributeNames_expectIgnored() {
        listOf("email", "Email", "id", "cio_id", "cio_subscription_preferences", "_internal", "").forEach { name ->
            run("customerio://set-profile-attribute?name=$name&value=%22blocked%40example.com%22")
        }

        assertCalledNever { eventBus.publish(any()) }
    }

    @Test
    fun run_givenAttributeWithoutValueOrNullValue_expectIgnored() {
        run("customerio://set-profile-attribute?name=tier")
        run("customerio://set-profile-attribute?name=tier&value=null")

        assertCalledNever { eventBus.publish(any()) }
    }

    @Test
    fun run_givenAnonymousProfile_expectTapActionsIgnored() {
        identifiedUserId = null

        run("customerio://track-event?name=wishlist_added")
        run("customerio://set-profile-attribute?name=interest_sneakers&value=true")

        assertCalledNever { eventBus.publish(any()) }
    }

    @Test
    fun run_givenProfileSwitchedBetweenTaps_expectEachEventCarriesTheTappingProfile() {
        run("customerio://track-event?name=opened_offer")
        identifiedUserId = "user-2"
        run("customerio://track-event?name=opened_offer")

        assertCalledOnce { eventBus.publish(Event.InAppTrackEvent(userId = "user-1", name = "opened_offer", properties = emptyMap())) }
        assertCalledOnce { eventBus.publish(Event.InAppTrackEvent(userId = "user-2", name = "opened_offer", properties = emptyMap())) }
    }

    @Test
    fun toString_givenTapActions_expectNoValues() {
        val track = ReservedActionParser.parse("customerio://track-event?name=wishlist_added&properties=%7B%22email%22%3A%22a%40example.com%22%7D")
        val attribute = ReservedActionParser.parse("customerio://set-profile-attribute?name=nickname&value=%22secret-value%22")

        track.toString() shouldBeEqualTo "TrackEvent(name=wishlist_added)"
        attribute.toString() shouldBeEqualTo "SetProfileAttribute(name=nickname)"
    }

    @Test
    fun run_givenIgnoredAction_expectLogWithoutValues() {
        val logger: Logger = mockk(relaxed = true)
        val messages = mutableListOf<String>()
        every { logger.info(capture(messages), any()) } returns Unit
        val loggingRouter = ReservedActionRouter(pushPermission, eventBus, logger) { null }

        loggingRouter.run(requireNotNull(ReservedActionParser.parse("customerio://set-profile-attribute?name=nickname&value=%22secret-value%22")), message, activity)
        loggingRouter.run(requireNotNull(ReservedActionParser.parse("customerio://track-event?name=wishlist_added&properties=%7B%22k%22%3A%22secret-value%22%7D")), message, activity)

        messages.size shouldBeEqualTo 2
        messages.none { it.contains("secret-value") } shouldBe true
        messages[0] shouldContain "nickname"
        messages[1] shouldContain "wishlist_added"
    }

    @Test
    fun run_givenAnonymousProfile_expectPushActionsStillRun() {
        identifiedUserId = null

        run(ReservedActionUrls.REQUEST_PUSH_PERMISSION)

        assertCalledOnce { pushPermission.requestPermission(activity) }
    }

    @Test
    fun isAttributeNameAllowed_givenNames_expectGuardApplied() {
        ReservedActionPolicy.isAttributeNameAllowed("interest_sneakers") shouldBe true
        ReservedActionPolicy.isAttributeNameAllowed("identity_verified") shouldBe true
        ReservedActionPolicy.isAttributeNameAllowed("emails_opt_in") shouldBe true
        ReservedActionPolicy.isAttributeNameAllowed(" id ") shouldBe false
        ReservedActionPolicy.isAttributeNameAllowed("CIO_ID") shouldBe false
        ReservedActionPolicy.isAttributeNameAllowed("_x") shouldBe false
    }
}
