package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.ToolLoopDetector
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AnthropicReplay
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.LLMUsage
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.provider.LLMProvider
import com.rikkaminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.flow.Flow

/**
 * FE-5 route C step 3: the surface of ChatViewModel that
 * [AgentLoopEngine.runAgentLoop] actually needs, expressed as an interface so
 * the engine body is a verbatim lift of the original loop (member references
 * become `host.` calls) and can be JVM-tested against a fake host.
 *
 * Grouped by concern:
 *  - chat history / tools (read + sanitize + offload/trim)
 *  - assistant-message presentation (update/persist)
 *  - tool dispatch
 *  - inline error / banner state
 *  - provider-adjacent helpers (dynamic max tokens, offload stream, budget)
 *  - run lifecycle extras (title generation, queued-prompt injection/drain)
 *
 * Anything NOT here stays on the VM — the engine cannot reach it by design.
 */
internal interface AgentLoopHost {
    val contextManagementPolicy: ContextManagementPolicy get() = ContextManagementPolicy.current()
    val isContextCompacting: Boolean get() = false
    suspend fun awaitContextCompaction(): Boolean = true
    val pendingContextLogicalRoundId: String? get() = null
    val pendingContextContinuationTail: String? get() = null
    /** A previously reported window belongs only to its original provider route. */
    val pendingProviderWindow: Pair<String, Int>? get() = null
    suspend fun pauseForContext(descriptor: ContextPauseDescriptor) {}
    suspend fun onContextRequestReady() {}
    suspend fun recordModelDispatch(logicalRoundId: String, attemptId: String, runId: String, modelId: String) {}
    fun publishContextPausedAssistant(assistantId: String, text: String, blocks: List<AssistantBlock>) {
        updateAssistantMessage(assistantId, text, false, blocks)
    }
    // ── identity & session ────────────────────────────────────────────────
    val activeSessionId: String

    /** Localized string lookup (the loop surfaces several i18n errors). */
    fun string(resId: Int, vararg args: Any): String

    /** One-shot transient toast event (model-switch notice). */
    fun emitFallbackToast(text: String)

    /** Session-list preview update after a completed turn. */
    fun updateSessionPreview(text: String)

    // ── history & tools ───────────────────────────────────────────────────
    val agentHistory: MutableList<LLMMessage>
    val agentTools: List<AgentToolDefinition>
    fun sanitizeAgentHistory()
    fun effectiveContextWindowTokens(): Int?
    fun effectiveAgentHistory(): List<LLMMessage>
    /** Final privacy/replay projection, before measuring the actual request. */
    fun projectMessagesForModel(messages: List<LLMMessage>): List<LLMMessage> = messages
    fun applyRequestImageBudget(messages: List<LLMMessage>): List<LLMMessage>
    fun checkContextBeforeSend(): Boolean
    /**
     * [fix/context-exhausted-loop] Side-effect-free form of the same verdict
     * [checkContextBeforeSend] acts on: is the context at/over the hard window
     * ceiling? The send entry *blocks* on it (dialog + stashed draft), which is
     * the wrong shape for the agent loop — a loop cannot stash a draft, and
     * blocking a turn that might still succeed would kill working runs. The
     * loop uses this only where failure is proven (an empty length-wall turn).
     *
     * Shares one implementation with [checkContextBeforeSend] so the two
     * landing points can never drift apart again.
     */
    fun isContextExhausted(): Boolean
    /**
     * [fix/offload-stale-token-compact] Returns the post-offload token
     * estimate (same accounting basis as [lastContextTokens]) when this pass
     * actually offloaded parts, or null when nothing was offloaded (policy
     * disabled / below threshold / candidate pool dry). The engine uses the
     * non-null value for the compact + hard-trim decisions that immediately
     * follow, instead of the pre-offload [lastContextTokens] — see the
     * 2026-09-25 logs: two real sessions offloaded down to 117470/250000 and
     * 91107/200000 yet still triggered a summary because the decision ran on
     * the stale pre-offload figure (166806 / 147380). The next provider
     * Usage chunk refreshes loopState.lastContextTokens as before, so this
     * return value never persists beyond the turn it was computed in.
     */
    fun offloadContextIfNeeded(contextWindow: Int, lastContextTokens: Int, force: Boolean = false): Int?
    fun trimContextHistoryWindow(contextWindow: Int, lastContextTokens: Int)
    fun trimContextHistoryResult(contextWindow: Int, lastContextTokens: Int): HistoryActionResult {
        if (!contextManagementPolicy.trim) return HistoryActionResult.Disabled
        if (isContextCompacting) return HistoryActionResult.InFlight
        val before = agentHistory.toList()
        trimContextHistoryWindow(contextWindow, lastContextTokens)
        return if (before == agentHistory) HistoryActionResult.Unchanged
            else HistoryActionResult.Changed((before.size - agentHistory.size).coerceAtLeast(0))
    }
    /**
     * [T-auto-compact-in-loop] Turn-boundary automatic summarization: before
     * the loop falls back to the hard [trimContextHistoryWindow] (which drops
     * the oldest turns verbatim and breaks semantic continuity), ask the host
     * to summarise the old turns into a `<context-summary>` instead. Returns
     * true when a compact was actually started (the host gates on
     * _isCompacting / in-stream state), so the loop can await it.
     */
    suspend fun maybeAutoCompactInLoop(contextWindow: Int, lastContextTokens: Int): Boolean
    fun unavailableGroupMembers(): List<String>

