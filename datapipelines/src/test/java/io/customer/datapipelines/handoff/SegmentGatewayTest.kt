package io.customer.datapipelines.handoff

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.TrackEvent
import com.segment.analytics.kotlin.core.emptyJsonObject
import com.segment.analytics.kotlin.core.platform.EnrichmentClosure
import io.customer.commontest.core.JUnit5Test
import io.customer.datapipelines.testutils.extensions.registerSegmentGatewayFactory
import io.customer.sdk.core.di.SDKComponent
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeInstanceOf
import org.junit.jupiter.api.Test

class SegmentGatewayTest : JUnit5Test() {

    @Test
    fun gateway_givenNoFactoryRegistered_expectCallsMadeOnAnalyticsUnchanged() {
        val analytics = mockk<Analytics>(relaxed = true)
        val properties = buildJsonObject { put("key", JsonPrimitive("value")) }

        val gateway = analytics.gateway()
        gateway.track("event", properties)
        gateway.screen("screen")
        gateway.reset()

        gateway.shouldBeInstanceOf<LoggingSegmentGateway>()
        verify(exactly = 1) { analytics.track("event", properties) }
        verify(exactly = 1) { analytics.screen("screen") }
        verify(exactly = 1) { analytics.reset() }
    }

    @Test
    fun track_givenUserSavedByEarlierLaunch_expectThatUser() {
        val analytics = mockk<Analytics>(relaxed = true)
        every { analytics.userId() } returns "saved"

        userOfTrackedEvent(analytics) shouldBeEqualTo "saved"
    }

    @Test
    fun track_givenNoUserYet_expectUserLeftToSegment() {
        val analytics = mockk<Analytics>(relaxed = true)
        every { analytics.userId() } returns null

        analytics.gateway().track("event")

        verify(exactly = 1) { analytics.track("event", emptyJsonObject, null) }
    }

    @Test
    fun track_givenUserSetByEnrichment_expectThatUser() {
        val analytics = mockk<Analytics>(relaxed = true)
        analytics.gateway().identify("current", emptyJsonObject, JsonObject.serializer())

        userOfTrackedEvent(analytics) { event -> event?.apply { userId = "pinned" } } shouldBeEqualTo "pinned"
    }

    /** The user the enrichment handed to Segment puts on an event Segment gave another user. */
    private fun userOfTrackedEvent(analytics: Analytics, enrichment: EnrichmentClosure? = null): String? {
        val handedOff = slot<EnrichmentClosure>()
        analytics.gateway().track("event", emptyJsonObject, JsonObject.serializer(), enrichment)
        verify { analytics.track("event", emptyJsonObject, any<SerializationStrategy<JsonObject>>(), capture(handedOff)) }
        return handedOff.captured(TrackEvent(emptyJsonObject, "event").apply { userId = "other" })?.userId
    }

    @Test
    fun gateway_givenSameAnalytics_expectSameGateway() {
        val analytics = mockk<Analytics>(relaxed = true)

        analytics.gateway() shouldBe analytics.gateway()
    }

    @Test
    fun gateway_givenFactoryRegistered_expectFactoryGateway() {
        val analytics = mockk<Analytics>(relaxed = true)
        val wrapped = mockk<SegmentGateway>(relaxed = true)
        SDKComponent.registerSegmentGatewayFactory { wrapped }

        analytics.gateway() shouldBe wrapped
    }

    @Test
    fun gateway_expectNoStrongReferenceToAnalytics() {
        // The cache is keyed by the instance, so a strong reference from the value would pin it forever
        val heldTypes = AnalyticsSegmentGateway::class.java.declaredFields.map { it.type }

        heldTypes.contains(Analytics::class.java) shouldBe false
    }
}
