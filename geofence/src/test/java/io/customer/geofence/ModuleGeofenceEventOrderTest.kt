package io.customer.geofence

import io.customer.commontest.config.ApplicationArgument
import io.customer.commontest.config.TestConfig
import io.customer.commontest.config.testConfigurationDefault
import io.customer.commontest.core.RobolectricTest
import io.customer.commontest.util.ScopeProviderStub
import io.customer.location.ModuleLocation
import io.customer.sdk.communication.Event
import io.customer.sdk.communication.EventBus
import io.customer.sdk.communication.EventBusImpl
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.core.util.ScopeProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Events reach the geofence module through one collector, so a fix, a sign-out and an identify are
 * handled in the order they were published. The event bus scope here runs on real threads, which is
 * what lets separate collectors interleave in production.
 */
@RunWith(RobolectricTestRunner::class)
class ModuleGeofenceEventOrderTest : RobolectricTest() {
    private val services: GeofenceServices = mockk(relaxed = true)
    private val busScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun setup(testConfig: TestConfig) {
        super.setup(testConfigurationDefault { argument(ApplicationArgument(applicationMock)) })
        val threaded = object : ScopeProvider by ScopeProviderStub.Unconfined() {
            override val eventBusScope: CoroutineScope = busScope
        }
        SDKComponent.overrideDependency<ScopeProvider>(threaded)
        SDKComponent.overrideDependency<EventBus>(EventBusImpl())
        SDKComponent.overrideDependency<GeofenceLogger>(mockk(relaxed = true))
        SDKComponent.android().overrideDependency<GeofenceServices>(services)
        SDKComponent.android().overrideDependency<GeofencePermissionReporter>(mockk(relaxed = true))
        ModuleLocation().let { SDKComponent.modules[it.moduleName] = it }
        ModuleGeofence().initialize()
    }

    @After
    fun resetSdkComponent() {
        busScope.cancel()
        SDKComponent.reset()
    }

    @Test
    fun signOut_givenFixHandlerStillRunning_expectSignOutWaitsForTheFix() {
        val fixStarted = CountDownLatch(1)
        val releaseFix = CountDownLatch(1)
        every { services.onLocationAcquired(any(), any(), any()) } answers {
            fixStarted.countDown()
            releaseFix.await(5, TimeUnit.SECONDS)
        }

        SDKComponent.eventBus.publish(Event.LocationFixAcquired(latitude = 1.5, longitude = 2.5, fixElapsedRealtimeMillis = 1_000L))
        assertTrue("fix handler never started", fixStarted.await(5, TimeUnit.SECONDS))
        SDKComponent.eventBus.publish(Event.ResetEvent)

        // The sign-out is queued behind the running fix handler, so it cannot run yet.
        Thread.sleep(300)
        verify(exactly = 0) { services.onUserSignedOut() }

        releaseFix.countDown()
        verify(timeout = 5_000, exactly = 1) { services.onUserSignedOut() }
        verifyOrder {
            services.onLocationAcquired(1.5, 2.5, any())
            services.onUserSignedOut()
        }
    }

    @Test
    fun fixHandler_givenItThrows_expectLaterEventsStillHandled() {
        every { services.onLocationAcquired(any(), any(), any()) } throws IllegalStateException("boom")

        SDKComponent.eventBus.publish(Event.LocationFixAcquired(latitude = 1.5, longitude = 2.5, fixElapsedRealtimeMillis = 1_000L))
        SDKComponent.eventBus.publish(Event.ResetEvent)

        verify(timeout = 5_000, exactly = 1) { services.onUserSignedOut() }
    }
}
