package io.customer.messaginginapp.gist.presentation

import android.view.Gravity
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import io.customer.messaginginapp.databinding.ActivityGistBinding
import io.customer.messaginginapp.gist.data.model.Message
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

/** The message property that asks for a full-screen modal: `properties.gist.fullScreen: true`. */
internal const val FULL_SCREEN_PROPERTY = "fullScreen"

/**
 * Whether [message] asked to fill the screen. A separate key rather than a new `position` value, so
 * SDKs that predate it ignore the key and show a normal modal: an unknown position fails
 * `MessagePosition.valueOf` in [Message.gistProperties]. Only a JSON `true` turns it on.
 */
internal val Message.isFullScreen: Boolean
    get() = (properties?.get("gist") as? Map<*, *>)?.get(FULL_SCREEN_PROPERTY) == true

/**
 * The one place that decides whether a modal fills the screen. A full-screen message fills it on
 * every device size today; whether tablets keep a sized card instead is an open product decision
 * that would change only here.
 */
internal fun shouldFillScreen(message: Message): Boolean = message.isFullScreen

/**
 * The height the message view takes in the overlay: the renderer's content height, or all the space
 * inside the system bar insets when the message fills the screen. The overlay itself always spans
 * the whole screen, behind the bars, so the dim or background still reaches every edge, and the IME
 * inset in [applySystemBarInsets] keeps the content above the keyboard in both cases.
 */
internal fun modalViewHeight(fillScreen: Boolean, contentHeight: Int): Int =
    if (fillScreen) ViewGroup.LayoutParams.MATCH_PARENT else contentHeight
