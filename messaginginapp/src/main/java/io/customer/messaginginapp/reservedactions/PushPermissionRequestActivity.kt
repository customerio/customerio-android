package io.customer.messaginginapp.reservedactions

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import androidx.core.app.ActivityCompat
import io.customer.messaginginapp.di.pushPermissionController
import io.customer.sdk.core.di.SDKComponent
import io.customer.sdk.tracking.TrackableScreen

/**
 * Asks for the notification permission and reads the answer. Transparent and not exported; it finishes
 * itself once the system answers. A separate activity, because the message that was tapped closes while
 * the system prompt is up, and the answer would be lost with it.
 *
 * It asks only once its window has focus. The system's permission activity takes that focus even when it
 * refuses to show a prompt (the user denied for good before, for example in the host app's own prompt),
 * but then it answers within a few hundred milliseconds, faster than a person can read and close a prompt.
 * How long the focus was gone is the only signal Android gives for it.
 */
internal class PushPermissionRequestActivity : Activity(), TrackableScreen {
    private var requested = false

    /** Uptime when the system's permission activity took the focus; 0 until it does. */
    private var focusLostAt = 0L

    private var rationaleBefore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            // Recreated while the prompt was up: the system still delivers the answer to this instance.
            requested = savedInstanceState.getBoolean(KEY_REQUESTED)
            focusLostAt = savedInstanceState.getLong(KEY_FOCUS_LOST_AT)
            rationaleBefore = savedInstanceState.getBoolean(KEY_RATIONALE_BEFORE)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !requested) {
            requested = true
            rationaleBefore = ActivityCompat.shouldShowRequestPermissionRationale(this, PushPermissionController.POST_NOTIFICATIONS)
            ActivityCompat.requestPermissions(this, arrayOf(PushPermissionController.POST_NOTIFICATIONS), REQUEST_CODE)
        } else if (!hasFocus && requested && focusLostAt == 0L) {
            focusLostAt = SystemClock.uptimeMillis()
        }
    }

    // Not a screen of the app: automatic screen tracking would send the app's label and set the in-app
    // route to it, and this translucent activity never restarts the host to set it back.
    override fun getScreenName(): String? = null

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_REQUESTED, requested)
        outState.putLong(KEY_FOCUS_LOST_AT, focusLostAt)
        outState.putBoolean(KEY_RATIONALE_BEFORE, rationaleBefore)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CODE) return
        val focusGoneMs = if (focusLostAt == 0L) 0L else SystemClock.uptimeMillis() - focusLostAt
        SDKComponent.logger.debug("Notification permission result ${focusGoneMs}ms after the system took the focus", RESERVED_ACTION_LOG_TAG)
        val answer = pushPromptAnswer(
            hasResult = grantResults.isNotEmpty(),
            granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED,
            promptShown = focusGoneMs >= PROMPT_MIN_VISIBLE_MS,
            rationaleBefore = rationaleBefore,
            rationaleAfter = ActivityCompat.shouldShowRequestPermissionRationale(this, PushPermissionController.POST_NOTIFICATIONS)
        )
        // After process death the system can restore this activity before a late-initializing host (React
        // Native, Flutter, Expo) has set the SDK up, and the controller cannot be built yet.
        runCatching { SDKComponent.pushPermissionController }
            .onSuccess { it.onPromptAnswered(this, answer) }
            .onFailure { SDKComponent.logger.error("Notification prompt answered before the SDK was initialized, dropping the answer: ${it.message}", RESERVED_ACTION_LOG_TAG) }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private companion object {
        const val REQUEST_CODE = 7101
        const val KEY_REQUESTED = "requested"
        const val KEY_FOCUS_LOST_AT = "focus_lost_at"

        /**
         * A focus loss shorter than this is the system answering without a prompt. Measured at about 250 ms on
         * an emulator; a person needs longer to see a prompt and close it.
         */
        const val PROMPT_MIN_VISIBLE_MS = 700L
        const val KEY_RATIONALE_BEFORE = "rationale_before"
    }
}
