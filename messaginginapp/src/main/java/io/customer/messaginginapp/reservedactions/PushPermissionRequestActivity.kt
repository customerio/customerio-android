package io.customer.messaginginapp.reservedactions

import android.app.Activity
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.ActivityCompat
import io.customer.messaginginapp.di.pushPermissionController
import io.customer.sdk.core.di.SDKComponent

/**
 * Asks for the notification permission and reads the answer. Transparent and not exported; it finishes
 * itself once the system answers. A separate activity, because the message that was tapped closes while
 * the system prompt is up, and the answer would be lost with it.
 *
 * It asks only once its window has focus. A system prompt that shows takes that focus away; a prompt the
 * system refuses to show (the user denied for good before, for example in the host app's own prompt)
 * answers without ever taking it. That difference is the only signal Android gives for it.
 */
internal class PushPermissionRequestActivity : Activity() {
    private var requested = false
    private var promptShown = false
    private var rationaleBefore = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            // Recreated while the prompt was up: the system still delivers the answer to this instance.
            requested = savedInstanceState.getBoolean(KEY_REQUESTED)
            promptShown = savedInstanceState.getBoolean(KEY_PROMPT_SHOWN)
            rationaleBefore = savedInstanceState.getBoolean(KEY_RATIONALE_BEFORE)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !requested) {
            requested = true
            rationaleBefore = ActivityCompat.shouldShowRequestPermissionRationale(this, PushPermissionController.POST_NOTIFICATIONS)
            ActivityCompat.requestPermissions(this, arrayOf(PushPermissionController.POST_NOTIFICATIONS), REQUEST_CODE)
        } else if (!hasFocus && requested) {
            promptShown = true
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_REQUESTED, requested)
        outState.putBoolean(KEY_PROMPT_SHOWN, promptShown)
        outState.putBoolean(KEY_RATIONALE_BEFORE, rationaleBefore)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CODE) return
        val answer = pushPromptAnswer(
            hasResult = grantResults.isNotEmpty(),
            granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED,
            promptShown = promptShown,
            rationaleBefore = rationaleBefore,
            rationaleAfter = ActivityCompat.shouldShowRequestPermissionRationale(this, PushPermissionController.POST_NOTIFICATIONS)
        )
        SDKComponent.pushPermissionController.onPromptAnswered(this, answer)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private companion object {
        const val REQUEST_CODE = 7101
        const val KEY_REQUESTED = "requested"
        const val KEY_PROMPT_SHOWN = "prompt_shown"
        const val KEY_RATIONALE_BEFORE = "rationale_before"
    }
}
