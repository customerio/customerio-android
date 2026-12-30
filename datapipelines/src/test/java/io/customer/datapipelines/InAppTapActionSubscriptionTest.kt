package io.customer.datapipelines

import com.segment.analytics.kotlin.core.Analytics
import com.segment.analytics.kotlin.core.BaseEvent
import com.segment.analytics.kotlin.core.platform.Plugin
import io.customer.commontest.config.TestConfig
import io.customer.datapipelines.testutils.core.JUnitTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.extensions.encodeToJsonValue
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.identifyEvents
import io.customer.datapipelines.testutils.utils.trackEvents
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.customer.sdk.core.util.CioLogLevel
import io.customer.sdk.core.util.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldContain
import org.amshove.kluent.shouldNotContain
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

    /** Records debug lines so tests can check what the SDK logs. */
    private class RecordingLogger : Logger {
        val debugLines: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override var logLevel: CioLogLevel = CioLogLevel.DEBUG
        override fun setLogDispatcher(dispatcher: ((CioLogLevel, String) -> Unit)?) = Unit
        override fun info(message: String, tag: String?) = Unit
        override fun debug(message: String, tag: String?) {
            debugLines += message
        }
        override fun error(message: String, tag: String?, throwable: Throwable?) = Unit
    }

    private val recordingLogger = RecordingLogger()

    override fun setup(testConfig: TestConfig) {
        every { mockEventBus.subscribe(Event.InAppTrackEvent::class, capture(trackHandler)) } returns mockk()
        every { mockEventBus.subscribe(Event.InAppProfileAttributesEvent::class, capture(attributesHandler)) } returns mockk()
        super.setup(
            testConfiguration {
                diGraph {
                    sdk {
                        overrideDependency<EventBus>(mockEventBus)
                        overrideDependency<Logger>(recordingLogger)
                    }
                }
            }
        )
        outputReaderPlugin = OutputReaderPlugin()
        analytics.add(outputReaderPlugin)
    }

    private fun trackTap(userId: String?, anonymousId: String = "anonymous-at-tap") = Event.InAppTrackEvent(userId = userId, anonymousId = anonymousId, name = "wishlist_added", properties = mapOf("category" to "sneakers", "count" to 2L))
    private fun attributesTap(userId: String) = Event.InAppProfileAttributesEvent(userId = userId, attributes = mapOf("interest_sneakers" to true))
    private val tappedTracks get() = outputReaderPlugin.trackEvents.filter { it.event == "wishlist_added" }
    private val tappedTraits get() = outputReaderPlugin.identifyEvents.filter { it.traits.containsKey("interest_sneakers") }

    @Test
    fun inAppTrackEvent_givenTappingProfileStillIdentified_expectTrackedForThatProfile() = runTest {
        sdkInstance.identify("user-1")

        trackHandler.captured.invoke(trackTap("user-1"))

        tappedTracks.size shouldBeEqualTo 1
        val tracked = tappedTracks.last()
        tracked.userId shouldBeEqualTo "user-1"
        tracked.properties shouldContain ("category" to "sneakers").encodeToJsonValue()
        tracked.properties shouldContain ("count" to 2L).encodeToJsonValue()
    }

    @Test
    fun inAppTrackEvent_givenIdentityChangedWhileProcessing_expectPinnedToTappingProfile() = runTest {
        sdkInstance.identify("user-1")
        // Stands in for Segment applying a newer identity while the event is being processed
        analytics.add(
            object : Plugin {
                override val type: Plugin.Type = Plugin.Type.Enrichment
                override lateinit var analytics: Analytics
                override fun execute(event: BaseEvent): BaseEvent = event.apply { userId = "user-2" }
            }
        )

        trackHandler.captured.invoke(trackTap("user-1"))

        tappedTracks.single().userId shouldBeEqualTo "user-1"
    }

    @Test
    fun inAppTrackEvent_givenProfileSwitchedBeforeDelivery_expectDropped() = runTest {
        sdkInstance.identify("user-1")
        val tap = trackTap("user-1")
        sdkInstance.identify("user-2")

        trackHandler.captured.invoke(tap)

        tappedTracks.size shouldBeEqualTo 0
    }

    @Test
    fun inAppTrackEvent_givenLoggedOutBeforeDelivery_expectDropped() = runTest {
        sdkInstance.identify("user-1")
        val tap = trackTap("user-1")
        sdkInstance.clearIdentify()

        trackHandler.captured.invoke(tap)

        tappedTracks.size shouldBeEqualTo 0
    }

    @Test
    fun inAppTrackEvent_givenAnonymousTap_expectTrackedUnderAnonymousId() = runTest {
        val anonymousId = sdkInstance.anonymousId

        trackHandler.captured.invoke(trackTap(userId = null, anonymousId = anonymousId))

        val tracked = tappedTracks.single()
        tracked.userId shouldBeEqualTo ""
        tracked.anonymousId shouldBeEqualTo anonymousId
    }

    @Test
    fun inAppTrackEvent_givenAnonymousTapThenIdentified_expectStillTrackedAnonymously() = runTest {
        val tap = trackTap(userId = null, anonymousId = sdkInstance.anonymousId)
        sdkInstance.identify("user-1")

        trackHandler.captured.invoke(tap)

        val tracked = tappedTracks.single()
        tracked.userId shouldBeEqualTo ""
        tracked.anonymousId shouldBeEqualTo tap.anonymousId
        sdkInstance.userId shouldBeEqualTo "user-1"
    }

    @Test
    fun inAppProfileAttributesEvent_givenTappingProfileStillIdentified_expectTraitsSentForThatProfile() = runTest {
        sdkInstance.identify("user-1")

        attributesHandler.captured.invoke(attributesTap("user-1"))

        tappedTraits.size shouldBeEqualTo 1
        tappedTraits.last().userId shouldBeEqualTo "user-1"
        tappedTraits.last().traits shouldContain ("interest_sneakers" to true).encodeToJsonValue()
    }

    @Test
    fun inAppProfileAttributesEvent_givenProfileSwitchedBeforeDelivery_expectDroppedAndProfileKept() = runTest {
        sdkInstance.identify("user-1")
        val tap = attributesTap("user-1")
        sdkInstance.identify("user-2")

        attributesHandler.captured.invoke(tap)

        tappedTraits.size shouldBeEqualTo 0
        sdkInstance.userId shouldBeEqualTo "user-2"
    }

    @Test
    fun inAppProfileAttributesEvent_givenLoggedOutBeforeDelivery_expectDroppedAndStillLoggedOut() = runTest {
        sdkInstance.identify("user-1")
        val tap = attributesTap("user-1")
        sdkInstance.clearIdentify()

        attributesHandler.captured.invoke(tap)

        tappedTraits.size shouldBeEqualTo 0
        sdkInstance.isUserIdentified shouldBeEqualTo false
    }

    @Test
    fun inAppProfileAttributesEvent_givenIdentifyRunningWhenTapArrives_expectTapWaitsThenDropped() {
        sdkInstance.identify("user-1")

        val tapStateWhileIdentifyRuns = runTapWhileIdentifyHoldsLock(nextUserId = "user-2") {
            attributesHandler.captured.invoke(attributesTap("user-1"))
        }

        sdkInstance.userId shouldBeEqualTo "user-2"
        tappedTraits.size shouldBeEqualTo 0
        tapStateWhileIdentifyRuns shouldBeEqualTo Thread.State.BLOCKED
    }

    @Test
    fun inAppTrackEvent_givenIdentifyRunningWhenTapArrives_expectTapWaitsThenDropped() {
        sdkInstance.identify("user-1")

        val tapStateWhileIdentifyRuns = runTapWhileIdentifyHoldsLock(nextUserId = "user-2") {
            trackHandler.captured.invoke(trackTap("user-1"))
        }

        tappedTracks.size shouldBeEqualTo 0
        tapStateWhileIdentifyRuns shouldBeEqualTo Thread.State.BLOCKED
    }

    /**
     * Parks identify([nextUserId]) inside the SDK lock (in its UserChangedEvent publish), runs [tap] on another
     * thread until it blocks or finishes, then lets identify finish. Returns the tap thread's state while identify ran.
     */
    private fun runTapWhileIdentifyHoldsLock(nextUserId: String, tap: suspend () -> Unit): Thread.State {
        val identifyInsideLock = CountDownLatch(1)
        val releaseIdentify = CountDownLatch(1)
        every { mockEventBus.publish(match { it is Event.UserChangedEvent && it.userId == nextUserId }) } answers {
            identifyInsideLock.countDown()
            releaseIdentify.await(5, TimeUnit.SECONDS)
        }
        val identifyThread = thread { sdkInstance.identify(nextUserId) }
        identifyInsideLock.await(5, TimeUnit.SECONDS) shouldBeEqualTo true

        val tapThread = thread { runBlocking { tap() } }
        val deadline = System.currentTimeMillis() + 5_000
        while (tapThread.state != Thread.State.BLOCKED && tapThread.state != Thread.State.TERMINATED && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait()
        }
        val tapState = tapThread.state
        releaseIdentify.countDown()
        identifyThread.join(5_000)
        tapThread.join(5_000)
        return tapState
    }

    @Test
    fun inAppTrackEvent_givenIdentityChangedWhileProcessing_expectAnonymousIdPinnedToo() = runTest {
        sdkInstance.identify("user-1")
        val anonymousIdAtTap = sdkInstance.anonymousId
        analytics.add(identityRewriter())

        trackHandler.captured.invoke(trackTap("user-1"))

        val tracked = tappedTracks.single()
        tracked.userId shouldBeEqualTo "user-1"
        tracked.anonymousId shouldBeEqualTo anonymousIdAtTap
    }

    @Test
    fun inAppProfileAttributesEvent_givenIdentityChangedWhileProcessing_expectUserIdAndAnonymousIdPinned() = runTest {
        sdkInstance.identify("user-1")
        val anonymousIdAtTap = sdkInstance.anonymousId
        analytics.add(identityRewriter())

        attributesHandler.captured.invoke(attributesTap("user-1"))

        val sent = tappedTraits.single()
        sent.userId shouldBeEqualTo "user-1"
        sent.anonymousId shouldBeEqualTo anonymousIdAtTap
    }

    @Test
    fun inAppTrackEvent_givenPropertyValues_expectDebugLogListsKeysOnly() = runTest {
        sdkInstance.identify("user-1")

        trackHandler.captured.invoke(trackTap("user-1"))

        val trackLines = recordingLogger.debugLines.filter { it.startsWith("track an event with name wishlist_added") }
        trackLines shouldBeEqualTo listOf("track an event with name wishlist_added and attributes [category, count]")
        trackLines.single() shouldNotContain "sneakers"
    }

    /** Stands in for Segment applying a newer identity while the event is being processed. */
    private fun identityRewriter() = object : Plugin {
        override val type: Plugin.Type = Plugin.Type.Enrichment
        override lateinit var analytics: Analytics
        override fun execute(event: BaseEvent): BaseEvent = event.apply {
            userId = "user-2"
            anonymousId = "anonymous-of-user-2"
        }
    }

    @Test
    fun identifiedUserId_givenIdentifyAndLogout_expectFollowsIdentitySynchronously() {
        sdkInstance.identifiedUserId shouldBeEqualTo null

        sdkInstance.identify("user-1")
        sdkInstance.identifiedUserId shouldBeEqualTo "user-1"

        sdkInstance.identify("user-2")
        sdkInstance.identifiedUserId shouldBeEqualTo "user-2"

        sdkInstance.clearIdentify()
        sdkInstance.identifiedUserId shouldBeEqualTo null
    }
}
