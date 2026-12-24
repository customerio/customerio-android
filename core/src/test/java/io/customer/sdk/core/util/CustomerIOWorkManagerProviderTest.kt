package io.customer.sdk.core.util

import androidx.work.Configuration
import androidx.work.WorkManager
import io.customer.commontest.core.RobolectricTest
import io.mockk.mockk
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CustomerIOWorkManagerProviderTest : RobolectricTest() {

    @Test
    fun getWorkManagerIfInitialized_givenAppInitializesItLater_expectNullUntilThenAndNoCrash() {
        val provider = CustomerIOWorkManagerProvider(applicationMock, mockk(relaxed = true))

        provider.getWorkManagerIfInitialized() shouldBeEqualTo null

        // Throws if the call above had initialized it
        WorkManager.initialize(applicationMock, Configuration.Builder().build())
        provider.getWorkManagerIfInitialized() shouldBeEqualTo WorkManager.getInstance(applicationMock)
    }
}
