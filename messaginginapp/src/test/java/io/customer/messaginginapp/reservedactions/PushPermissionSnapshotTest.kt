package io.customer.messaginginapp.reservedactions

import org.amshove.kluent.shouldBe
import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

/** Status, prompt availability and what the request-permission action does, per permission state. */
class PushPermissionSnapshotTest {

    private fun snapshot(
        sdkInt: Int = 34,
        notificationsEnabled: Boolean = false,
        permissionGranted: Boolean = false,
        permissionDeclared: Boolean = true,
        sdkHasAsked: Boolean = false,
        shouldShowRationale: Boolean? = false
    ) = PushPermissionSnapshot(sdkInt, notificationsEnabled, permissionGranted, permissionDeclared, sdkHasAsked, shouldShowRationale)

    @Test
    fun givenAndroid13NeverAsked_expectNotAskedAndPromptShown() {
        val snapshot = snapshot()

        snapshot.status shouldBeEqualTo PushPermissionStatus.NOT_ASKED
        snapshot.canShowSystemPrompt shouldBe true
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.SHOW_SYSTEM_PROMPT
    }

    @Test
    fun givenAndroid13DeniedOnce_expectDeniedAndPromptShownAgain() {
        val snapshot = snapshot(sdkHasAsked = true, shouldShowRationale = true)

        snapshot.status shouldBeEqualTo PushPermissionStatus.DENIED
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.SHOW_SYSTEM_PROMPT
    }

    @Test
    fun givenAndroid13DeniedOnceByHostApp_expectDeniedFromRationaleAlone() {
        val snapshot = snapshot(sdkHasAsked = false, shouldShowRationale = true)

        snapshot.status shouldBeEqualTo PushPermissionStatus.DENIED
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.SHOW_SYSTEM_PROMPT
    }

    @Test
    fun givenAndroid13DeniedTwice_expectSettingsOpenedInsteadOfPrompt() {
        val snapshot = snapshot(sdkHasAsked = true, shouldShowRationale = false)

        snapshot.status shouldBeEqualTo PushPermissionStatus.DENIED
        snapshot.canShowSystemPrompt shouldBe false
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.OPEN_SETTINGS
    }

    @Test
    fun givenAskedButRationaleUnknown_expectSystemLeftToDecide() {
        val snapshot = snapshot(sdkHasAsked = true, shouldShowRationale = null)

        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.SHOW_SYSTEM_PROMPT
    }

    @Test
    fun givenAndroid13Allowed_expectNothingToDo() {
        val snapshot = snapshot(notificationsEnabled = true, permissionGranted = true, sdkHasAsked = true)

        snapshot.status shouldBeEqualTo PushPermissionStatus.ALLOWED
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.NOTHING_TO_DO
    }

    @Test
    fun givenAndroid13GrantedButSwitchedOffInSettings_expectSettingsOpened() {
        val snapshot = snapshot(notificationsEnabled = false, permissionGranted = true)

        snapshot.status shouldBeEqualTo PushPermissionStatus.DENIED
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.OPEN_SETTINGS
    }

    @Test
    fun givenAndroid13PermissionNotDeclared_expectNotDeclared() {
        val snapshot = snapshot(permissionDeclared = false)

        snapshot.canShowSystemPrompt shouldBe false
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.NOT_DECLARED
    }

    @Test
    fun givenAndroid12Enabled_expectAllowedAndNothingToDo() {
        val snapshot = snapshot(sdkInt = 31, notificationsEnabled = true, permissionGranted = true, shouldShowRationale = null)

        snapshot.status shouldBeEqualTo PushPermissionStatus.ALLOWED
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.NOTHING_TO_DO
    }

    @Test
    fun givenAndroid12SwitchedOff_expectSettingsOpenedBecauseThereIsNoPrompt() {
        val snapshot = snapshot(sdkInt = 31, notificationsEnabled = false, permissionGranted = true, permissionDeclared = false, shouldShowRationale = null)

        snapshot.status shouldBeEqualTo PushPermissionStatus.DENIED
        snapshot.requestOutcome shouldBeEqualTo PushPermissionRequestOutcome.OPEN_SETTINGS
    }
}
