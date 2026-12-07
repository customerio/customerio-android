package io.customer.messaginginapp.gist.presentation

import android.view.Gravity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import io.customer.messaginginapp.databinding.ActivityGistBinding
import io.customer.messaginginapp.gist.data.model.MessagePosition

// Layout setup shared by the two modal hosts, GistModalActivity and DialogModalWindow.

/**
 * Pads the overlay layout rather than the message view: the overlay background still fills the
 * screen behind the bars, while the message is laid out clear of them. Edge-to-edge turns off the
 * window's keyboard resize, so the IME inset is included to keep text inputs above the keyboard.
 */
internal fun ActivityGistBinding.applySystemBarInsets() {
    ViewCompat.setOnApplyWindowInsetsListener(modalGistViewLayout) { view, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or
                WindowInsetsCompat.Type.ime()
        )
        view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
        insets
    }
}

internal fun ActivityGistBinding.applyMessagePosition(position: MessagePosition) {
    when (position) {
        MessagePosition.CENTER -> modalGistViewLayout.setVerticalGravity(Gravity.CENTER_VERTICAL)
        MessagePosition.BOTTOM -> modalGistViewLayout.setVerticalGravity(Gravity.BOTTOM)
        MessagePosition.TOP -> modalGistViewLayout.setVerticalGravity(Gravity.TOP)
    }
}
