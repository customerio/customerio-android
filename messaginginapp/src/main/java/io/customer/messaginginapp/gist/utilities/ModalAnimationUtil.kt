package io.customer.messaginginapp.gist.utilities

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import androidx.annotation.ColorInt
import io.customer.messaginginapp.gist.data.model.MessagePosition
import io.customer.sdk.core.di.SDKComponent

internal object ModalAnimationUtil {

    const val FALLBACK_COLOR_STRING = "#33000000"

    private const val TRANSLATION_ANIMATION_DURATION = 150L
    private const val ALPHA_ANIMATION_DURATION = 150L
    private const val COLOR_ANIMATION_DURATION = 100L

    private val logger = SDKComponent.logger

    // The message slides in from, and back out to, the edge it's placed at: the top for TOP, the
    // bottom for CENTER and BOTTOM.
    private fun translationOffset(position: MessagePosition): Float =
        if (position == MessagePosition.TOP) -100f else 100f

    fun createEnterAnimation(target: View, overlayEndColor: String, position: MessagePosition): AnimatorSet {
        val translationYAnimator = ObjectAnimator.ofFloat(target, View.TRANSLATION_Y, translationOffset(position), 0f).apply {
            duration = TRANSLATION_ANIMATION_DURATION
        }
        val alphaAnimator = ObjectAnimator.ofFloat(target, View.ALPHA, 0f, 1f).apply {
            duration = ALPHA_ANIMATION_DURATION
        }
        val translationAndAlphaSet = AnimatorSet().apply {
            playTogether(translationYAnimator, alphaAnimator)
        }
        target.alpha = 0f

        val backgroundColorAnimator = ObjectAnimator.ofArgb(
            target,
            "backgroundColor",
            Color.TRANSPARENT,
            parseColorSafely(overlayEndColor)
        ).apply {
            duration = COLOR_ANIMATION_DURATION
            startDelay = 0
        }
        val colorSet = AnimatorSet().apply {
            play(backgroundColorAnimator)
        }

        return AnimatorSet().apply {
            playSequentially(translationAndAlphaSet, colorSet)
        }
    }

    fun createExitAnimation(target: View, position: MessagePosition): AnimatorSet {
        val backgroundColor = extractBackgroundColor(target)
        val backgroundColorAnimator = ObjectAnimator.ofArgb(
            target,
            "backgroundColor",
            parseColorSafely(backgroundColor),
            Color.TRANSPARENT
        ).apply {
            duration = COLOR_ANIMATION_DURATION
            startDelay = 0
        }
        val colorSet = AnimatorSet().apply {
            play(backgroundColorAnimator)
        }

        val translationYAnimator = ObjectAnimator.ofFloat(target, View.TRANSLATION_Y, 0f, translationOffset(position)).apply {
            duration = TRANSLATION_ANIMATION_DURATION
        }
        val alphaAnimator = ObjectAnimator.ofFloat(target, View.ALPHA, 1f, 0f).apply {
            duration = ALPHA_ANIMATION_DURATION
        }
        val translationAndAlphaSet = AnimatorSet().apply {
            playTogether(translationYAnimator, alphaAnimator)
        }

        return AnimatorSet().apply {
            playSequentially(colorSet, translationAndAlphaSet)
        }
    }

    @ColorInt
    private fun parseColorSafely(color: String): Int {
        return try {
            Color.parseColor(color)
        } catch (ignored: IllegalArgumentException) {
            logger.error(ignored.message ?: "Error parsing in-app overlay color")
            Color.parseColor(FALLBACK_COLOR_STRING)
        }
    }

    private fun extractBackgroundColor(target: View): String {
        val backgroundDrawable = target.background
        if (backgroundDrawable is ColorDrawable) {
            return String.format("#%08X", backgroundDrawable.color)
        }

        return FALLBACK_COLOR_STRING
    }
}