    // ── assistant message presentation ────────────────────────────────────
    /**
     * Append the empty assistant placeholder bubble to the UI message list
     * before the first stream chunk arrives (mirrors iOS isAwaitingModelResponse
     * "thinking" gap). Must run on Main so the message is present before the
     * first streaming delta — otherwise [com.rikkaminis.app.ui.chat.mergeStreamingOverlay]
     * cannot match the assistantId and the live reply never renders.
     */
    suspend fun addAssistantPlaceholder(assistantId: String, thinkingLevel: ThinkingLevel?)
    fun updateAssistantMessage(
        assistantId: String,
        text: String,
        isStreaming: Boolean,
        blocks: List<AssistantBlock>,
        isAwaitingModelResponse: Boolean = false,
    )
    fun buildTurnParts(
        allToolBlocks: List<AssistantBlock>,
        turnStartBlockIndex: Int,
        toolCallInputs: Map<String, String>,
    ): List<AgentContentPart>
    fun buildAssistantPartsJson(
        parts: List<AgentContentPart>,
        toolBlockMeta: Map<String, AssistantBlock>,
    ): String
    suspend fun persistAssistantTurn(
        parts: List<AgentContentPart>,
        usage: LLMUsage?,
        reasoningContent: String? = null,
        toolBlockMeta: Map<String, AssistantBlock> = emptyMap(),
        modelId: String? = null,
        entryId: String? = null,
        // [surgery-1120 A-01] Stable row id for this streamed attempt, derived
        // from its turn identity. Null keeps the existing random UUID.
        stableId: String? = null,
        anthropicReplay: AnthropicReplay? = null,
    ): String?
    /**
     * [fix/early-turn-persist] Refresh an assistant row that was already
     * persisted BEFORE its tools ran (see the dispatch site in
     * AgentLoopEngine). Tools can run for minutes; writing the turn up-front
     * means a process kill inside that window no longer erases text the user
     * already read on screen — only the tool outcomes are missing. The row is
     * updated in place so the turn still occupies exactly one DB row.
     */
    suspend fun updatePersistedAssistantTurn(
        dbId: String,
        parts: List<AgentContentPart>,
        toolBlockMeta: Map<String, AssistantBlock>,
        anthropicReplay: AnthropicReplay? = null,
    )
    /**
     * [T-sensitive-transcript] [transcriptRedactions] maps tool-call id to the
     * text that should REPLACE its result in the persisted conversation. The
     * caller decides — it is the only place that still has the command line —
     * and this layer only writes. Empty by default so callers without that
     * context (the interruption path) keep their previous behaviour.
     */
    suspend fun persistToolResultMessage(
        parts: List<AgentContentPart>,
        transcriptRedactions: Map<String, String> = emptyMap(),
    ): String?

    // ── tool dispatch ─────────────────────────────────────────────────────
    suspend fun executeTool(
        name: String,
        argsJson: String,
        toolId: String,
        toolBlocks: MutableList<AssistantBlock>,
        assistantId: String,
        currentText: String,
    ): ToolExecutionResult
    fun preflightValidateToolCall(
        name: String,
        args: org.json.JSONObject,
        tools: List<AgentToolDefinition>,
    ): String?

    // ── inline error / banner ─────────────────────────────────────────────
    fun setInlineError(errorText: String, detail: String? = null)
    fun setTransientInlineError(errorText: String)
    fun clearInlineError()

    // ── provider-adjacent ─────────────────────────────────────────────────
    fun dynamicMaxTokens(provider: LLMProvider, lastContextTokens: Int = 0): Int
    fun streamChatTurnOffloaded(
        provider: LLMProvider,
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
        // [surgery-1120 A-01] Stable per-attempt identity and the rendezvous
        // the engine completes after its transcript row is durable.
        turnId: String? = null,
        transcriptCommit: com.rikkaminis.app.sandbox.offload.TranscriptCommitHandle? = null,
    ): Flow<LLMStreamChunk>

    // ── run lifecycle extras ──────────────────────────────────────────────
    fun generateSessionTitleIfNeeded()

