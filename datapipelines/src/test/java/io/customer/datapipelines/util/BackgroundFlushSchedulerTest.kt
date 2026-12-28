package io.customer.datapipelines.util

import androidx.work.BackoffPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkManager
import io.customer.commontest.core.RobolectricTest
import io.customer.sdk.core.util.CustomerIOWorkManagerProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.util.concurrent.TimeUnit
import org.amshove.kluent.shouldBeEqualTo
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BackgroundFlushSchedulerTest : RobolectricTest() {

    private val workManager: WorkManager = mockk(relaxed = true)
    private val workManagerProvider: CustomerIOWorkManagerProvider = mockk { every { getWorkManagerIfInitialized() } returns workManager }
    private val scheduler = BackgroundFlushScheduler(workManagerProvider)

    private fun verifyOneJob(policy: ExistingWorkPolicy): OneTimeWorkRequest {
        val request = slot<OneTimeWorkRequest>()
        verify(exactly = 1) { workManager.enqueueUniqueWork(BackgroundFlushScheduler.WORK_NAME, policy, capture(request)) }
        return request.captured
    }

    @Test
    fun scheduleOnAppLeft_expectJobThatStartsAsSoonAsThereIsAConnection() {
        scheduler.scheduleOnAppLeft()

        val request = verifyOneJob(ExistingWorkPolicy.REPLACE)
        request.workSpec.initialDelay shouldBeEqualTo 0
        request.workSpec.constraints.requiredNetworkType shouldBeEqualTo NetworkType.CONNECTED
        request.workSpec.backoffPolicy shouldBeEqualTo BackoffPolicy.EXPONENTIAL
        request.workSpec.backoffDelayDuration shouldBeEqualTo TimeUnit.SECONDS.toMillis(BackgroundFlushScheduler.RETRY_DELAY_SECONDS)
        request.tags.contains("cio-requests") shouldBeEqualTo true
    }

    @Test
    fun scheduleForEventWithNoScreen_givenTenEvents_expectOneDelayedJobThatJoinsAWaitingOne() {
        repeat(10) { scheduler.scheduleForEventWithNoScreen() }

        val request = verifyOneJob(ExistingWorkPolicy.KEEP)
        request.workSpec.initialDelay shouldBeEqualTo TimeUnit.SECONDS.toMillis(30)
        request.workSpec.constraints.requiredNetworkType shouldBeEqualTo NetworkType.CONNECTED
    }

    @Test
    fun scheduleForEventWithNoScreen_givenJobStarted_expectOneMoreJobAfterIt() {
        scheduler.scheduleForEventWithNoScreen()

        scheduler.onJobStarted()
        repeat(2) { scheduler.scheduleForEventWithNoScreen() }

        verifyOneJob(ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    @Test
    fun scheduleForEventWithNoScreen_givenAppJustLeft_expectOneMoreJobOnlyOnceThatJobStarted() {
        scheduler.scheduleForEventWithNoScreen()
        scheduler.scheduleOnAppLeft()
        verifyOneJob(ExistingWorkPolicy.REPLACE)

        // The waiting job sends this one too
        scheduler.scheduleForEventWithNoScreen()
        verify(exactly = 2) { workManager.enqueueUniqueWork(any<String>(), any<ExistingWorkPolicy>(), any<OneTimeWorkRequest>()) }

        scheduler.onJobStarted()
        scheduler.scheduleForEventWithNoScreen()
        verifyOneJob(ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    @Test
    fun schedule_givenAppHasNotSetUpWorkManagerYet_expectJobForTheNextEvent() {
        every { workManagerProvider.getWorkManagerIfInitialized() } returns null
        scheduler.scheduleOnAppLeft()
        scheduler.scheduleForEventWithNoScreen()

        every { workManagerProvider.getWorkManagerIfInitialized() } returns workManager
        scheduler.scheduleForEventWithNoScreen()

        verifyOneJob(ExistingWorkPolicy.KEEP)
        verify(exactly = 0) { workManagerProvider.getWorkManager() }
    }
}
