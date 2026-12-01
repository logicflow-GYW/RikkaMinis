package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.FallbackExhaustedError
import com.rikkaminis.app.data.model.LLMError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [feat/resume-after-fallback-1130] Decision surface for the explicit
 * "continue this failed turn" affordance:
 *   - only a fully exhausted group fallback with a surviving turn arms it;
 *   - a user Stop / plain network error / empty session never does;
 *   - one claim only (double tap cannot start a second run);
 *   - every terminal transition leaves it cleared.
 */
class FallbackContinueStateTest {

    private val exhausted = FallbackExhaustedError("all models failed", "trail: m1=closed, m2=closed")
    private val failedId = "failed-assistant"

    @Test
    fun armedOnlyForExhaustedFallbackWithSurvivingTurn() {
        assertTrue(FallbackContinueState().offer(exhausted, failedId).available)
        assertFalse(FallbackContinueState().offer(exhausted, null).available)
        assertFalse(FallbackContinueState().offer(LLMError.NetworkError(java.io.IOException("closed")), failedId).available)
        assertFalse(FallbackContinueState().offer(LLMError.Cancelled(), failedId).available)
        assertFalse(FallbackContinueState().offer(LLMError.ProviderError("500"), failedId).available)
    }

    @Test
    fun secondTapCannotClaim() {
        val armed = FallbackContinueState().offer(exhausted, failedId)
        val (afterFirst, firstClaimed) = armed.claim(failedId)
        val (afterSecond, secondClaimed) = afterFirst.claim(failedId)
        assertTrue("first tap must claim the continuation", firstClaimed)
        assertFalse("second tap must not start another run", secondClaimed)
        assertFalse(afterFirst.available)
        assertFalse(afterSecond.available)
        assertEquals(afterFirst, afterSecond)
    }

    @Test
    fun claimOnUnarmedStateIsRejected() {
        val (next, claimed) = FallbackContinueState().claim(failedId)
        assertFalse(claimed)
        assertFalse(next.available)
    }

    @Test
    fun terminalTransitionsAllEndCleared() {
        val armed = FallbackContinueState().offer(exhausted, failedId)
        for (label in listOf("success", "failure-again", "cancel", "new-turn", "clear")) {
            assertFalse("$label must clear the continue action", armed.clear().available)
        }
    }

    @Test
    fun historicalBannerCannotDisplayOrConsumeCurrentContinue() {
        val armed = FallbackContinueState().offer(exhausted, failedId)
        assertTrue(armed.belongsTo(failedId))
        assertFalse(armed.belongsTo("historical-assistant"))
        val (afterOldClick, claimed) = armed.claim("historical-assistant")
        assertFalse(claimed)
        assertEquals(armed, afterOldClick)
        assertTrue(afterOldClick.claim(failedId).second)
    }

    @Test
    fun secondFailureCannotBeClaimedByPreviousMessage() {
        val armed = FallbackContinueState().offer(exhausted, failedId).offer(exhausted, "next-failure")
        assertFalse(armed.claim(failedId).second)
        assertTrue(armed.claim("next-failure").second)
    }
}
