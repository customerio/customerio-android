package io.customer.messaginginapp.reservedactions

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Base64
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.customer.messaginginapp.gist.data.model.Message
import io.customer.sdk.core.util.Logger
import java.util.concurrent.ConcurrentHashMap

/**
 * The Android side of the push permission actions: reads the notification permission, records that the
 * user was asked, shows the system prompt and opens the notification settings.
 */
internal class PushPermissionController(
    private val context: Context,
    private val logger: Logger,
    /** The resumed activity, the SDK's modal included, used to read the rationale flag when no message view is at hand. */
    private val foregroundActivity: () -> Activity? = { null },
    /** Called when a message is held because the state can't be read without an activity, to decide it again later. */
    private val onUndecided: () -> Unit = {},
    /** Called after the prompt or the settings screen is opened, which takes the user out of the app's own screens. */
    private val onScreenOpened: () -> Unit = {}
) {
    /**
     * The one fact Android does not keep: whether the user has been asked. Kept apart from the in-app
     * preference store, which is cleared on reset, because the permission belongs to the device, not to
     * the profile.
     */
    private val prefs by lazy {
        context.getSharedPreferences("io.customer.sdk.inapp.pushPermission.${context.packageName}", Context.MODE_PRIVATE)
    }

    private val sdkHasAsked: Boolean
        get() = prefs.getBoolean(KEY_HAS_ASKED, false)

    private fun markAsked(reason: String) {
        if (sdkHasAsked) return
        prefs.edit().putBoolean(KEY_HAS_ASKED, true).apply()
        logger.debug("Recorded that the user has been asked for notifications: $reason", RESERVED_ACTION_LOG_TAG)
    }

    private val permissionDeclared: Boolean by lazy {
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.contains(POST_NOTIFICATIONS) == true
        }.getOrDefault(true)
    }

    /** Reads the permission now. [activity] is needed for the rationale flag; without one it is unknown. */
    fun snapshot(activity: Activity?): PushPermissionSnapshot {
        val sdkInt = Build.VERSION.SDK_INT
        val liveActivity = activity?.takeUnless { it.isFinishing || it.isDestroyed }
        val permissionGranted = sdkInt < ANDROID_13 ||
            ContextCompat.checkSelfPermission(context, POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val shouldShowRationale = if (sdkInt >= ANDROID_13 && liveActivity != null) {
            ActivityCompat.shouldShowRequestPermissionRationale(liveActivity, POST_NOTIFICATIONS)
        } else {
            null
        }
        // A rationale proves the user denied once, even when the host app asked rather than the SDK.
        if (shouldShowRationale == true) markAsked("the system reports a previous denial")
        return PushPermissionSnapshot(
            sdkInt = sdkInt,
            notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
            permissionGranted = permissionGranted,
            permissionDeclared = sdkInt < ANDROID_13 || permissionDeclared,
            sdkHasAsked = sdkHasAsked,
            shouldShowRationale = shouldShowRationale
        )
    }

    /** Primer classification and the last skip decision per queue id, so each is computed and logged once. */
    private val primerKindByQueueId = ConcurrentHashMap<String, PushPrimerKindResult>()
    private val lastSkipDecisionByQueueId = ConcurrentHashMap<String, Boolean>()

    /** Wraps a nullable kind so a "not a primer" answer is cached too. */
    private data class PushPrimerKindResult(val kind: PushPrimerKind?)

    /**
     * The skip rule for a queued message ([shouldSkipPushPrimer]). Messages that are not push permission
     * messages return false without reading the permission.
     */
    fun shouldSkip(message: Message): Boolean = runCatching { decideSkip(message) }.getOrElse {
        // Never let the rule break the queue: a message that can't be decided is shown.
        logger.error("Could not apply the push primer skip rule to ${message.queueId}: ${it.message}", RESERVED_ACTION_LOG_TAG)
        false
    }

    private fun decideSkip(message: Message): Boolean {
        val queueId = message.queueId ?: return false
        val kind = primerKindByQueueId.getOrPut(queueId) { PushPrimerKindResult(classify(message)) }.kind ?: return false
        var snapshot: PushPermissionSnapshot? = null
        val skip = shouldSkipPushPrimer(kind) { snapshot(foregroundActivity()).also { snapshot = it }.promptState() }
        // Held only until an activity can tell "denied once" from "denied for good"
        if (skip && snapshot?.promptState() == PushPromptState.UNKNOWN) onUndecided()
        if (lastSkipDecisionByQueueId.put(queueId, skip) != skip) {
            val decision = if (skip) "Skipping" else "Showing"
            logger.debug("$decision ${kind.name.lowercase()} message $queueId: state=${snapshot?.promptState()}, ${snapshot?.describe()}", RESERVED_ACTION_LOG_TAG)
        }
        return skip
    }

    private fun classify(message: Message): PushPrimerKind? {
        val kind = PushPrimerDetector.isPrimer(message) { Base64.decode(it, Base64.DEFAULT) }
        if (kind != null) logger.debug("Message ${message.queueId} is a push permission ${kind.name.lowercase()}", RESERVED_ACTION_LOG_TAG)
        return kind
    }

    /**
     * Handles `customerio://request-push-permission`: shows the system prompt when the system still
     * shows one, and opens the notification settings when it no longer does (denied before, Android 12
     * and older, or switched off in Settings).
     */
    fun requestPermission(activity: Activity?) {
        val snapshot = snapshot(activity)
        logger.debug("Request push permission: ${snapshot.describe()}", RESERVED_ACTION_LOG_TAG)
        when (snapshot.requestOutcome) {
            PushPermissionRequestOutcome.NOTHING_TO_DO ->
                logger.debug("Notifications are already on, nothing to ask", RESERVED_ACTION_LOG_TAG)

            PushPermissionRequestOutcome.NOT_DECLARED -> {
                logger.error("Cannot ask for notifications: the app's manifest does not declare $POST_NOTIFICATIONS. Opening notification settings instead", RESERVED_ACTION_LOG_TAG)
                openNotificationSettings(activity)
            }

            PushPermissionRequestOutcome.OPEN_SETTINGS -> {
                logger.debug("The system will not show the prompt, opening notification settings instead", RESERVED_ACTION_LOG_TAG)
                openNotificationSettings(activity)
            }

            PushPermissionRequestOutcome.SHOW_SYSTEM_PROMPT -> {
                // The prompt is asked from an activity of its own, which reads the answer; see onPromptAnswered.
                val intent = Intent(context, PushPermissionRequestActivity::class.java)
                if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                (activity ?: context).startActivity(intent)
                onScreenOpened()
                logger.debug("Asking for notifications", RESERVED_ACTION_LOG_TAG)
            }
        }
    }

    /**
     * The system prompt's answer. Only a real answer records that the user was asked, so a prompt that
     * was swiped away can still show next time. A denial without a prompt means the user denied for good
     * before (for example in the host app's own prompt), so the settings screen opens instead.
     */
    fun onPromptAnswered(activity: Activity?, answer: PushPromptAnswer) {
        logger.debug("Notification prompt answered: $answer", RESERVED_ACTION_LOG_TAG)
        when (answer) {
            PushPromptAnswer.ALLOWED, PushPromptAnswer.DENIED -> markAsked("the user answered the system prompt")
            PushPromptAnswer.DENIED_WITHOUT_PROMPT -> {
                markAsked("the system denied without a prompt")
                openNotificationSettings(activity)
            }
            PushPromptAnswer.NO_ANSWER -> Unit
        }
    }

    /** Handles `customerio://open-notification-settings`: opens this app's notification settings screen. */
    fun openNotificationSettings(activity: Activity?) {
        val packageName = context.packageName
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }
        if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            (activity ?: context).startActivity(intent)
            onScreenOpened()
            logger.debug("Opened notification settings", RESERVED_ACTION_LOG_TAG)
        } catch (e: ActivityNotFoundException) {
            logger.error("No notification settings screen to open: ${e.message}", RESERVED_ACTION_LOG_TAG)
        }
    }

    companion object {
        // Manifest.permission.POST_NOTIFICATIONS needs compileSdk 33, which the SDK has, but the value
        // is spelled out so the constant reads the same on every release.
        const val POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"
        private const val KEY_HAS_ASKED = "has_asked_push_permission"
    }
}
