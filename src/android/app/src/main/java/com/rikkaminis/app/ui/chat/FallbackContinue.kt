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
internal data class FallbackContinueState(val assistantMessageId: String? = null) {
    val available: Boolean get() = assistantMessageId != null

    /** Only the specific assistant row that received this failure can offer Continue. */
    fun offer(error: Throwable, failedAssistantId: String?): FallbackContinueState =
        FallbackContinueState(if (error is FallbackExhaustedError) failedAssistantId else null)

    fun belongsTo(messageId: String): Boolean = assistantMessageId == messageId

    /** A stale click or a click on any other banner cannot consume the affordance. */
    fun claim(messageId: String): Pair<FallbackContinueState, Boolean> =
        if (belongsTo(messageId)) clear() to true else this to false

    fun clear(): FallbackContinueState = FallbackContinueState()
}
