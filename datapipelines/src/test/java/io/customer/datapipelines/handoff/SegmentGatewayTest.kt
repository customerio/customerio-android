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
import io.mockk.verify
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeInstanceOf
import org.amshove.kluent.shouldNotBeEqualTo
import org.junit.jupiter.api.Test

class SegmentGatewayTest : JUnit5Test() {

    @Test
    fun gateway_givenNoFactoryRegistered_expectCallsMadeOnAnalytics() {
        val analytics = mockk<Analytics>(relaxed = true)
        val properties = buildJsonObject { put("key", JsonPrimitive("value")) }

        val gateway = analytics.gateway()
        gateway.track("event", properties)
        gateway.screen("screen")
        gateway.reset()

        gateway.shouldBeInstanceOf<LoggingSegmentGateway>()
        verify(exactly = 1) { analytics.track("event", properties, any()) }
        verify(exactly = 1) { analytics.screen("screen", enrichment = any()) }
        verify(exactly = 1) { analytics.reset() }
    }

    @Test
    fun track_givenDuringReset_expectUserAndAnonymousIdOfOneSession() {
        val analytics = mockk<Analytics>(relaxed = true)
        val sessions = analytics.captureSessions()
        var anonymousId = "old"
        every { analytics.anonymousId() } answers { anonymousId }
        val gateway = analytics.gateway()
        gateway.identify("user", emptyJsonObject, JsonObject.serializer())
        // Before and after Segment changes the anonymous id
        every { analytics.reset() } answers {
            gateway.track("event")
            anonymousId = "new"
            gateway.track("event")
        }

        gateway.reset()
        gateway.track("event")

        sessions() shouldBeEqualTo listOf("user" to "old", "user" to "old", "" to gateway.anonymousId())
    }

    @Test
    fun track_givenOnAnotherThreadDuringResetOfSavedUser_expectUserAndAnonymousIdOfOneSession() {
        val analytics = mockk<Analytics>(relaxed = true)
        val sessions = analytics.captureSessions()
        every { analytics.userId() } returns "saved"
        every { analytics.anonymousId() } returns "old"
        val gateway = analytics.gateway()
        val otherThread = Thread { gateway.track("event") }
        every { analytics.reset() } answers {
            every { analytics.anonymousId() } returns "new"
            // Gives the other thread time to finish if nothing holds it back
            otherThread.start()
            otherThread.join(500)
            every { analytics.userId() } returns null
        }

        gateway.reset()
        otherThread.join()

        sessions() shouldBeEqualTo listOf("" to gateway.anonymousId())
    }

    @Test
    fun reset_givenEarlierIdentifyPutsOldAnonymousIdBack_expectNewAnonymousId() {
        val analytics = mockk<Analytics>(relaxed = true)
        every { analytics.anonymousId() } returns "old"
        val gateway = analytics.gateway()

        gateway.reset()

        gateway.anonymousId() shouldNotBeEqualTo "old"
    }

    /** The user and anonymous id of each event tracked on this mock, read when the result is called. */
    private fun Analytics.captureSessions(): () -> List<Pair<String, String>> {
        val enrichments = mutableListOf<EnrichmentClosure>()
        every { track(any(), any<JsonObject>(), capture(enrichments)) } returns Unit
        return {
            enrichments.map { enrich ->
                val event = TrackEvent(emptyJsonObject, "event").apply { userId = "" }
                enrich(event)
                event.userId to event.anonymousId
            }
        }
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
