package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.FallbackExhaustedError

/**
 * Explicit "continue this failed turn" affordance for a model group whose
 * fallback chain was fully exhausted.
 *
 * Deliberately NOT [ChatViewModel._canResume]: `resume()` writes a
 * "the user stopped the previous response" reminder, which is the wrong
 * contract for a provider failure. This action reuses the existing
 * `retryLast()` pipeline instead — same session, same `agentHistory`,
 * completed `tool_use`/`tool_result` pairs preserved, no new user message,
 * and no automatic retry (only a deliberate tap arms it).
 */
internal data class FallbackContinueState(val available: Boolean = false) {

    /**
     * Arm from a terminal failure. Only a fully exhausted group fallback with a
     * surviving assistant turn can be continued; plain network/provider errors,
     * a user Stop and an empty session never arm it.
     */
    fun offer(error: Throwable, hasAssistantTurn: Boolean): FallbackContinueState =
        FallbackContinueState(available = error is FallbackExhaustedError && hasAssistantTurn)

    /**
     * Single-shot claim: the first caller wins and clears the affordance, a
     * second tap (double click, replayed event) gets `claimed = false` and must
     * not start a second run.
     */
    fun claim(): Pair<FallbackContinueState, Boolean> =
        if (available) FallbackContinueState(available = false) to true
        else this to false

    fun clear(): FallbackContinueState = FallbackContinueState(available = false)
}

/** The inline error's action reads "Continue" only while the affordance is armed. */
internal fun continueLabelVisible(state: FallbackContinueState): Boolean = state.available

/** Both the armed state and a free run slot are required to start the continuation. */
internal fun canStartContinue(state: FallbackContinueState, isStreaming: Boolean): Boolean =
    state.available && !isStreaming
