package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.conversation.ContextEstimator
import com.rikkaminis.app.conversation.PreflightVerdict
import com.rikkaminis.app.conversation.preflightContextBudget
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.LLMMessage

/**
 * [deep-audit-1016 6a] Re-derive a turn's request budget for the member that is
 * about to serve it — the ONE definition of "what a provider switch does to the
 * output budget and to the calibration".
 *
 * Why it must exist (field shape: HTTP 400 right after a fallback): a turn
 * captures its budget ONCE, before the retry loop, from the member that serves
 * the *first* attempt. Both fallback switches then replace
 * `loopState.currentProvider` mid-turn and re-enter the retry loop, which
 * re-uses that captured `maxTokens` — sized for the member we just left. A
 * group whose first entry is a 64K-output model falling back to a 4K-output
 * one therefore sent `max_tokens = 64000` to the 4K member, and the
 * calibration sample was charged to the OLD member's per-(provider, model)
 * key. [audit2 BUG-02] fixed exactly this for the turn-entry read; the two
 * fallback switches are the same defect one level down (this audit's 6a).
 *
 * Pure by construction — every provider-dependent value is an argument, so the
 * decision table is JVM-testable without an Android host
 * (see `RequestBudgetRecomputeTest`).
 */
internal object RequestBudgetRecompute {

    /** The recalculation for one provider: estimates + the output budget it implies. */
    data class Result(
        /** Provider-neutral estimate of the request input (before calibration). */
        val rawEstimateTokens: Long,
        /** [rawEstimateTokens] scaled by the provider's calibration coefficient. */
        val calibratedEstimateTokens: Long,
        val verdict: PreflightVerdict,
        /** Output budget to send with the request. */
        val maxTokens: Int,
    )

    /**
     * @param messages the exact message list the request will carry.
     * @param systemPrompt the same system prompt the request will carry.
     * @param tools the same tool schemas the request will carry.
     * @param calibrationRatioPercent the NEW provider's coefficient (100 = calibrated-equal).
     * @param windowTokens the NEW provider's effective context window (0/negative = unknown).
     * @param providerMaxTokens `dynamicMaxTokens(newProvider, …)` — what the member can emit.
     * @param outputFloor minimum output budget (`MIN_MAX_TOKENS_CONST`).
     */
    fun forProvider(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        tools: List<AgentToolDefinition>,
        calibrationRatioPercent: Long,
        windowTokens: Int,
        providerMaxTokens: Int,
        outputFloor: Int,
    ): Result {
        val rawEstimate = ContextEstimator.estimateRequestTokens(
            messages = messages,
            systemPrompt = systemPrompt,
            tools = tools,
        )
        val calibrated = rawEstimate * calibrationRatioPercent / 100
        val verdict = preflightContextBudget(
            window = windowTokens,
            estimatedInput = calibrated,
            requestedMaxTokens = providerMaxTokens,
            outputFloor = outputFloor,
        )
        val maxTokens = when (verdict.decision) {
            PreflightVerdict.Decision.PASS -> providerMaxTokens
            PreflightVerdict.Decision.SHRINK_OUTPUT ->
                verdict.suggestedMaxTokens ?: providerMaxTokens
            // Mid-turn we do NOT re-run the offload → auto-compact → hard-trim
            // pipeline (that is the turn entry's job and it needs the host).
            // Floor the output instead — the same terminal answer the pipeline
            // gives once the history has been shrunk as far as it goes; the
            // next turn entry re-runs the full pipeline while still over.
            PreflightVerdict.Decision.NEEDS_COMPACTION -> outputFloor
        }
        return Result(
            rawEstimateTokens = rawEstimate,
            calibratedEstimateTokens = calibrated,
            verdict = verdict,
            maxTokens = maxTokens,
        )
    }
}

/**
 * [fix/r3-chat-1119 F-11] May the agent loop keep calling the model after an
 * execution-budget gate fired, and when must the post-loop tail hand the run
 * over to `finalizeBudgetStop`?
 *
 * The two TOOL-executor budget gates (`tool_calls` / `shell_commands` in
 * `ChatPromptAndTools.kt`) set `t7BudgetStopReason` and refuse the call, but
 * they run outside this loop. With no check here the run kept asking the model
 * for the next turn while the T7 reducer already stood in FINALIZING — burning
 * the remaining turns on an empty spin — and the exit tail then read the reason
 * and rewrote a run that had answered to completion into a budget failure.
 *
 * The reason is a STATE the run observed, not a claim about how it left: a
 * gate that fired and was then answered to completion must not be reported as
 * an interrupted run, and a gate that actually stopped the run must not be
 * dropped. Both readings live here so the two cannot drift.
 */
internal object BudgetStopExitPolicy {

    /**
     * A budget gate fired: the model owes no further call — no tool results are
     * pending, nothing is being streamed — so the loop must leave now with the
     * content already accumulated.
     */
    fun shouldStopLoop(budgetStopReason: String?): Boolean = budgetStopReason != null

    /**
     * The post-loop tail finalizes as a budget stop ONLY when the run was
     * actually interrupted by it. A clean model completion that merely
     * coexisted with a budget reason keeps its normal exit.
     */
    fun shouldFinalizeBudgetStop(budgetStopReason: String?, loopExitedNormally: Boolean): Boolean =
        budgetStopReason != null && !loopExitedNormally

    /**
     * The reason the EXIT DECISION TABLE may see. A run that finished its
     * answer is recorded SUCCEEDED / COMPLETED even when a gate fired earlier
     * in the same run — the reason is a state the run observed, and the
     * terminal state must describe how it left.
     */
    fun effectiveBudgetStopReason(budgetStopReason: String?, loopExitedNormally: Boolean): String? =
        if (shouldFinalizeBudgetStop(budgetStopReason, loopExitedNormally)) budgetStopReason else null
}
