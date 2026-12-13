package io.customer.messaginginapp.reservedactions

import android.app.Activity
import io.customer.messaginginapp.testutils.core.JUnitTest
import io.mockk.every
import io.mockk.mockk
import org.amshove.kluent.shouldBe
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
    fun resumedActivity_givenFinishingActivity_expectNull() {
        val finishing = activity()
        every { finishing.isFinishing } returns true

        tracker.onActivityResumed(finishing)

        tracker.resumedActivity.shouldBeNull()
    }
}
