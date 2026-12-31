package io.customer.messaginginapp.gist.presentation

import android.content.res.Configuration
import android.graphics.Rect
import android.view.Gravity
import android.view.ViewGroup
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import io.customer.messaginginapp.databinding.ActivityGistBinding
import io.customer.messaginginapp.gist.data.model.MessagePosition
import io.customer.messaginginapp.gist.data.model.engine.RendererSafeAreaInsets
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Layout setup shared by the two modal hosts, GistModalActivity and DialogModalWindow.

private val SAFE_AREA_TYPES = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()

/**
 * Pads the overlay layout rather than the message view: the overlay background still fills the
 * screen behind the bars, while the message is laid out clear of them. Edge-to-edge turns off the
 * window's keyboard resize, so the IME inset is included to keep text inputs above the keyboard.
 *
 * A full-screen message is laid out by [applyFullScreenLayout] instead.
 */
internal fun ActivityGistBinding.applySystemBarInsets(fullScreen: Boolean) {
    if (fullScreen) {
        applyFullScreenLayout()
        return
    }
    ViewCompat.setOnApplyWindowInsetsListener(modalGistViewLayout) { view, insets ->
        val bars = insets.getInsets(SAFE_AREA_TYPES or WindowInsetsCompat.Type.ime())
        view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
        insets
    }
}

internal fun ActivityGistBinding.applyMessagePosition(position: MessagePosition, fullScreen: Boolean) {
    if (fullScreen) {
        modalGistViewLayout.gravity = Gravity.CENTER
        return
    }
    when (position) {
        MessagePosition.CENTER -> modalGistViewLayout.setVerticalGravity(Gravity.CENTER_VERTICAL)
        MessagePosition.BOTTOM -> modalGistViewLayout.setVerticalGravity(Gravity.BOTTOM)
        MessagePosition.TOP -> modalGistViewLayout.setVerticalGravity(Gravity.TOP)
    }
}

/**
 * The SDK sizes a full-screen message and the renderer stretches it to fill that size, so the
 * heights the renderer reports are not applied (applying them could loop, as the content is sized
 * to the view).
 *
 * Phones: the message view fills the window, under the system bars. Tablets: a box centered in the
 * window, [TABLET_SIZE_FRACTION] of its width and height, at most [TABLET_MAX_WIDTH_DP] wide.
 *
 * The view never shrinks, not even for the keyboard, so the background stays full screen. Instead
 * the renderer gets how far the bars, cutout and keyboard reach into the view from each edge, keeps
 * the content clear of them and scrolls the focused field above the keyboard. Everything is
 * recomputed on each inset or size change, so rotation and folding just relayout.
 */
private fun ActivityGistBinding.applyFullScreenLayout() {
    val layout = modalGistViewLayout
    var lastInsets: WindowInsetsCompat? = null

    fun update() {
        val insets = lastInsets ?: return
        val windowWidth = layout.width
        val windowHeight = layout.height
        val density = layout.resources.displayMetrics.density
        val frame = if (isTablet(layout.resources.configuration)) {
            if (windowWidth <= 0 || windowHeight <= 0) return
            val width = min((windowWidth * TABLET_SIZE_FRACTION).roundToInt(), (TABLET_MAX_WIDTH_DP * density).roundToInt())
            val height = (windowHeight * TABLET_SIZE_FRACTION).roundToInt()
            setMessageSize(width, height)
            Rect((windowWidth - width) / 2, (windowHeight - height) / 2, (windowWidth + width) / 2, (windowHeight + height) / 2)
        } else {
            setMessageSize(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            Rect(0, 0, windowWidth, windowHeight)
        }

        val safeArea = insets.getInsets(SAFE_AREA_TYPES)
        val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())

        // How far each window inset reaches past the frame's distance from that window edge.
        fun reach(inset: Int, frameMargin: Int): Int = ceil(max(0, inset - frameMargin) / density).toInt()
        gistView.updateSafeAreaInsets(
            RendererSafeAreaInsets(
                top = reach(safeArea.top, frame.top),
                right = reach(safeArea.right, windowWidth - frame.right),
                bottom = reach(max(safeArea.bottom, keyboard.bottom), windowHeight - frame.bottom),
                left = reach(safeArea.left, frame.left)
            )
        )
    }

    ViewCompat.setOnApplyWindowInsetsListener(layout) { _, insets ->
        lastInsets = insets
        update()
        // The renderer already gets the keyboard above. Newer WebViews also shrink the page for it, which
        // counts it twice and stops the message from scrolling to its end.
        WindowInsetsCompat.Builder(insets).setInsets(WindowInsetsCompat.Type.ime(), Insets.NONE).build()
    }
    // GistModalActivity can add this layout after the window already sent its insets.
    ViewCompat.requestApplyInsets(layout)
    layout.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) update()
    }
}

private fun ActivityGistBinding.setMessageSize(width: Int, height: Int) {
    val params = gistView.layoutParams
    if (params.width == width && params.height == height) return
    gistView.updateLayoutParams<ViewGroup.LayoutParams> {
        this.width = width
        this.height = height
    }
}

private fun isTablet(configuration: Configuration): Boolean =
    configuration.smallestScreenWidthDp >= TABLET_MIN_SMALLEST_WIDTH_DP

private const val TABLET_MIN_SMALLEST_WIDTH_DP = 600

/** Matches iOS: a tablet full-screen message is a box this share of the window's width and height. */
private const val TABLET_SIZE_FRACTION = 0.8f

/** Matches iOS: the tablet box is never wider than this. */
private const val TABLET_MAX_WIDTH_DP = 640
