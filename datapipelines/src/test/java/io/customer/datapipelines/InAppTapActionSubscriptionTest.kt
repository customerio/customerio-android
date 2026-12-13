package io.customer.datapipelines

import io.customer.commontest.config.TestConfig
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.extensions.encodeToJsonValue
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.identifyEvents
import io.customer.datapipelines.testutils.utils.trackEvents
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldContain
import org.junit.jupiter.api.Test

/**
 * The event bus subscriptions that carry in-app tap actions (`customerio://track-event` and
 * `customerio://set-profile-attribute`) into data pipelines. The handlers are captured from a mock
 * EventBus and invoked directly.
 */
class InAppTapActionSubscriptionTest : JUnitTest() {
    private val mockEventBus: EventBus = mockk(relaxed = true)
    private val trackHandler = slot<suspend (Event.InAppTrackEvent) -> Unit>()
    private val attributesHandler = slot<suspend (Event.InAppProfileAttributesEvent) -> Unit>()

    private lateinit var outputReaderPlugin: OutputReaderPlugin

    override fun setup(testConfig: TestConfig) {
        every { mockEventBus.subscribe(Event.InAppTrackEvent::class, capture(trackHandler)) } returns mockk()
        every { mockEventBus.subscribe(Event.InAppProfileAttributesEvent::class, capture(attributesHandler)) } returns mockk()
        super.setup(
            testConfiguration {
                diGraph { sdk { overrideDependency<EventBus>(mockEventBus) } }
            }
        )
        outputReaderPlugin = OutputReaderPlugin()
        analytics.add(outputReaderPlugin)
    }

    @Test
    fun inAppTrackEvent_expectTrackedWithProperties() = runTest {
        trackHandler.captured.invoke(Event.InAppTrackEvent(name = "wishlist_added", properties = mapOf("category" to "sneakers", "count" to 2L)))

        outputReaderPlugin.trackEvents.size shouldBeEqualTo 1
        val tracked = outputReaderPlugin.trackEvents.last()
        tracked.event shouldBeEqualTo "wishlist_added"
        tracked.properties shouldContain ("category" to "sneakers").encodeToJsonValue()
        tracked.properties shouldContain ("count" to 2L).encodeToJsonValue()
    }

    @Test
    fun inAppProfileAttributesEvent_givenIdentifiedProfile_expectTraitsSent() = runTest {
        sdkInstance.identify("user-1")

        attributesHandler.captured.invoke(Event.InAppProfileAttributesEvent(attributes = mapOf("interest_sneakers" to true)))

        val identify = outputReaderPlugin.identifyEvents.last()
        identify.traits shouldContain ("interest_sneakers" to true).encodeToJsonValue()
    }
}
