package io.customer.messaginginapp.reservedactions

import org.amshove.kluent.shouldBeEqualTo
import org.junit.jupiter.api.Test

/** How the system prompt's outcome is read. */
class PushPromptAnswerTest {
    private fun answer(
        hasResult: Boolean = true,
        granted: Boolean = false,
        promptShown: Boolean = true,
        rationaleBefore: Boolean = false,
        rationaleAfter: Boolean = false
    ) = pushPromptAnswer(hasResult, granted, promptShown, rationaleBefore, rationaleAfter)

    @Test
    fun pushPromptAnswer_givenAllowed_expectAllowed() {
        answer(granted = true) shouldBeEqualTo PushPromptAnswer.ALLOWED
    }

    @Test
    fun pushPromptAnswer_givenFirstDenial_expectDenied() {
        answer(rationaleAfter = true) shouldBeEqualTo PushPromptAnswer.DENIED
    }

    @Test
    fun pushPromptAnswer_givenSecondDenial_expectDenied() {
        answer(rationaleBefore = true, rationaleAfter = false) shouldBeEqualTo PushPromptAnswer.DENIED
    }

    @Test
    fun pushPromptAnswer_givenDenialWithoutPrompt_expectDeniedWithoutPrompt() {
        // Denied for good before, for example in the host app's own prompt: the system answers at once
        answer(promptShown = false) shouldBeEqualTo PushPromptAnswer.DENIED_WITHOUT_PROMPT
    }

    @Test
    fun pushPromptAnswer_givenRealDenialAnsweredQuickly_expectDenied() {
        // A quick tap on Don't allow still moves the rationale flag, so it is never read as a denial without a prompt
        answer(promptShown = false, rationaleAfter = true) shouldBeEqualTo PushPromptAnswer.DENIED
        answer(promptShown = false, rationaleBefore = true) shouldBeEqualTo PushPromptAnswer.DENIED
    }

    @Test
    fun pushPromptAnswer_givenPromptClosedWithoutAnswer_expectNoAnswer() {
        // Swiped away or Back: no rationale before or after, so it is not a denial
        answer() shouldBeEqualTo PushPromptAnswer.NO_ANSWER
        // Interrupted: the system reports no result
        answer(hasResult = false) shouldBeEqualTo PushPromptAnswer.NO_ANSWER
    }
}
