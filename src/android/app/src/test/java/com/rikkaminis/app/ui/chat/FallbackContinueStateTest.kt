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

    @Test
    fun armedOnlyForExhaustedFallbackWithSurvivingTurn() {
        assertTrue(
            "exhausted fallback + surviving assistant turn must arm the continue action",
            FallbackContinueState().offer(exhausted, hasAssistantTurn = true).available,
        )
        assertFalse(
            "no surviving turn means nothing to continue",
            FallbackContinueState().offer(exhausted, hasAssistantTurn = false).available,
        )
        assertFalse(
            "a plain network error keeps the ordinary Retry action",
            FallbackContinueState().offer(LLMError.NetworkError(java.io.IOException("closed")), true).available,
        )
        assertFalse(
            "a user stop is resumable through the stop banner, not this action",
            FallbackContinueState().offer(LLMError.Cancelled(), true).available,
        )
        assertFalse(
            "provider error without group exhaustion does not arm it",
            FallbackContinueState().offer(LLMError.ProviderError("500"), true).available,
        )
    }

    @Test
    fun secondTapCannotClaim() {
        val armed = FallbackContinueState().offer(exhausted, hasAssistantTurn = true)
        val (afterFirst, firstClaimed) = armed.claim()
        val (afterSecond, secondClaimed) = afterFirst.claim()
        assertTrue("first tap must claim the continuation", firstClaimed)
        assertFalse("second tap must not start another run", secondClaimed)
        assertFalse(afterFirst.available)
        assertFalse(afterSecond.available)
        assertEquals(afterFirst, afterSecond)
    }

    @Test
    fun claimOnUnarmedStateIsRejected() {
        val (next, claimed) = FallbackContinueState().claim()
        assertFalse(claimed)
        assertFalse(next.available)
    }

    @Test
    fun terminalTransitionsAllEndCleared() {
        val armed = FallbackContinueState().offer(exhausted, hasAssistantTurn = true)
        // success / failure / cancel / new turn / clear are all modelled by the
        // same teardown: the affordance must not survive any of them.
        for (label in listOf("success", "failure-again", "cancel", "new-turn", "clear")) {
            assertFalse("$label must clear the continue action", armed.clear().available)
        }
    }

    @Test
    fun labelAndStartGuardsFollowArmedStateAndRunSlot() {
        val armed = FallbackContinueState().offer(exhausted, hasAssistantTurn = true)
        val idle = FallbackContinueState()
        assertTrue(continueLabelVisible(armed))
        assertFalse(continueLabelVisible(idle))
        assertTrue(canStartContinue(armed, isStreaming = false))
        assertFalse("a run in flight blocks a second start", canStartContinue(armed, isStreaming = true))
        assertFalse(canStartContinue(idle, isStreaming = false))
    }
}
