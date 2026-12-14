package io.customer.messaginginapp.reservedactions

import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.tracking.TrackableScreen
import io.mockk.mockk
import io.mockk.verify
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The activity that asks for the notification permission and reads the answer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushPermissionRequestActivityTest {
    private val controller: PushPermissionController = mockk(relaxed = true)
    private val permission = arrayOf(PushPermissionController.POST_NOTIFICATIONS)

    @Before
    fun setup() {
        SDKComponent.overrideDependency(controller)
    }

    @After
    fun teardown() {
        SDKComponent.reset()
    }

    private fun launch() = Robolectric.buildActivity(PushPermissionRequestActivity::class.java).setup().get()

    @Test
    fun onWindowFocusChanged_givenFirstFocus_expectPermissionRequestedOnce() {
        val activity = launch()
        shadowOf(activity).lastRequestedPermission.shouldBeNull()

        activity.onWindowFocusChanged(true)
        activity.onWindowFocusChanged(false)
        activity.onWindowFocusChanged(true)

        shadowOf(activity).lastRequestedPermission?.requestedPermissions?.toList() shouldBeEqualTo permission.toList()
    }

    @Test
    fun onRequestPermissionsResult_givenFocusLostBrieflyThenDenied_expectDeniedWithoutPrompt() {
        val activity = launch()
        activity.onWindowFocusChanged(true)
        // The system's permission activity takes the focus even when it refuses to show a prompt
        activity.onWindowFocusChanged(false)
        SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + 250)

        activity.onRequestPermissionsResult(7101, permission, intArrayOf(PackageManager.PERMISSION_DENIED))

        verify { controller.onPromptAnswered(activity, PushPromptAnswer.DENIED_WITHOUT_PROMPT) }
    }

    @Test
    fun onRequestPermissionsResult_givenDenialWithoutFocusLoss_expectDeniedWithoutPrompt() {
        val activity = launch()
        activity.onWindowFocusChanged(true)

        activity.onRequestPermissionsResult(7101, permission, intArrayOf(PackageManager.PERMISSION_DENIED))

        verify { controller.onPromptAnswered(activity, PushPromptAnswer.DENIED_WITHOUT_PROMPT) }
        activity.isFinishing shouldBeEqualTo true
    }

    @Test
    fun onRequestPermissionsResult_givenPromptShownAndClosedWithoutAnswer_expectNoAnswer() {
        val activity = launch()
        activity.onWindowFocusChanged(true)
        // The system prompt takes the focus, and the person closes it a while later
        activity.onWindowFocusChanged(false)
        SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + 2_000)

        activity.onRequestPermissionsResult(7101, permission, intArrayOf(PackageManager.PERMISSION_DENIED))

        verify { controller.onPromptAnswered(activity, PushPromptAnswer.NO_ANSWER) }
    }

    @Test
    fun getScreenName_expectExcludedFromAutomaticScreenTracking() {
        val activity: Any = launch()

        (activity is TrackableScreen) shouldBeEqualTo true
        (activity as TrackableScreen).getScreenName().shouldBeNull()
    }

    @Test
    fun onRequestPermissionsResult_givenSdkNotInitialized_expectFinishedWithoutCrash() {
        val activity = launch()
        activity.onWindowFocusChanged(true)
        // Restored after process death, before a late-initializing host set the SDK up
        SDKComponent.reset()

        activity.onRequestPermissionsResult(7101, permission, intArrayOf(PackageManager.PERMISSION_DENIED))

        activity.isFinishing shouldBeEqualTo true
    }

    @Test
    fun onRequestPermissionsResult_givenAllowed_expectAllowed() {
        val activity = launch()
        activity.onWindowFocusChanged(true)
        activity.onWindowFocusChanged(false)
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>()).grantPermissions(PushPermissionController.POST_NOTIFICATIONS)

        activity.onRequestPermissionsResult(7101, permission, intArrayOf(PackageManager.PERMISSION_GRANTED))

        verify { controller.onPromptAnswered(activity, PushPromptAnswer.ALLOWED) }
    }
}
