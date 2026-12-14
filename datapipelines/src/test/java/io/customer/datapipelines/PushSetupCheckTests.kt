package io.customer.datapipelines

import io.customer.commontest.config.TestConfig
import io.customer.commontest.extensions.random
import io.customer.commontest.util.ScopeProviderStub
import io.customer.datapipelines.testutils.core.DataPipelinesTestConfig
import io.customer.datapipelines.testutils.core.IntegrationTest
import io.customer.datapipelines.testutils.core.testConfiguration
import io.customer.datapipelines.testutils.extensions.deviceToken
import io.customer.datapipelines.testutils.extensions.encodeToJsonValue
import io.customer.datapipelines.testutils.utils.OutputReaderPlugin
import io.customer.datapipelines.testutils.utils.trackEvents
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.customer.sdk.data.model.DeviceTokenType
import io.customer.sdk.data.store.GlobalPreferenceStore
import io.customer.sdk.util.EventNames
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.amshove.kluent.shouldBeEmpty
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldContain
import org.amshove.kluent.shouldHaveSize
import org.amshove.kluent.shouldNotContain
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PushSetupCheckTests : IntegrationTest() {
    private lateinit var globalPreferenceStore: GlobalPreferenceStore
    private lateinit var outputReaderPlugin: OutputReaderPlugin
    private val tokenUnavailableSubscriber = slot<suspend (Event.PushTokenUnavailableEvent) -> Unit>()
    private val registerTokenSubscriber = slot<suspend (Event.RegisterDeviceTokenEvent) -> Unit>()

    // Stateful, since the SDK reads back what it saved
    @Volatile private var storedToken: String? = null

    @Volatile private var storedStatus: String? = null

    @Volatile private var storedReason: String? = null

    @Volatile private var storedDetail: String? = null

    // Widens the gap between the dedup check and the save, for the concurrency test
    @Volatile private var statusReadDelayMillis = 0L

    override fun setup(testConfig: TestConfig) {
        // Each test sets up the SDK with its own configuration
    }

    private fun setupWithConfig(testConfig: DataPipelinesTestConfig = testConfiguration {}) {
        super.setup(
            testConfiguration {
                diGraph {
                    sdk {
                        overrideDependency<ScopeProvider>(ScopeProviderStub.Unconfined())
                        overrideDependency<EventBus>(mockk(relaxed = true))
                    }
                }
            } + testConfig
        )

        globalPreferenceStore = SDKComponent.android().globalPreferenceStore
        every { globalPreferenceStore.getDeviceToken() } answers { storedToken }
        every { globalPreferenceStore.saveDeviceToken(any(), any()) } answers { storedToken = firstArg() }
        every { globalPreferenceStore.getPushSetupStatus() } answers {
            Thread.sleep(statusReadDelayMillis)
            storedStatus
        }
        every { globalPreferenceStore.getPushSetupReason() } answers { storedReason }
        every { globalPreferenceStore.getPushSetupDetail() } answers { storedDetail }
        every { globalPreferenceStore.removePushSetupStatus() } answers {
            storedStatus = null
            storedReason = null
            storedDetail = null
        }
        every { globalPreferenceStore.savePushSetupStatus(any(), any(), any()) } answers {
            storedStatus = firstArg()
            storedReason = secondArg()
            storedDetail = thirdArg()
        }
        verify { SDKComponent.eventBus.subscribe(Event.PushTokenUnavailableEvent::class, capture(tokenUnavailableSubscriber)) }
        verify { SDKComponent.eventBus.subscribe(Event.RegisterDeviceTokenEvent::class, capture(registerTokenSubscriber)) }

        outputReaderPlugin = OutputReaderPlugin()
        analytics.add(outputReaderPlugin)
    }

    private val deviceUpdateEvents
        get() = outputReaderPlugin.trackEvents.filter { it.event == EventNames.DEVICE_UPDATE }

    private val setupFailedEvents
        get() = outputReaderPlugin.trackEvents.filter { it.event == "Push Setup Failed" }

    private fun publishTokenUnavailable(reason: String, detail: String) = runBlocking {
        tokenUnavailableSubscriber.captured(Event.PushTokenUnavailableEvent(reason = reason, detail = detail))
    }

    private fun publishPushModuleToken(token: String = String.random) = runBlocking {
        registerTokenSubscriber.captured(Event.RegisterDeviceTokenEvent(token, DeviceTokenType.TOKEN))
    }

    @Test
    fun pushModuleToken_givenTokenRegistered_expectDeviceUpdateWithOkAndEmptyReasonAndDetail() {
        setupWithConfig()

        publishPushModuleToken()

        deviceUpdateEvents shouldHaveSize 1
        val properties = deviceUpdateEvents.last().properties
        properties shouldContain ("cio_push_setup_status" to "ok").encodeToJsonValue()
        properties shouldContain ("cio_push_setup_reason" to "").encodeToJsonValue()
        properties shouldContain ("cio_push_setup_detail" to "").encodeToJsonValue()
    }

    @Test
    fun appRegisteredToken_givenNoStatus_expectStatusLeftUnknown() {
        setupWithConfig()

        sdkInstance.registerDeviceToken(String.random)

        deviceUpdateEvents shouldHaveSize 1
        val keys = deviceUpdateEvents.last().properties.keys
        keys shouldNotContain "cio_push_setup_status"
        keys shouldNotContain "cio_push_setup_reason"
        keys shouldNotContain "cio_push_setup_detail"
    }

    @Test
    fun migratedToken_givenNoStatus_expectStatusLeftUnknown() {
        setupWithConfig()

        // The internal entry point the tracking migration uses
        sdkInstance.registerDeviceToken(String.random, DeviceTokenType.TOKEN)

        deviceUpdateEvents shouldHaveSize 1
        deviceUpdateEvents.last().properties.keys shouldNotContain "cio_push_setup_status"
    }

    @Test
    fun pushModuleToken_givenBlankToken_expectEarlierFailureKept() {
        setupWithConfig()
        publishTokenUnavailable(reason = "service_unavailable", detail = "service_not_available")

        publishPushModuleToken(token = " ")

        storedStatus shouldBeEqualTo "no_token"
        storedReason shouldBeEqualTo "service_unavailable"
    }

    @Test
    fun setDeviceAttributes_givenAppPassesSetupStatus_expectSdkValueWins() {
        setupWithConfig()
        publishPushModuleToken()

        sdkInstance.setDeviceAttributes(mapOf("cio_push_setup_status" to "app_value"))

        deviceUpdateEvents.last().properties shouldContain ("cio_push_setup_status" to "ok").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenNoStoredToken_expectSetupFailedEventAndNoDeviceUpdate() {
        setupWithConfig()

        publishTokenUnavailable(reason = "firebase_not_configured", detail = "firebase_not_initialized")

        deviceUpdateEvents.shouldBeEmpty()
        setupFailedEvents shouldHaveSize 1
        val properties = setupFailedEvents.last().properties
        properties shouldContain ("cio_push_setup_status" to "no_token").encodeToJsonValue()
        properties shouldContain ("cio_push_setup_reason" to "firebase_not_configured").encodeToJsonValue()
        properties shouldContain ("cio_push_setup_detail" to "firebase_not_initialized").encodeToJsonValue()
        properties shouldContain ("platform" to "android").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenStoredTokenAndIdentified_expectDeviceUpdateOnStoredToken() {
        setupWithConfig()
        val givenToken = String.random
        storedToken = givenToken
        sdkInstance.identify(String.random)

        publishTokenUnavailable(reason = "firebase_not_configured", detail = "firebase_not_initialized")

        setupFailedEvents.shouldBeEmpty()
        val update = deviceUpdateEvents.last()
        update.context.deviceToken shouldBeEqualTo givenToken
        update.properties shouldContain ("cio_push_setup_status" to "no_token").encodeToJsonValue()
        update.properties shouldContain ("cio_push_setup_reason" to "firebase_not_configured").encodeToJsonValue()
        update.properties shouldContain ("cio_push_setup_detail" to "firebase_not_initialized").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenStoredTokenAndPlayServicesMissing_expectDeviceUpdateWithFailure() {
        setupWithConfig()
        storedToken = String.random
        sdkInstance.identify(String.random)

        publishTokenUnavailable(reason = "play_services_unavailable", detail = "service_missing")

        deviceUpdateEvents.last().properties shouldContain ("cio_push_setup_reason" to "play_services_unavailable").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenStoredTokenAndServiceUnavailable_expectNothingSentAndStatusKept() {
        setupWithConfig()
        storedToken = String.random
        sdkInstance.identify(String.random)
        storedStatus = "ok"
        val eventsBefore = outputReaderPlugin.trackEvents.size

        publishTokenUnavailable(reason = "service_unavailable", detail = "service_not_available")

        outputReaderPlugin.trackEvents shouldHaveSize eventsBefore
        storedStatus shouldBeEqualTo "ok"
    }

    @Test
    fun tokenUnavailable_givenStoredTokenAndPlayServicesUpdating_expectNothingSentAndStatusKept() {
        setupWithConfig()
        storedToken = String.random
        sdkInstance.identify(String.random)
        storedStatus = "ok"
        val eventsBefore = outputReaderPlugin.trackEvents.size

        publishTokenUnavailable(reason = "service_unavailable", detail = "service_updating")

        outputReaderPlugin.trackEvents shouldHaveSize eventsBefore
        storedStatus shouldBeEqualTo "ok"
    }

    @Test
    fun tokenUnavailable_givenStoredBadConfigThenServiceUnavailable_expectBadConfigKeptAndNothingSent() {
        setupWithConfig()
        publishTokenUnavailable(reason = "firebase_bad_config", detail = "fis_bad_config")

        // Firebase Installations' backoff after the bad config
        publishTokenUnavailable(reason = "service_unavailable", detail = "fis_unavailable")

        setupFailedEvents shouldHaveSize 1
        storedReason shouldBeEqualTo "firebase_bad_config"
        storedDetail shouldBeEqualTo "fis_bad_config"
    }

    @Test
    fun tokenUnavailable_givenStoredNotConfiguredThenServiceUnavailable_expectNotConfiguredKeptAndNothingSent() {
        setupWithConfig()
        publishTokenUnavailable(reason = "firebase_not_configured", detail = "firebase_not_initialized")

        publishTokenUnavailable(reason = "service_unavailable", detail = "service_not_available")

        setupFailedEvents shouldHaveSize 1
        storedReason shouldBeEqualTo "firebase_not_configured"
    }

    @Test
    fun tokenUnavailable_givenStoredBadConfigThenOtherSetupFailure_expectReplacedAndSent() {
        setupWithConfig()
        publishTokenUnavailable(reason = "firebase_bad_config", detail = "fis_bad_config")

        publishTokenUnavailable(reason = "fcm_auth_failed", detail = "authentication_failed")

        setupFailedEvents shouldHaveSize 2
        storedReason shouldBeEqualTo "fcm_auth_failed"
    }

    @Test
    fun tokenUnavailable_givenNoStoredTokenAndPlayServicesUpdating_expectSetupFailedEvent() {
        setupWithConfig()

        publishTokenUnavailable(reason = "service_unavailable", detail = "service_updating")

        setupFailedEvents shouldHaveSize 1
        setupFailedEvents.last().properties shouldContain ("cio_push_setup_detail" to "service_updating").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenNoStoredTokenAndServiceUnavailable_expectSetupFailedEvent() {
        setupWithConfig()

        publishTokenUnavailable(reason = "service_unavailable", detail = "service_not_available")

        setupFailedEvents shouldHaveSize 1
        setupFailedEvents.last().properties shouldContain ("cio_push_setup_reason" to "service_unavailable").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenStoredTokenAndAnonymous_expectNothingUntilIdentify() {
        setupWithConfig()
        storedToken = String.random

        publishTokenUnavailable(reason = "firebase_bad_config", detail = "fis_bad_config")

        outputReaderPlugin.trackEvents.shouldBeEmpty()

        sdkInstance.identify(String.random)

        deviceUpdateEvents shouldHaveSize 1
        deviceUpdateEvents.last().properties shouldContain ("cio_push_setup_reason" to "firebase_bad_config").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenSameFailureAlreadySaved_expectNotSentAgain() {
        setupWithConfig()
        // As saved by an earlier launch
        storedStatus = "no_token"
        storedReason = "service_unavailable"
        storedDetail = "service_not_available"

        publishTokenUnavailable(reason = "service_unavailable", detail = "service_not_available")

        setupFailedEvents.shouldBeEmpty()
    }

    @Test
    fun tokenUnavailable_givenDetailChanged_expectSentAgain() {
        setupWithConfig()

        publishTokenUnavailable(reason = "token_fetch_failed", detail = "phone_registration_error")
        publishTokenUnavailable(reason = "token_fetch_failed", detail = "missing_instanceid_service")

        setupFailedEvents shouldHaveSize 2
        setupFailedEvents.last().properties shouldContain ("cio_push_setup_detail" to "missing_instanceid_service").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenReasonChanged_expectSentAgain() {
        setupWithConfig()

        publishTokenUnavailable(reason = "play_services_unavailable", detail = "service_missing")
        publishTokenUnavailable(reason = "service_unavailable", detail = "service_not_available")

        setupFailedEvents shouldHaveSize 2
    }

    @Test
    fun tokenUnavailable_givenNoTokenAndNewProfileAfterLogout_expectSentAgain() {
        setupWithConfig()
        sdkInstance.identify(String.random)
        publishTokenUnavailable(reason = "firebase_not_configured", detail = "firebase_not_initialized")
        val secondUserId = String.random

        sdkInstance.clearIdentify()
        sdkInstance.identify(secondUserId)
        // The report from the next launch's token fetch
        publishTokenUnavailable(reason = "firebase_not_configured", detail = "firebase_not_initialized")

        setupFailedEvents shouldHaveSize 2
        setupFailedEvents.last().userId shouldBeEqualTo secondUserId
    }

    @Test
    fun tokenUnavailable_givenNoTokenAndDirectProfileSwitch_expectSentAgain() {
        setupWithConfig()
        sdkInstance.identify(String.random)
        publishTokenUnavailable(reason = "firebase_not_configured", detail = "firebase_not_initialized")
        val secondUserId = String.random

        sdkInstance.identify(secondUserId)
        // The report from the next launch's token fetch
        publishTokenUnavailable(reason = "firebase_not_configured", detail = "firebase_not_initialized")

        setupFailedEvents shouldHaveSize 2
        setupFailedEvents.last().userId shouldBeEqualTo secondUserId
    }

    @Test
    fun clearIdentify_givenStoredTokenAndFailure_expectStatusKeptForNextProfile() {
        setupWithConfig()
        storedToken = String.random
        sdkInstance.identify(String.random)
        publishTokenUnavailable(reason = "firebase_bad_config", detail = "fis_bad_config")

        sdkInstance.clearIdentify()
        sdkInstance.identify(String.random)

        deviceUpdateEvents.last().properties shouldContain ("cio_push_setup_status" to "no_token").encodeToJsonValue()
    }

    @Test
    fun tokenUnavailable_givenConcurrentReportsOfSameReason_expectOneSetupFailedEvent() {
        setupWithConfig()
        statusReadDelayMillis = 5
        val start = CountDownLatch(1)

        val reporters = List(8) {
            thread {
                start.await()
                publishTokenUnavailable(reason = "service_unavailable", detail = "service_not_available")
            }
        }
        start.countDown()
        reporters.forEach { it.join() }

        setupFailedEvents shouldHaveSize 1
    }

    @Test
    fun pushModuleToken_givenEarlierFailure_expectEmptyValuesToClearStaleOnes() {
        setupWithConfig()
        publishTokenUnavailable(reason = "token_fetch_failed", detail = "fis_auth_error")

        publishPushModuleToken()

        val properties = deviceUpdateEvents.last().properties
        properties shouldContain ("cio_push_setup_status" to "ok").encodeToJsonValue()
        properties shouldContain ("cio_push_setup_reason" to "").encodeToJsonValue()
        properties shouldContain ("cio_push_setup_detail" to "").encodeToJsonValue()
    }

    @Test
    fun pushModuleToken_givenAutoTrackDeviceAttributesDisabled_expectStatusStillSent() {
        setupWithConfig(testConfiguration { sdkConfig { autoTrackDeviceAttributes(false) } })

        publishPushModuleToken()

        deviceUpdateEvents.last().properties shouldContain ("cio_push_setup_status" to "ok").encodeToJsonValue()
    }
}
