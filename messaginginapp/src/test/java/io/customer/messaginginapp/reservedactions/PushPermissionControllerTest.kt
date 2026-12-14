package io.customer.messaginginapp.reservedactions

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.sdk.core.util.Logger
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.util.zip.DeflaterOutputStream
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
    private var screensOpened = 0

    @Before
    fun setup() {
        application.getSharedPreferences("io.customer.sdk.inapp.pushPermission.${application.packageName}", Context.MODE_PRIVATE)
            .edit().clear().commit()
        declarePostNotifications(true)
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        screensOpened = 0
        controller = PushPermissionController(application, mockk<Logger>(relaxed = true)) { screensOpened++ }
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

    private fun prefs() = application.getSharedPreferences("io.customer.sdk.inapp.pushPermission.${application.packageName}", Context.MODE_PRIVATE)
    private fun sdkHasAsked() = prefs().getBoolean("has_asked_push_permission", false)

    private fun primerMessage(): Message {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write("""<a href="customerio://request-push-permission">Allow</a>""".toByteArray()) }
        return Message(
            queueId = "primer",
            properties = mapOf("gist" to mapOf("position" to "center", "encodedMessageHtml" to java.util.Base64.getEncoder().encodeToString(out.toByteArray())))
        )
    }

    @Test
    fun shouldSkip_givenUnknownState_expectPrimerHeldAndDecidedAgainLater() {
        var undecided = 0
        val controller = PushPermissionController(
            context = application,
            logger = mockk(relaxed = true),
            foregroundActivity = { null },
            onUndecided = { undecided++ }
        )
        setNotificationsEnabled(false)
        // Asked before, on Android 13+, and no activity to read the rationale flag from
        prefs().edit().putBoolean("has_asked_push_permission", true).commit()

        controller.shouldSkip(primerMessage()) shouldBeEqualTo true
        undecided shouldBeEqualTo 1
    }

    @Test
    fun shouldSkip_givenPermissionGrantedAfterFirstDecision_expectSameQueuedPrimerSkipped() {
        val primer = primerMessage()
        setNotificationsEnabled(false)
        controller.shouldSkip(primer) shouldBeEqualTo false

        // The user allows notifications from the prompt an earlier primer opened
        shadowOf(application).grantPermissions("android.permission.POST_NOTIFICATIONS")
        setNotificationsEnabled(true)

        // The message kind is remembered per queue id, the permission is read again
        controller.shouldSkip(primer) shouldBeEqualTo true
    }

    @Test
    fun requestPermission_givenNeverAsked_expectPromptActivityAndNotYetRecordedAsAsked() {
        setNotificationsEnabled(false)

        controller.requestPermission(activity)

        shadowOf(activity).nextStartedActivity.component?.className shouldBeEqualTo PushPermissionRequestActivity::class.java.name
        shadowOf(activity).nextStartedActivity.shouldBeNull()
        // Only a real answer records it
        sdkHasAsked() shouldBeEqualTo false
    }

    @Test
    fun requestPermission_givenAskedBeforeAndNoRationale_expectNotificationSettingsOpened() {
        setNotificationsEnabled(false)
        prefs().edit().putBoolean("has_asked_push_permission", true).commit()

        // The system answered without a rationale, so the user denied twice and it will not ask again.
        controller.requestPermission(activity)

        lastRequestedPermissions().shouldBeNull()
        val intent = shadowOf(activity).nextStartedActivity
        intent.action shouldBeEqualTo Settings.ACTION_APP_NOTIFICATION_SETTINGS
        intent.getStringExtra(Settings.EXTRA_APP_PACKAGE) shouldBeEqualTo application.packageName
    }

    @Test
    fun onPromptAnswered_givenRealAnswer_expectRecordedAsAskedAndNothingOpened() {
        controller.onPromptAnswered(activity, PushPromptAnswer.DENIED)

        sdkHasAsked() shouldBeEqualTo true
        shadowOf(activity).nextStartedActivity.shouldBeNull()
    }

    @Test
    fun onPromptAnswered_givenDeniedWithoutPrompt_expectSettingsOpenedAndRecordedAsAsked() {
        controller.onPromptAnswered(activity, PushPromptAnswer.DENIED_WITHOUT_PROMPT)

        shadowOf(activity).nextStartedActivity.action shouldBeEqualTo Settings.ACTION_APP_NOTIFICATION_SETTINGS
        sdkHasAsked() shouldBeEqualTo true
    }

    @Test
    fun onPromptAnswered_givenNoAnswer_expectNotRecordedAsAsked() {
        controller.onPromptAnswered(activity, PushPromptAnswer.NO_ANSWER)

        sdkHasAsked() shouldBeEqualTo false
        shadowOf(activity).nextStartedActivity.shouldBeNull()
    }

    @Test
    fun onScreenOpened_givenPromptOrSettingsOpened_expectCalledEachTime() {
        setNotificationsEnabled(false)

        controller.requestPermission(activity)
        screensOpened shouldBeEqualTo 1

        controller.openNotificationSettings(activity)
        screensOpened shouldBeEqualTo 2
    }

    @Test
    fun onScreenOpened_givenNothingToAsk_expectNotCalled() {
        setNotificationsEnabled(true)
        shadowOf(application).grantPermissions("android.permission.POST_NOTIFICATIONS")

        controller.requestPermission(activity)

        screensOpened shouldBeEqualTo 0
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
    fun requestPermission_givenPermissionNotDeclared_expectSettingsOpenedInstead() {
        declarePostNotifications(false)
        controller = PushPermissionController(application, mockk<Logger>(relaxed = true))
        setNotificationsEnabled(false)

        controller.requestPermission(activity)

        lastRequestedPermissions().shouldBeNull()
        shadowOf(activity).nextStartedActivity.action shouldBeEqualTo Settings.ACTION_APP_NOTIFICATION_SETTINGS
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
