package io.customer.messaginginapp.reservedactions

/** Android 13 (TIRAMISU), the first release with the POST_NOTIFICATIONS runtime permission. */
internal const val ANDROID_13 = 33

/** The notification permission as the SDK can tell it apart. Internal: never shown to the host app. */
internal enum class PushPermissionStatus {
    /** Notifications are off and the user has not been asked yet (Android 13+ only). */
    NOT_ASKED,

    /** Notifications are off after the user was asked, or were switched off in Settings. */
    DENIED,

    /** Notifications are on. */
    ALLOWED
}

/** What `customerio://request-push-permission` does for a given [PushPermissionSnapshot]. */
internal enum class PushPermissionRequestOutcome {
    /** Notifications are already on: nothing to ask. */
    NOTHING_TO_DO,

    /** Show the system prompt. */
    SHOW_SYSTEM_PROMPT,

    /** The system will no longer show the prompt (or has none): open the app's notification settings. */
    OPEN_SETTINGS,

    /** The app does not declare POST_NOTIFICATIONS, so the system can't ask and Settings can't turn it on. */
    NOT_DECLARED
}

/**
 * Everything the SDK knows about the notification permission at one moment. Plain Kotlin, so every
 * decision is unit tested on the JVM; [PushPermissionController] reads the values from Android.
 *
 * Android reports only on or off. The SDK tells "never asked" from "denied" by recording that it showed
 * the system prompt ([sdkHasAsked]) and by the system's rationale flag, which is true after one denial.
 *
 * @param sdkInt the Android release (Build.VERSION.SDK_INT)
 * @param notificationsEnabled whether the app can post notifications (NotificationManagerCompat)
 * @param permissionGranted whether POST_NOTIFICATIONS is granted; always true below Android 13
 * @param permissionDeclared whether the app's manifest declares POST_NOTIFICATIONS; only read on Android 13+
 * @param sdkHasAsked whether the SDK has shown the system prompt, or has seen proof that the user was asked
 * @param shouldShowRationale the system's rationale flag; null when no activity was available to read it
 */
internal data class PushPermissionSnapshot(
    val sdkInt: Int,
    val notificationsEnabled: Boolean,
    val permissionGranted: Boolean,
    val permissionDeclared: Boolean,
    val sdkHasAsked: Boolean,
    val shouldShowRationale: Boolean?
) {
    val status: PushPermissionStatus
        get() = when {
            notificationsEnabled -> PushPermissionStatus.ALLOWED
            // Notifications are on by default below Android 13, so off means switched off in Settings
            sdkInt < ANDROID_13 -> PushPermissionStatus.DENIED
            shouldShowRationale == true || sdkHasAsked -> PushPermissionStatus.DENIED
            // Granted, but the app's notifications are switched off in Settings
            permissionGranted -> PushPermissionStatus.DENIED
            else -> PushPermissionStatus.NOT_ASKED
        }

    /** Whether asking now would show the system prompt. */
    val canShowSystemPrompt: Boolean
        get() = when {
            sdkInt < ANDROID_13 -> false
            !permissionDeclared -> false
            permissionGranted -> false
            // Denied once: the system shows the prompt one more time
            shouldShowRationale == true -> true
            !sdkHasAsked -> true
            // Asked before and no rationale: denied twice, the system no longer shows the prompt
            shouldShowRationale == false -> false
            // Asked before, but no activity to read the rationale flag: let the system decide
            else -> true
        }

    val requestOutcome: PushPermissionRequestOutcome
        get() = when {
            notificationsEnabled -> PushPermissionRequestOutcome.NOTHING_TO_DO
            sdkInt >= ANDROID_13 && !permissionDeclared -> PushPermissionRequestOutcome.NOT_DECLARED
            canShowSystemPrompt -> PushPermissionRequestOutcome.SHOW_SYSTEM_PROMPT
            else -> PushPermissionRequestOutcome.OPEN_SETTINGS
        }

    fun describe(): String =
        "status=$status, canShowSystemPrompt=$canShowSystemPrompt (sdkInt=$sdkInt, notificationsEnabled=$notificationsEnabled, " +
            "permissionGranted=$permissionGranted, permissionDeclared=$permissionDeclared, sdkHasAsked=$sdkHasAsked, " +
            "shouldShowRationale=$shouldShowRationale)"
}

/** How the system prompt ended, as read by [PushPermissionRequestActivity]. */
internal enum class PushPromptAnswer {
    /** The user allowed notifications. */
    ALLOWED,

    /** The user denied, once or for good. */
    DENIED,

    /** The system denied without showing a prompt: the user had denied for good before. */
    DENIED_WITHOUT_PROMPT,

    /** The prompt closed without an answer (swiped away, Back, or interrupted); not a denial. */
    NO_ANSWER
}

/**
 * Reads the prompt's outcome. Android reports only granted or denied, so a denial is told apart by the
 * rationale flag (true after one denial, false again after a second) and by whether a prompt showed.
 */
internal fun pushPromptAnswer(
    hasResult: Boolean,
    granted: Boolean,
    promptShown: Boolean,
    rationaleBefore: Boolean,
    rationaleAfter: Boolean
): PushPromptAnswer = when {
    // An interrupted request reports no result at all
    !hasResult -> PushPromptAnswer.NO_ANSWER
    granted -> PushPromptAnswer.ALLOWED
    // The first denial turns the rationale flag on
    rationaleAfter -> PushPromptAnswer.DENIED
    // A second denial turns it off again: denied for good. With the flag on, the system always shows a prompt.
    rationaleBefore -> PushPromptAnswer.DENIED
    // No rationale before or after: either the system answered at once, or a prompt was closed without an answer
    !promptShown -> PushPromptAnswer.DENIED_WITHOUT_PROMPT
    else -> PushPromptAnswer.NO_ANSWER
}
