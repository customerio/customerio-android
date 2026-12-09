package io.customer.datapipelines

import io.customer.commontest.config.TestConfig
import io.customer.commontest.util.ScopeProviderStub
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.extensions.encodeToJsonValue
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.trackEvents
import io.customer.sdk.communication.Event
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.customer.sdk.util.EventNames
import kotlinx.serialization.json.JsonObject
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

class PushCarouselCardOpenedEventTest : JUnitTest() {
    private lateinit var outputReaderPlugin: OutputReaderPlugin

    override fun setup(testConfig: TestConfig) {
        super.setup(
            testConfiguration {
                // Delivers each published event to its subscribers before publish returns.
                diGraph { sdk { overrideDependency<ScopeProvider>(ScopeProviderStub.Unconfined()) } }
            }
        )
        outputReaderPlugin = OutputReaderPlugin()
        analytics.add(outputReaderPlugin)
    }

    @Test
    fun publish_givenCardOpened_expectOpenedTrackedWithCardAsActionName() {
        SDKComponent.eventBus.publish(
            Event.TrackPushCarouselCardOpenedEvent(deliveryId = "delivery-id", deviceToken = "device-token", cardId = "p-2")
        )

        val tracked = outputReaderPlugin.trackEvents.single()
        tracked.event shouldBeEqualTo EventNames.METRIC_DELIVERY
        tracked.properties shouldBeEqualTo JsonObject(
            mapOf(
                ("metric" to "opened").encodeToJsonValue(),
                ("deliveryId" to "delivery-id").encodeToJsonValue(),
                ("recipient" to "device-token").encodeToJsonValue(),
                ("actionName" to "p-2").encodeToJsonValue()
            )
        )
    }
}
