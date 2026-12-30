package io.customer.messaginginapp.reservedactions

import android.app.Activity
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import io.customer.messaginginapp.di.reprocessQueueOnNextResume
import io.customer.messaginginapp.state.InAppMessagingAction
import io.customer.messaginginapp.state.InAppMessagingManager
import io.customer.messaginginapp.testutils.core.JUnitTest
import io.customer.sdk.core.di.SDKComponent
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.jupiter.api.Test

/** The resumed activity the skip rule reads the rationale flag from. */
class ResumedActivityTrackerTest : JUnitTest() {
    private val tracker = ResumedActivityTracker()

    private fun activity(): Activity = mockk(relaxed = true) {
        every { isFinishing } returns false
        every { isDestroyed } returns false
    }

    @Test
    fun resumedActivity_givenModalOpenedOverHostThenClosed_expectWhicheverIsResumed() {
        val host = activity()
        val modal = activity()

        tracker.onActivityResumed(host)
        tracker.resumedActivity shouldBe host

        // The SDK's modal activity counts too: the rationale flag can be read from any activity
        tracker.onActivityPaused(host)
        tracker.onActivityResumed(modal)
        tracker.resumedActivity shouldBe modal

        tracker.onActivityPaused(modal)
        tracker.resumedActivity.shouldBeNull()
        tracker.onActivityResumed(host)
        tracker.resumedActivity shouldBe host
    }

    @Test
    fun resumedActivity_givenOtherActivityPausedLate_expectResumedOneKept() {
        val first = activity()
        val second = activity()

        tracker.onActivityResumed(first)
        tracker.onActivityResumed(second)
        tracker.onActivityPaused(first)

        tracker.resumedActivity shouldBe second
    }

    @Test
    fun seed_givenResumedActivityAndNoneKnown_expectRecorded() {
        val late = activity()

        tracker.seed(late)

        tracker.resumedActivity shouldBe late
    }

    @Test
    fun seed_givenActivityNotResumedOrOneAlreadyKnown_expectIgnored() {
        val notResumed = mockk<ComponentActivity>(relaxed = true) {
            every { isFinishing } returns false
            every { isDestroyed } returns false
            every { lifecycle.currentState } returns Lifecycle.State.STARTED
        }
        tracker.seed(notResumed)
        tracker.resumedActivity.shouldBeNull()

        val known = activity()
        tracker.onActivityResumed(known)
        tracker.seed(activity())
        tracker.resumedActivity shouldBe known
    }

    @Test
    fun resumedActivity_givenFinishingActivity_expectNull() {
        val finishing = activity()
        every { finishing.isFinishing } returns true

        tracker.onActivityResumed(finishing)

        tracker.resumedActivity.shouldBeNull()
    }

    @Test
    fun runOnNextResume_givenActivityAlreadyResumed_expectRunOnceOnTheNextResumeOnly() {
        val host = activity()
        tracker.onActivityResumed(host)
        var runs = 0

        tracker.runOnNextResume { runs++ }
        runs shouldBeEqualTo 0

        tracker.onActivityPaused(host)
        tracker.onActivityResumed(host)
        tracker.onActivityPaused(host)
        tracker.onActivityResumed(host)

        runs shouldBeEqualTo 1
    }

    @Test
    fun reprocessQueueOnNextResume_givenNextResume_expectQueuePassedAgainOnce() {
        val manager: InAppMessagingManager = mockk(relaxed = true)
        SDKComponent.overrideDependency(tracker)
        SDKComponent.overrideDependency(manager)

        SDKComponent.reprocessQueueOnNextResume()
        verify(exactly = 0) { manager.dispatch(any()) }

        tracker.onActivityResumed(activity())

        verify(exactly = 1) { manager.dispatch(InAppMessagingAction.ReprocessMessageQueue) }
    }
}
