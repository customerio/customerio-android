package io.customer.datapipelines

import io.customer.commontest.config.TestConfig
import io.customer.datapipelines.handoff.gateway
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.stubs.NewestFirstDispatcher
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.identifyEvents
import io.customer.datapipelines.testutils.utils.screenEvents
import io.customer.datapipelines.testutils.utils.trackEvents
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.events.Metric
import io.customer.sdk.events.TrackMetric
import io.customer.sdk.util.EventNames
import io.mockk.every
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

/**
 * An event belongs to the user at the moment it is recorded, even when Segment processes it before an
 * earlier identify or clearIdentify, or after a later one.
 */
class EventUserTest : JUnitTest(dispatcher = StandardTestDispatcher()) {

    private lateinit var output: OutputReaderPlugin
    private lateinit var newestFirst: NewestFirstDispatcher

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfiguration { sdkConfig { autoAddCustomerIODestination(true) } })

        output = OutputReaderPlugin()
        analytics.add(output)
        // Segment starts up in order; only the calls each test makes are reordered
        @Suppress("OPT_IN_USAGE")
        delegate.testScope.runCurrent()
        newestFirst = NewestFirstDispatcher(delegate.testScope)
        delegate.testCoroutineConfiguration.analyticsDispatcher = newestFirst
    }

    private fun userOf(event: String) = output.trackEvents.single { it.event == event }.userId

    private fun givenIdentified(userId: String) {
        sdkInstance.identify(userId)
        newestFirst.runAll()
        output.reset()
    }

    @Test
    fun identify_givenSwitchWithPushToken_expectDeviceMovedToNewUser() {
        every { SDKComponent.android().globalPreferenceStore.getDeviceToken() } returns "token"
        givenIdentified("a")

        sdkInstance.identify("b")
        newestFirst.runAll()

        userOf(EventNames.DEVICE_DELETE) shouldBeEqualTo "a"
        userOf(EventNames.DEVICE_UPDATE) shouldBeEqualTo "b"
    }

    @Test
    fun events_givenRightAfterSwitch_expectNewUser() {
        givenIdentified("a")

        sdkInstance.identify("b")
        sdkInstance.track("event")
        sdkInstance.screen("screen")
        sdkInstance.trackMetric(TrackMetric.Push(metric = Metric.Opened, deliveryId = "delivery", deviceToken = "token"))
        // How the lifecycle and automatic screen plugins send
        analytics.gateway().track("lifecycle")
        analytics.gateway().screen("automatic")
        newestFirst.runAll()

        userOf("event") shouldBeEqualTo "b"
        output.screenEvents.map { it.userId } shouldBeEqualTo listOf("b", "b")
        userOf(EventNames.METRIC_DELIVERY) shouldBeEqualTo "b"
        userOf("lifecycle") shouldBeEqualTo "b"
    }

    @Test
    fun track_givenRightBeforeSwitch_expectPreviousUser() {
        givenIdentified("a")

        // Kept back until the switch is done
        sdkInstance.track("event")
        sdkInstance.identify("b")
        newestFirst.runAll()

        userOf("event") shouldBeEqualTo "a"
    }

    @Test
    fun track_givenRightAfterFirstLogin_expectUser() {
        sdkInstance.identify("a")
        sdkInstance.track("event")
        newestFirst.runAll()

        userOf("event") shouldBeEqualTo "a"
    }

    @Test
    fun events_givenRightAfterClearIdentify_expectNoUser() {
        givenIdentified("a")

        sdkInstance.clearIdentify()
        sdkInstance.track("event")
        sdkInstance.setProfileAttributes(mapOf("plan" to "free"))
        newestFirst.runAll()

        userOf("event") shouldBeEqualTo ""
        output.identifyEvents.single().userId shouldBeEqualTo ""
    }

    @Test
    fun setProfileAttributes_givenTwiceAfterClearIdentify_expectNoUser() {
        givenIdentified("a")

        sdkInstance.clearIdentify()
        sdkInstance.setProfileAttributes(mapOf("plan" to "free"))
        newestFirst.runAll()
        sdkInstance.setProfileAttributes(mapOf("plan" to "pro"))
        newestFirst.runAll()

        sdkInstance.userId shouldBeEqualTo null
        output.identifyEvents.map { it.userId } shouldBeEqualTo listOf("", "")
    }

    @Test
    fun track_givenRightBeforeClearIdentify_expectUser() {
        givenIdentified("a")

        sdkInstance.track("event")
        sdkInstance.clearIdentify()
        newestFirst.runAll()

        userOf("event") shouldBeEqualTo "a"
    }
}
