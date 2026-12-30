package io.customer.datapipelines

import com.segment.analytics.kotlin.core.Connection
import com.segment.analytics.kotlin.core.HTTPClient
import com.segment.analytics.kotlin.core.TrackEvent
import com.segment.analytics.kotlin.core.emptyJsonObject
import io.customer.commontest.config.TestConfig
import io.customer.datapipelines.handoff.AnalyticsSegmentGateway
import io.customer.datapipelines.handoff.gateway
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.stubs.NewestFirstDispatcher
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.identifyEvents
import io.customer.datapipelines.testutils.utils.screenEvents
import io.customer.datapipelines.testutils.utils.settingsDefault
import io.customer.datapipelines.testutils.utils.trackEvents
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.events.Metric
import io.customer.sdk.events.TrackMetric
import io.customer.sdk.util.EventNames
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

    private fun anonymousIdOf(event: String) = output.trackEvents.single { it.event == event }.anonymousId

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
    fun track_givenRightBeforeFirstLogin_expectNoUserButSameAnonymousId() {
        sdkInstance.track("event")
        sdkInstance.identify("a")
        newestFirst.runAll()

        userOf("event") shouldBeEqualTo ""
        // What connects the event to the person once they are identified
        anonymousIdOf("event") shouldBeEqualTo output.identifyEvents.single().anonymousId
    }

    @Test
    fun track_givenBeforeLogoutWithNoUser_expectNotTheNextUser() {
        val anonymousId = sdkInstance.anonymousId

        sdkInstance.track("event")
        sdkInstance.clearIdentify()
        sdkInstance.identify("b")
        newestFirst.runAll()

        userOf("event") shouldBeEqualTo ""
        anonymousIdOf("event") shouldBeEqualTo anonymousId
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
    fun clearIdentify_givenOnAnotherThreadDuringIdentify_expectItWaitsForTheIdentify() {
        val resetDone = CountDownLatch(1)
        var wasResetDoneDuringIdentify = true
        val traits = object : SerializationStrategy<JsonObject> by JsonObject.serializer() {
            override fun serialize(encoder: Encoder, value: JsonObject) {
                thread {
                    analytics.gateway().reset()
                    resetDone.countDown()
                }
                wasResetDoneDuringIdentify = resetDone.await(200, TimeUnit.MILLISECONDS)
                JsonObject.serializer().serialize(encoder, value)
            }
        }

        analytics.gateway().identify("a", emptyJsonObject, traits)
        resetDone.await(5, TimeUnit.SECONDS) shouldBeEqualTo true

        wasResetDoneDuringIdentify shouldBeEqualTo false
        analytics.gateway().userId() shouldBeEqualTo null
    }

    @Test
    fun setProfileAttributes_givenLoginOnAnotherThreadMeanwhile_expectAttributesNotOnThatUser() {
        val loginDone = CountDownLatch(1)
        val traits = object : SerializationStrategy<JsonObject> by JsonObject.serializer() {
            override fun serialize(encoder: Encoder, value: JsonObject) {
                thread {
                    analytics.gateway().identify("a", emptyJsonObject, JsonObject.serializer())
                    loginDone.countDown()
                }
                // Gives the login time to finish if nothing holds it back
                loginDone.await(200, TimeUnit.MILLISECONDS)
                JsonObject.serializer().serialize(encoder, value)
            }
        }

        analytics.gateway().identify(buildJsonObject { put("plan", "free") }, traits)
        loginDone.await(5, TimeUnit.SECONDS) shouldBeEqualTo true
        newestFirst.runAll()

        output.identifyEvents.single { it.traits.isNotEmpty() }.userId shouldBeEqualTo ""
    }

    @Test
    fun profileAttributes_givenLogoutRightAfterLogin_expectEmpty() {
        sdkInstance.identify("a", mapOf("plan" to "free"))
        sdkInstance.clearIdentify()
        newestFirst.runAll()

        sdkInstance.profileAttributes shouldBeEqualTo emptyMap()
    }

    @Test
    fun events_givenLogoutThenLogin_expectNewAnonymousId() {
        givenIdentified("a")
        val anonymousId = sdkInstance.anonymousId

        sdkInstance.track("before")
        sdkInstance.clearIdentify()
        val newAnonymousId = sdkInstance.anonymousId
        sdkInstance.identify("b")
        newestFirst.runAll()
        sdkInstance.track("after")
        newestFirst.runAll()

        anonymousIdOf("before") shouldBeEqualTo anonymousId
        output.identifyEvents.single().anonymousId shouldBeEqualTo newAnonymousId
        anonymousIdOf("after") shouldBeEqualTo newAnonymousId
        sdkInstance.anonymousId shouldBeEqualTo newAnonymousId
    }

    @Test
    fun identify_givenRightAfterLogoutWithNoUser_expectDeviceNotDeletedFromNewUser() {
        every { SDKComponent.android().globalPreferenceStore.getDeviceToken() } returns "token"
        sdkInstance.registerDeviceToken("token")
        newestFirst.runAll()
        output.reset()

        sdkInstance.clearIdentify()
        sdkInstance.identify("b")
        newestFirst.runAll()

        userOf(EventNames.DEVICE_DELETE) shouldBeEqualTo ""
        userOf(EventNames.DEVICE_UPDATE) shouldBeEqualTo "b"
    }

    @Test
    fun events_givenUserSavedByEarlierLaunch_expectThatUserUntilSwitch() {
        analytics.identify("saved")
        newestFirst.runAll()
        // A launch makes the gateway once Segment has read the saved user
        val gateway = AnalyticsSegmentGateway(analytics)

        gateway.track("before")
        gateway.identify("b", emptyJsonObject, JsonObject.serializer())
        gateway.track("after")
        newestFirst.runAll()

        userOf("before") shouldBeEqualTo "saved"
        userOf("after") shouldBeEqualTo "b"
    }

    @Test
    fun process_givenRightAfterIdentify_expectUser() {
        sdkInstance.identify("a")
        // How the migration from older SDK versions deletes a replaced token
        analytics.gateway().process(TrackEvent(emptyJsonObject, EventNames.DEVICE_DELETE))
        newestFirst.runAll()

        userOf(EventNames.DEVICE_DELETE) shouldBeEqualTo "a"
    }

    @Test
    fun setProfileAttributes_givenTwiceWithNoUser_expectBothSent() {
        sdkInstance.setProfileAttributes(mapOf("plan" to "free"))
        newestFirst.runAll()
        sdkInstance.setProfileAttributes(mapOf("plan" to "pro"))
        newestFirst.runAll()

        sdkInstance.userId shouldBeEqualTo null
        output.identifyEvents.map { it.userId } shouldBeEqualTo listOf("", "")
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

/** Events recorded while Segment waits for its settings, then sent in the order they were recorded. */
class EventUserAtStartupTest : JUnitTest(dispatcher = StandardTestDispatcher()) {

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfiguration { sdkConfig { autoAddCustomerIODestination(true) } })
    }

    private fun givenRecordedAtStartup(calls: () -> Unit): OutputReaderPlugin {
        val output = OutputReaderPlugin()
        analytics.add(output)
        val settings = object : Connection(mockk(), settingsDefault.byteInputStream(), null) {}
        every { anyConstructed<HTTPClient>().settings(any()) } answers {
            calls()
            settings
        }
        @Suppress("OPT_IN_USAGE")
        delegate.testScope.runCurrent()
        return output
    }

    @Test
    fun events_givenBeforeFirstLogin_expectNoUserButSameAnonymousId() {
        val output = givenRecordedAtStartup {
            sdkInstance.track("event")
            sdkInstance.setProfileAttributes(mapOf("plan" to "free"))
            sdkInstance.identify("a")
        }

        val events = listOf(output.trackEvents.single(), output.identifyEvents.first())
        val login = output.identifyEvents.last()
        events.map { it.userId } shouldBeEqualTo listOf("", "")
        events.map { it.anonymousId } shouldBeEqualTo listOf(login.anonymousId, login.anonymousId)
        login.userId shouldBeEqualTo "a"
    }

    @Test
    fun events_givenBeforeLogoutWithNoUser_expectNotTheNextUser() {
        val anonymousId = sdkInstance.anonymousId

        val output = givenRecordedAtStartup {
            sdkInstance.track("event")
            sdkInstance.setProfileAttributes(mapOf("plan" to "free"))
            sdkInstance.clearIdentify()
            sdkInstance.identify("b")
        }

        val events = listOf(output.trackEvents.single(), output.identifyEvents.first())
        events.map { it.userId } shouldBeEqualTo listOf("", "")
        events.map { it.anonymousId } shouldBeEqualTo listOf(anonymousId, anonymousId)
        output.identifyEvents.last().userId shouldBeEqualTo "b"
    }
}
