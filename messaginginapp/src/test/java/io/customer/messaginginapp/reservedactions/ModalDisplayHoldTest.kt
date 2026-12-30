package io.customer.messaginginapp.reservedactions

import android.app.Activity
import android.app.Application
import io.customer.messaginginapp.gist.presentation.GistModalActivity
import io.customer.sdk.core.util.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

/** Modals are held while a reserved action has the user on the prompt or Settings, until the app resumes. */
class ModalDisplayHoldTest {
    private val application: Application = mockk(relaxed = true)
    private val callbacks = slot<Application.ActivityLifecycleCallbacks>()
    private var releases = 0
    private val hold = ModalDisplayHold(application, mockk<Logger>(relaxed = true)) { releases++ }

    init {
        every { application.registerActivityLifecycleCallbacks(capture(callbacks)) } returns Unit
    }

    @Test
    fun holdUntilHostResumes_givenNoHold_expectHeldUntilHostActivityResumes() {
        hold.isHeld shouldBeEqualTo false

        hold.holdUntilHostResumes()
        hold.isHeld shouldBeEqualTo true

        callbacks.captured.onActivityResumed(mockk<Activity>(relaxed = true))

        hold.isHeld shouldBeEqualTo false
        releases shouldBeEqualTo 1
        verify(exactly = 1) { application.unregisterActivityLifecycleCallbacks(callbacks.captured) }
    }

    @Test
    fun holdUntilHostResumes_givenSdkScreensResume_expectStillHeld() {
        hold.holdUntilHostResumes()

        // The closing message and the prompt's own activity are not the user being back in the app
        callbacks.captured.onActivityResumed(mockk<GistModalActivity>(relaxed = true))
        callbacks.captured.onActivityResumed(mockk<PushPermissionRequestActivity>(relaxed = true))

        hold.isHeld shouldBeEqualTo true
        releases shouldBeEqualTo 0
        verify(exactly = 0) { application.unregisterActivityLifecycleCallbacks(any()) }
    }

    @Test
    fun holdUntilHostResumes_givenAlreadyHeld_expectOneHoldAndOneRelease() {
        hold.holdUntilHostResumes()
        hold.holdUntilHostResumes()

        verify(exactly = 1) { application.registerActivityLifecycleCallbacks(any()) }
        callbacks.captured.onActivityResumed(mockk<Activity>(relaxed = true))
        releases shouldBeEqualTo 1

        // A later screen holds again
        hold.holdUntilHostResumes()
        hold.isHeld shouldBeEqualTo true
    }
}
