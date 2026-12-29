package io.customer.datapipelines.storage

import android.content.Context
import io.customer.commontest.config.TestConfig
import io.customer.commontest.core.RobolectricTest
import io.customer.datapipelines.di.registerSegmentCoroutineConfiguration
import io.customer.datapipelines.testutils.stubs.NewestFirstDispatcher
import io.customer.datapipelines.testutils.stubs.TestCoroutineConfiguration
import io.customer.datapipelines.testutils.utils.mockHTTPClient
import io.customer.sdk.CustomerIO
import io.customer.sdk.CustomerIOConfigBuilder
import io.customer.sdk.core.di.SDKComponent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The next launch starts with the user of the last identify or clearIdentify, even when Segment gets to calls made
 * close together in another order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CustomerIOStorageTest : RobolectricTest() {

    private lateinit var segment: TestCoroutineConfiguration

    private val sdk get() = CustomerIO.instance()

    @Suppress("DEPRECATION")
    private val attributes get() = sdk.profileAttributes.mapValues { it.value.toString() }

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfig)
        mockHTTPClient()
        launchApp()
    }

    override fun teardown() {
        CustomerIO.clearInstance()
        applicationMock.getSharedPreferences("analytics-android-$KEY", Context.MODE_PRIVATE).edit().clear().commit()

        super.teardown()
    }

    private fun launchApp(runStartup: Boolean = true) {
        segment = TestCoroutineConfiguration(StandardTestDispatcher())
        SDKComponent.registerSegmentCoroutineConfiguration { segment }
        CustomerIO.initialize(
            CustomerIOConfigBuilder(applicationMock, KEY)
                .autoAddCustomerIODestination(false)
                .trackApplicationLifecycleEvents(false)
                .build()
        )
        if (runStartup) runSegment()
    }

    private fun runSegment() = segment.testScope.runCurrent()

    private fun relaunchApp(runStartup: Boolean = true) {
        CustomerIO.clearInstance()
        launchApp(runStartup)
    }

    private fun givenIdentified(userId: String) {
        sdk.identify(userId, mapOf("plan" to "old"))
        runSegment()
    }

    private fun applyNewestFirst(calls: () -> Unit) {
        val newestFirst = NewestFirstDispatcher(segment.testScope)
        segment.analyticsDispatcher = newestFirst
        calls()
        newestFirst.runAll()
    }

    @Test
    fun relaunch_givenLogoutThenLogin_expectNewUser() {
        givenIdentified("a")

        applyNewestFirst {
            sdk.clearIdentify()
            sdk.identify("b", mapOf("plan" to "new"))
        }
        val anonymousId = sdk.anonymousId
        relaunchApp()

        sdk.userId shouldBeEqualTo "b"
        sdk.anonymousId shouldBeEqualTo anonymousId
        attributes shouldBeEqualTo mapOf("plan" to "\"new\"")
    }

    @Test
    fun relaunch_givenLogoutThenLoginRightAfterInitialize_expectNewUser() {
        givenIdentified("a")
        relaunchApp(runStartup = false)
        sdk.userId shouldBeEqualTo "a"

        applyNewestFirst {
            sdk.clearIdentify()
            sdk.identify("b", mapOf("plan" to "new"))
            // Segment starts up in the background, so the calls can be made before it runs
            runSegment()
        }
        relaunchApp()

        sdk.userId shouldBeEqualTo "b"
        attributes shouldBeEqualTo mapOf("plan" to "\"new\"")
    }

    @Test
    fun relaunch_givenSwitch_expectNewUser() {
        applyNewestFirst {
            sdk.identify("a", mapOf("plan" to "old"))
            sdk.identify("b", mapOf("plan" to "new"))
        }
        relaunchApp()

        sdk.userId shouldBeEqualTo "b"
        attributes shouldBeEqualTo mapOf("plan" to "\"new\"")
    }

    @Test
    fun relaunch_givenLoginThenLogout_expectNoUser() {
        applyNewestFirst {
            sdk.identify("a", mapOf("plan" to "old"))
            sdk.clearIdentify()
        }
        relaunchApp()

        sdk.userId shouldBeEqualTo null
        attributes shouldBeEqualTo emptyMap()
    }

    @Test
    fun relaunch_givenLogoutThenAttributes_expectAttributesButNoUser() {
        givenIdentified("a")

        // Segment works on both at once, so the attributes find the user the logout is about to clear
        sdk.clearIdentify()
        sdk.setProfileAttributes(mapOf("plan" to "new"))
        runSegment()
        relaunchApp()

        sdk.userId shouldBeEqualTo null
        attributes shouldBeEqualTo mapOf("plan" to "\"new\"")
    }

    @Test
    fun relaunch_givenNobodyIdentified_expectSameAnonymousId() {
        val anonymousId = sdk.anonymousId
        relaunchApp()

        sdk.anonymousId shouldBeEqualTo anonymousId
    }

    @Test
    fun clearIdentify_givenSdkShutDown_expectNoCrash() {
        // On Segment's own threads, which the shutdown closes
        CustomerIO.clearInstance()
        CustomerIO.initialize(CustomerIOConfigBuilder(applicationMock, KEY).autoAddCustomerIODestination(false).build())
        val shutDownSdk = sdk
        CustomerIO.clearInstance()

        shutDownSdk.clearIdentify()
    }

    private companion object {
        const val KEY = "saved-user-test"
    }
}