    /**
     * [fix/rv1014-g1] Semantic auto-title trigger: does the session still need
     * a title? Replaces the positional `turn == 0` guard at the loop's two
     * auto-title call sites — a first turn that stalls (empty round + recovery
     * retry) reaches the decision point with turn != 0, and under the old
     * positional condition the auto-title was skipped until the next send (or
     * forever). Shares one criterion with [generateSessionTitleIfNeeded]'s
     * internal "title-already-set" guard so the two can never drift; the
     * function's own guards (in-flight / max-attempts / already-set) keep it
     * idempotent, so repeated true reads never duplicate or overwrite a
     * user-edited title.
     */
    val sessionTitleNeedsGeneration: Boolean
    suspend fun injectQueuedPromptsAsNewTurn(
        finishedAssistantId: String,
        finishedAccumulatedText: String,
        finishedAllToolBlocks: List<AssistantBlock>,
    ): InjectedTurn?
    suspend fun drainQueuedPrompts(): String?
    fun finalizeAtTurnLimit(
        assistantId: String,
        text: String,
        blocks: List<AssistantBlock>,
        /** [fix/runtime-limits-audit] The turn ceiling THIS run used (snapshot at runAgentLoop entry) — the banner quotes it so a mid-run settings change can't make the number lie. */
        maxTurnsThisRun: Int,
    )

    /**
     * [fix/budget-stop-silent-exit] Finalize a run interrupted by an execution
     * budget stop (provider-attempt limit / turn limit / deadline). Same shape
     * as [finalizeAtTurnLimit] — keep accumulated content, drop streaming
     * state, attach an inline banner, mark resumable — but with a distinct
     * message so the user can tell "ran out of runway" from "hit the 200-turn
     * ceiling". [reason] is the t7BudgetStopReason string (e.g.
     * "provider_attempt_limit").
     */
    fun finalizeBudgetStop(
        assistantId: String,
        text: String,
        blocks: List<AssistantBlock>,
        reason: String,
        /** [fix/runtime-limits-audit] This run's budget limits (snapshot at run entry) — banners quote them, not live re-reads. */
        maxProviderAttemptsThisRun: Int = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxProviderAttempts(),
        maxTurnsThisRun: Int = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxTurns(),
    )

    /**
     * [feat/provider-exec-concurrency] Queue-position observability hook.
     * Called when the :modelservice worker reports this run is waiting for
     * an execution slot (another session's stream holds the pool).
     * [waitingAhead] = requests queued ahead of this one; 0 = the slot was
     * acquired and the provider call is starting.
     */
    fun onQueueStatus(waitingAhead: Int)

    // ── routing / retry bookkeeping ───────────────────────────────────────
    val toolLoopDetector: ToolLoopDetector
    val groupRouter: com.rikkaminis.app.data.routing.GroupRouter

    /**
     * [T-thinking-effective-level] The level this turn will ACTUALLY send —
     * already folded through `supportsReasoning` and the model ceiling by the
     * host. Callers pass it straight to the provider; they must NOT re-apply
     * either guard, or the two layers can drift apart again (that drift is
     * what made the navbar badge claim "High" while the wire carried OFF).
     */
    val thinkingLevel: ThinkingLevel
    val isStreaming: Boolean
    val enhancedCacheEnabled: Boolean
    val autoRetryAttempt: Int
    val autoRetryCountdown: Int
    val activeEntryId: String?
    val promptQueueDepth: Int
    val activeConfigModelEntries: List<com.rikkaminis.app.data.model.ModelEntry>
    fun providerInstanceLabel(instanceId: String): String?
    fun setAutoRetry(attempt: Int, countdownSec: Int)
    fun setAutoRetryCountdown(countdownSec: Int)
    fun resetAutoRetry()
    fun noteModelNames(modelName: String, providerName: String?, entryId: String?)
    fun setActiveEntryId(entryId: String)
    fun setCanResume(value: Boolean)
    fun bumpFallbackTrigger()
    fun setLastTurnContextTokens(tokens: Int)

    /**
     * [T-adaptive-compact-reserve] Report the raw turn-to-turn context growth
     * (tokens) so the host can size the auto-compact reserve to this session's
     * actual per-turn appetite. Callers must only report a delta between two
     * live context readings (never `firstReading − 0`), and never a shrink.
     */
    fun recordContextGrowth(deltaTokens: Int)

    fun setEnhancedCache(enabled: Boolean)
    fun updateCurrentModel(model: com.rikkaminis.app.data.model.LLMModel)
    fun setCurrentProvider(provider: LLMProvider)
    fun setProviderName(label: String)
}

/** Result of injecting queued prompts as a new turn mid-loop (was a VM nested type). */
internal data class InjectedTurn(val newAssistantId: String)
