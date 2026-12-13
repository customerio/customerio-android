package io.customer.messaginginapp.reservedactions

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.customer.sdk.core.util.Logger
import io.mockk.mockk
import org.amshove.kluent.shouldBeEqualTo
import org.amshove.kluent.shouldBeNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The Android side of the push permission actions, on Android 15 and Android 9. Both SDK levels are ones the
 * module's other Robolectric tests already load, so the test JVM does not load extra android-all jars.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PushPermissionControllerTest {
    private val application: Application = ApplicationProvider.getApplicationContext()
    private lateinit var activity: Activity
    private lateinit var controller: PushPermissionController

    @Before
    fun setup() {
        application.getSharedPreferences("io.customer.sdk.inapp.pushPermission.${application.packageName}", Context.MODE_PRIVATE)
            .edit().clear().commit()
        declarePostNotifications(true)
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        controller = PushPermissionController(application, mockk<Logger>(relaxed = true))
    }

    private fun declarePostNotifications(declared: Boolean) {
        shadowOf(application.packageManager).getInternalMutablePackageInfo(application.packageName).requestedPermissions =
            if (declared) arrayOf("android.permission.POST_NOTIFICATIONS") else emptyArray()
    }

    private fun setNotificationsEnabled(enabled: Boolean) {
        shadowOf(application.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(enabled)
    }

    private fun lastRequestedPermissions(): List<String>? =
        shadowOf(activity).lastRequestedPermission?.requestedPermissions?.toList()

    @Test
    fun requestPermission_givenNeverAsked_expectSystemPromptAndNoSettings() {
        setNotificationsEnabled(false)

        controller.requestPermission(activity)

        lastRequestedPermissions() shouldBeEqualTo listOf("android.permission.POST_NOTIFICATIONS")
        // Robolectric records the prompt itself as a started activity; no settings screen follows it.
        shadowOf(activity).nextStartedActivity.action shouldBeEqualTo "android.content.pm.action.REQUEST_PERMISSIONS"
        shadowOf(activity).nextStartedActivity.shouldBeNull()
    }

    @Test
    fun requestPermission_givenAskedBeforeAndNoRationale_expectNotificationSettingsOpened() {
        setNotificationsEnabled(false)
        controller.requestPermission(activity)
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()

        // The system answered without a rationale, so the user denied twice and it will not ask again.
        controller.requestPermission(activity)

        lastRequestedPermissions().shouldBeNull()
        val intent = shadowOf(activity).nextStartedActivity
        intent.action shouldBeEqualTo Settings.ACTION_APP_NOTIFICATION_SETTINGS
        intent.getStringExtra(Settings.EXTRA_APP_PACKAGE) shouldBeEqualTo application.packageName
    }

    @Test
    fun requestPermission_givenNotificationsOn_expectNothing() {
        shadowOf(application).grantPermissions("android.permission.POST_NOTIFICATIONS")
        setNotificationsEnabled(true)

        controller.requestPermission(activity)

        lastRequestedPermissions().shouldBeNull()
        shadowOf(activity).nextStartedActivity.shouldBeNull()
    }

    @Test
    fun requestPermission_givenPermissionNotDeclared_expectNothing() {
        declarePostNotifications(false)
        controller = PushPermissionController(application, mockk<Logger>(relaxed = true))
        setNotificationsEnabled(false)

        controller.requestPermission(activity)

        lastRequestedPermissions().shouldBeNull()
        shadowOf(activity).nextStartedActivity.shouldBeNull()
    }

    @Test
    @Config(sdk = [28])
    fun requestPermission_givenBeforeAndroid13NotificationsOff_expectSettingsOpened() {
        setNotificationsEnabled(false)

        controller.requestPermission(activity)

        lastRequestedPermissions().shouldBeNull()
        shadowOf(activity).nextStartedActivity.action shouldBeEqualTo Settings.ACTION_APP_NOTIFICATION_SETTINGS
    }

    @Test
    fun openNotificationSettings_givenActivity_expectAppNotificationSettings() {
        controller.openNotificationSettings(activity)

        val intent = shadowOf(activity).nextStartedActivity
        intent.action shouldBeEqualTo Settings.ACTION_APP_NOTIFICATION_SETTINGS
        intent.getStringExtra(Settings.EXTRA_APP_PACKAGE) shouldBeEqualTo application.packageName
    }

    @Test
    fun openNotificationSettings_givenNoActivity_expectStartedFromApplicationAsNewTask() {
        controller.openNotificationSettings(null)

        val intent = shadowOf(application).nextStartedActivity
        intent.action shouldBeEqualTo Settings.ACTION_APP_NOTIFICATION_SETTINGS
        (intent.flags and android.content.Intent.FLAG_ACTIVITY_NEW_TASK) shouldBeEqualTo android.content.Intent.FLAG_ACTIVITY_NEW_TASK
    }
}
