package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.data.ContextPolicy
import com.rikkaminis.app.conversation.CompactEffect
import com.rikkaminis.app.conversation.ContextCompactor
import com.rikkaminis.app.conversation.compactAll
import com.rikkaminis.app.R
import kotlinx.coroutines.delay

// [FE-5 batch 8] Context management cluster (reloadSessionFromDb /
// checkContextBeforeSend / maybeTriggerAutoCompact / awaitAutoCompactIfNeeded)
// extracted verbatim from ChatViewModel as extension functions.


/**
 * Re-load the current session's UI message list from disk so any
 * cached-marker change (revert) gets re-applied through Phase-2.5-
 * style restore. Defers to the existing [loadSession] entry; that
 * function reads `_cachedLatestMarker` we just refreshed and routes
 * through [applyCompactMarkerGraying] to (re)position the divider.
 */
internal fun ChatViewModel.reloadSessionFromDb() {
    if (realSessionId.isEmpty() && sessionId.isEmpty()) return
    // [fix/same-class-cleanup] The queued-bubble re-attach that used to live
    // here moved into loadSession's tail — the rebuild is the ROOT of the
    // drop, so the fix belongs at the root: every loadSession caller now
    // inherits it (init, safe-mode-cleared retry, this wrapper, and any
    // future one). This wrapper stays as the named entry for the revert
    // path's comment history.
    loadSession()
}

/**
 * Build the UI-only queued bubble for a [QueuedPrompt]. Single source of
 * truth for the queued-bubble shape — enqueuePrompt and the reload
 * re-attach path both render through this so the two can't drift.
 */
internal fun queuedPromptBubble(prompt: QueuedPrompt): ChatMessage {
    val pendingAttachments = prompt.attachments
    // [sweep-p1] image-first contract — the send path persists
    // `attachmentNames = imageNames + nonImageNames` (prepareUserAttachments),
    // and the chip renderer (UserAttachmentList) drops the first
    // imageUris.size names as images before pairing the rest with
    // attachmentUris. A mixed original order here would shift every
    // name↔uri pair by one while the prompt is queued.
    val images = pendingAttachments.filter { it.isImage }
    val nonImages = pendingAttachments.filterNot { it.isImage }
    return ChatMessage(
        id = "queued_msg_${prompt.id}",
        role = "user",
        content = prompt.text,
        imageUris = images.map { it.uri },
        attachmentNames = images.map { it.fileName } + nonImages.map { it.fileName },
        attachmentUris = nonImages.map { it.uri },
        isQueued = true,
        queuedPromptId = prompt.id,
    )
}

/**
 * [T-adaptive-compact-window] + [T-adaptive-compact-reserve] The policy that
 * trigger decisions actually use: tier thresholds for [contextWindow], shifted
 * earlier by this session's adaptive growth reserve.
 *
 * Single entry point on purpose — the compact decision, the pre-send advisory
 * and the offload pass must all agree on where the lines are, otherwise a
 * compact can fire before the offload that was supposed to slim the history it
 * is about to summarise.
 *
 * The reserve is 0 until a turn-to-turn delta has been measured (see
 * [ContextGrowthTracker]), so a cold session behaves exactly as before.
 */
internal fun ChatViewModel.effectiveContextPolicy(contextWindow: Int): ContextPolicy =
    ContextPolicy.forContextWindow(contextWindow).reservedForGrowth(
        reserveTokens = contextGrowthTracker.reserveTokens(contextWindow),
        contextWindow = contextWindow,
    )

/**
 * [fix/context-exhausted-loop] A context-pressure reading: the tokens the
 * provider last reported, the live window they are measured against, and the
 * resulting [ContextPolicy] verdict.
 */
internal data class ContextPressure(
    val tokens: Int,
    val window: Int,
    val result: ContextPolicy.CheckResult,
)

/**
 * [fix/context-exhausted-loop] The single source of truth for "how much
 * pressure is the context under right now". Returns null when there is no
 * reading yet (first call of a run) or the window is unknown — callers treat
 * that as "no pressure".
 *
 * Why this exists: the EXHAUSTED verdict used to be computed inline inside
 * [checkContextBeforeSend], which only the send entry calls. The agent loop's
 * own turns never consulted it, so [ContextCompactor]'s KDoc claim that
 * "EXHAUSTED blocking lives at the send entry" described the entry and was
 * simply false for the loop — the 2026-09-20 field log shows
 * `[AutoCompactLoop] skipped: EXHAUSTED` immediately followed by a fresh
 * `chat stream offload -> :modelservice` request, three times in a row.
 * Both landing points now read this one function, so they cannot drift.
 */
internal fun ChatViewModel.contextPressure(): ContextPressure? {
    val tokens = _lastTurnContextTokens.value
    if (tokens <= 0) return null
    // [T-context-window-live-read] Live window (entry re-resolved + group
    // contextLimitTokens folded in) — not the currentModel snapshot.
    val window = effectiveContextWindowTokens() ?: return null
    return ContextPressure(tokens, window, effectiveContextPolicy(window).check(tokens, window))
}

/**
 * [fix/context-exhausted-loop] Side-effect-free EXHAUSTED query for the agent
 * loop — no `appendSystemInfo`, no blocking, just the verdict. The send entry
 * needs the blocking + dialog shape ([checkContextBeforeSend]); the loop
 * cannot stash a draft, so it only needs to know whether a retry is provably
 * futile. Shares [contextPressure] with the entry so the two agree by
 * construction.
 */
internal fun ChatViewModel.isContextExhausted(): Boolean =
    contextPressure()?.result == ContextPolicy.CheckResult.EXHAUSTED

/**
 * Consult [ContextPolicy] before sending. Returns true to proceed.
 *
 * [T-context-limit-enforce] Behaviour:
 *   - Below the compact line → OK, proceed.
 *   - At/between compact and hard ceiling → NEEDS_COMPACT, warn via
 *     [appendSystemInfo] but still proceed (advisory — the user may keep
 *     going until the hard stop, choosing to /compact when ready).
 *   - At/past the hard window ceiling → EXHAUSTED, warn AND block the
 *     send (`false`). This is what makes the group's `contextLimitTokens`
 *     a genuine hard cap: the request never goes out with more context
 *     than the limit. Small-window tiers also stop earlier at their
 *     `exhaustedOnly` line.
 * The user resolves EXHAUSTED via explicit `/compact` or a new chat.
 */
internal fun ChatViewModel.checkContextBeforeSend(): Boolean {
    val pressure = contextPressure() ?: return true
    return when (pressure.result) {
        ContextPolicy.CheckResult.OK -> true
        ContextPolicy.CheckResult.NEEDS_COMPACT -> {
            appendSystemInfo(
                text = context.getString(R.string.sysmsg_context_full_hint, pressure.tokens, pressure.window),
                iconKind = "compact",
            )
            true
        }
        ContextPolicy.CheckResult.EXHAUSTED -> {
            // [T-context-exhausted-dialog] iOS parity: don't inline a
            // "Send blocked" notice here — sendMessage stashes the pending
            // content and shows the New Session / Clear Chat / Cancel
            // dialog instead (see sendMessage). Returning false stops the
            // send; the dialog drives the next action.
            false
        }
    }
}

// ─────────────────────────────────────────────────────────────────
// [T5-auto-compact] Automatic compaction (OmniBot
// AgentConversationContextCompactor parity).
//
// Triggering happens synchronously in sendMessage BEFORE `_isStreaming`
// flips true (compactAll aborts on the in-stream guard); awaiting happens
// inside the send coroutine so the outgoing request sees
// summary + recent tail + the new user message.
// ─────────────────────────────────────────────────────────────────

/**
 * Synchronous decision + fire-and-forget trigger. Must be called from the
 * send path while `_isStreaming` is still false, otherwise compactAll's
 * in-stream guard aborts. Decision is pure logic in [ContextCompactor];
 * this function only enriches it with live state (marker anchor for the
 * tail estimate) and runs the existing compact pipeline.
 */
internal fun ChatViewModel.maybeTriggerAutoCompact() {
    if (!AgentRuntimeLimitsPrefs.autoContextOffloadEnabled()) offloadUnderDelivered = false
    if (!AgentRuntimeLimitsPrefs.autoCompactEnabled()) {
        offloadUnderDelivered = false
        return
    }
    val tokens = _lastTurnContextTokens.value
    // [fix/send-prompt-bloat] Cheap O(1) gates BEFORE the O(history) tail
    // walk. This function runs synchronously on the main thread for every
    // send; `estimateTailTokens` walks the WHOLE agentHistory (summing
    // every contentPart, incl. ToolUse.input.toString()) so it must only
    // run when a compact is genuinely on the table. All the short-circuits
    // below resolve to the same non-AUTO_COMPACT outcome decide() would
    // return — they just avoid paying the O(N) walk on the common OK path.
    if (_isCompacting.value) return // == Decision.COMPACT_IN_FLIGHT
    val window = effectiveContextWindowTokens() ?: return
    if (tokens <= 0 || window <= 0) return // == Decision.OK (no estimate/window)
    val policy = effectiveContextPolicy(window)
    // EXHAUSTED is already handled by checkContextBeforeSend (send blocked);
    // OK means no pressure. Both are non-AUTO_COMPACT. Only NEEDS_COMPACT
    // can possibly trigger an auto-compact, so only that path walks tail.
    // [fix/compact-pregate-exhausted-1016] This send-entry gate deliberately
    // does NOT adopt [ContextCompactor.loopGateOpens]: at send time EXHAUSTED
    // means the send was already blocked and the context-full dialog owns the
    // recovery (new session / explicit /compact). The once-only RESCUE is an
    // agent-loop affordance (a run mid-task), not a send-entry one.
    if (policy.check(tokens, window) != ContextPolicy.CheckResult.NEEDS_COMPACT) return
    val anchorId = _cachedLatestMarker?.lastCompactedMessageId
    val tail = ContextCompactor.estimateTailTokens(agentHistory, anchorId)
    val decision = ContextCompactor.decide(
        estimatedTokens = tokens,
        contextWindow = window,
        policy = policy,
        tailTokens = tail,
        isCompacting = false, // already gated above
        lastAutoCompactAtMs = lastAutoCompactAtMs,
        // [feat/chat-tuning-panel-b] User-tunable (defaults: 8000 tokens / 5 min).
        minTailTokens = AgentRuntimeLimitsPrefs.autoCompactMinTailTokens().toLong(),
        minIntervalMs = AgentRuntimeLimitsPrefs.autoCompactMinIntervalMin() * 60_000L,
    )
    if (decision != ContextCompactor.Decision.AUTO_COMPACT) {
        // Log at debug-relevant level only when we were actually close —
        // keeps the common OK path from spamming the log.
        if (tokens > 0) {
            AppLogger.info(ChatViewModel.TAG, "[AutoCompact] skipped: $decision tokens=$tokens window=$window tail=$tail compactLine=${policy.compactThreshold}")
        }
        return
    }
    // [fix/silent-auto-compact] No "context is getting full" notice either.
    // It announced an internal event the user cannot act on (the compact
    // fires on its own) and landed mid-answer during long runs. The log line
    // below keeps the diagnostic trace.
    AppLogger.info(
        ChatViewModel.TAG,
        "[AutoCompact] triggering (tokens=$tokens window=$window tail=$tail " +
            "compactLine=${policy.compactThreshold} offloadLine=${policy.offloadThreshold} " +
            "reserve=${contextGrowthTracker.reserveTokens(window)} growth=${contextGrowthTracker.perTurnEstimate}/turn)",
    )
    // [fix/silent-auto-compact] Silent: an auto-compact is agent-side
    // context management, not a user-facing event. No divider card, no
    // graying — the transcript must look untouched.
    compactAll(silent = true) // fire-and-forget; internally launches on Dispatchers.IO
}

/**
 * [T-auto-compact-in-loop] Turn-boundary automatic summarization for the
 * agent loop. Called from runAgentLoop BEFORE the hard
 * [trimContextHistoryWindow] fallback, while `_isStreaming` is still true but
 * the previous turn's collect has completed (no pending delta).
 *
 * Differences from [maybeTriggerAutoCompact] (the sendMessage path):
 *   - Uses the engine's live `lastContextTokens` param (loopState) instead of
 *     the VM's `_lastTurnContextTokens` snapshot.
 *   - Triggers `compactAll(allowInStream = true)` so the in-stream guard
 *     doesn't abort it at a turn boundary.
 *   - AWAITS completion (bounded) so the next provider call sees the summary,
 *     not a half-compacted history. Returns true iff the compact **actually
 *     folded something** (anchor or summary changed) — false means nothing
 *     shrank, so the caller must keep its fallback hard trim enabled this
 *     turn. See the return-site comment.
 */
/**
 * [T-ctx-offload-escalation] Reads and clears the one-shot "this turn's offload
 * could not deliver" flag set by [offloadContextIfNeeded]. Consume-on-read is
 * what keeps it single-turn — a flag can only ever escalate the compact attempt
 * that immediately follows the offload pass that raised it.
 */
private fun ChatViewModel.consumeOffloadUnderDelivery(): Boolean {
    val flagged = offloadUnderDelivered
    offloadUnderDelivered = false
    return flagged
}

internal suspend fun ChatViewModel.maybeAutoCompactInLoop(
    contextWindow: Int,
    lastContextTokens: Int,
): Boolean {
    if (!AgentRuntimeLimitsPrefs.autoContextOffloadEnabled()) offloadUnderDelivered = false
    if (!AgentRuntimeLimitsPrefs.autoCompactEnabled()) {
        offloadUnderDelivered = false
        return false
    }
    if (_isCompacting.value) return false
    if (contextWindow <= 0 || lastContextTokens <= 0) return false
    val policy = effectiveContextPolicy(contextWindow)
    // Only fire while the pressure verdict gives decide() something to act on,
    // i.e. BEFORE the hard ceiling forces trimContextHistoryWindow to drop
    // turns verbatim.
    // [fix/compact-pregate-exhausted-1016] This gate used to open ONLY on
    // NEEDS_COMPACT (plus the escalation exception). Because ContextPolicy
    // answers EXHAUSTED the moment tokens >= window (rule 1) and only answers
    // NEEDS_COMPACT while tokens < window (rule 2), the ceiling — the single
    // state that [ContextCompactor.decide] adjudicates into RESCUE / EXHAUSTED
    // — could never reach decide() here unless this very turn's offload pass
    // had raised the one-shot under-delivery flag. The once-per-user-action
    // rescue ([fix/compact-exhausted-rescue-1005]) was therefore squeezed
    // behind that one narrow door and the EXHAUSTED branch below (the skip
    // line that reports the rescue gate state) was dead in this caller, so
    // an over-ceiling context fell straight through to the verbatim hard
    // trim. The gate now opens on EXHAUSTED too; decide() stays the single
    // adjudicator (it re-reads policy.check and still applies the debounce +
    // tail gates), so widening cannot force a compaction decide() would
    // refuse.
    val verdict = policy.check(lastContextTokens, contextWindow)
    val inCompactBand = verdict == ContextPolicy.CheckResult.NEEDS_COMPACT
    // [T-ctx-offload-escalation] This turn's offload pass may have proved it can
    // no longer shrink the context (candidate pool exhausted). Sitting in the
    // dead band between the offload line and the compact line only lets the
    // context climb, so escalate now rather than waiting for the compact line.
    val escalatedFromOffload = consumeOffloadUnderDelivery()
    if (!ContextCompactor.loopGateOpens(verdict, escalatedFromOffload)) {
        return false
    }
    val anchorId = _cachedLatestMarker?.lastCompactedMessageId
    val tail = ContextCompactor.estimateTailTokens(agentHistory, anchorId)
    val decision = ContextCompactor.decide(
        estimatedTokens = lastContextTokens,
        contextWindow = contextWindow,
        policy = policy,
        tailTokens = tail,
        isCompacting = false,
        lastAutoCompactAtMs = lastAutoCompactAtMs,
        // [feat/chat-tuning-panel-b] User-tunable (defaults: 8000 tokens / 5 min).
        minTailTokens = AgentRuntimeLimitsPrefs.autoCompactMinTailTokens().toLong(),
        minIntervalMs = AgentRuntimeLimitsPrefs.autoCompactMinIntervalMin() * 60_000L,
        escalatedFromOffload = escalatedFromOffload && !inCompactBand,
        // [fix/compact-exhausted-rescue-1005] Once-only EXHAUSTED rescue gate:
        // open while no rescue has been attempted this user-action cycle.
        rescueAttempted = rescueAttemptedForCompact,
    )
    if (decision == ContextCompactor.Decision.EXHAUSTED) {
        // [fix/compact-exhausted-rescue-1005] 停摆兜底：本周期已救援过（decide 里
        // EXHAUSTED 早退于防抖/尾门，能落到这里的 EXHAUSTED 必然门已关）——保持
        // 旧行为不重试，skip 行追加 rescue= 段保持单行可 grep。
        AppLogger.info(
            ChatViewModel.TAG,
            "[AutoCompactLoop] skipped: $decision tokens=$lastContextTokens window=$contextWindow tail=$tail " +
                "compactLine=${policy.compactThreshold} rescue=blocked",
        )
        return false
    }
    if (decision != ContextCompactor.Decision.AUTO_COMPACT &&
        decision != ContextCompactor.Decision.RESCUE
    ) {
        AppLogger.info(
            ChatViewModel.TAG,
            "[AutoCompactLoop] skipped: $decision tokens=$lastContextTokens window=$contextWindow tail=$tail " +
                "compactLine=${policy.compactThreshold}",
        )
        return false
    }
    if (decision == ContextCompactor.Decision.RESCUE) {
        // [fix/compact-exhausted-rescue-1005] 一次性救援：立刻关门——本周期内
        // （直到下个用户动作）不再有第二次，成败都由下方 folded 判定落日志。
        rescueAttemptedForCompact = true
        AppLogger.info(
            ChatViewModel.TAG,
            "[AutoCompactLoop] rescue compact at the hard ceiling: EXHAUSTED once-only attempt " +
                "tokens=$lastContextTokens window=$contextWindow tail=$tail " +
                "compactLine=${policy.compactThreshold} rescue=attempted",
        )
    }
    if (!inCompactBand && decision == ContextCompactor.Decision.AUTO_COMPACT) {
        AppLogger.info(
            ChatViewModel.TAG,
            "[AutoCompactLoop] escalated below the compact line: this turn's offload under-delivered " +
                "tokens=$lastContextTokens window=$contextWindow compactLine=${policy.compactThreshold}",
        )
    }
    // [fix/silent-auto-compact] No "context is getting full" notice on this
    // path either — see maybeTriggerAutoCompact for the rationale. The
    // commit that introduced the silent contract removed it from the SEND
    // path only, which left the in-loop path — the one that fires mid-answer
    // during long agent runs, i.e. the exact case the change is about —
    // still posting it. Worse, on the abort branches of compactAll
    // (already-compacted / empty range) `neutralizeCompactArtifacts` never
    // runs, so the notice could not be swept up afterwards even in principle:
    // `appendSystemInfo` only queues the block into the 200 ms coalesce
    // buffer, so it is not in `_messages` when the silent pass reads it. The
    // log line below keeps the diagnostic trace.
    AppLogger.info(
        ChatViewModel.TAG,
        "[AutoCompactLoop] triggering (tokens=$lastContextTokens window=$contextWindow tail=$tail " +
            "compactLine=${policy.compactThreshold} offloadLine=${policy.offloadThreshold} " +
            "reserve=${contextGrowthTracker.reserveTokens(contextWindow)} growth=${contextGrowthTracker.perTurnEstimate}/turn)",
    )
    val markerBefore = _cachedLatestMarker?.lastCompactedMessageId
    val summaryBefore = _compactSummary.value
    // [fix/silent-auto-compact] Silent — see maybeTriggerAutoCompact. The
    // in-loop path is the one that fires mid-answer during long agent runs,
    // which is exactly where a divider card was most disruptive (it landed at
    // the transcript tail and the running answer kept growing above it).
    compactAll(allowInStream = true, silent = true) // fire-and-forget; internally launches on IO
    // Await completion so the next provider call assembles summary + tail.
    awaitAutoCompactIfNeeded()
    // [fix/compact-anchor-resolution] Report whether the compact ACTUALLY
    // folded something, not whether we merely asked for one. The caller
    // (AgentLoopEngine) skips the hard trim whenever this returns true, on the
    // theory that the just-written marker will project summary+tail on the
    // next request. That theory only holds if the compact folded a range —
    // when it early-returns ("already compacted" with a stuck anchor, no
    // persisted anchor, empty range, budget exhausted) the history is
    // untouched, lastContextTokens stays stale, and skipping the trim makes
    // the context grow on every turn with no fallback left.
    //
    // [LOOP-1030 R3] Folding is not the same as shrinking. The old signal
    // ("marker changed ‖ summary changed") counted a compact that folded ONE
    // message (median 174 tokens) as a success — 13 of 42 compacts on 10-29
    // were exactly that — so the hard trim was disabled for a turn in which
    // the history kept growing and the request gained a ~1190-char summary on
    // top: net longer. The measurable that was already available and never
    // compared is the projected request size (summary + tail after the
    // anchor, i.e. exactly what [effectiveAgentHistory] feeds the provider).
    // A compact now only unlocks the trim-skip when it shrank that projection
    // by at least [CompactEffect.MIN_GAIN_TOKENS]; anything less keeps the
    // ceiling fallback alive and is logged with both readings so the next
    // audit can see the actual gain instead of a boolean.
    val markerAfter = _cachedLatestMarker?.lastCompactedMessageId
    val summaryAfter = _compactSummary.value
    val compacted = markerAfter != markerBefore || summaryAfter != summaryBefore
    val beforeProjected =
        if (compacted) CompactEffect.projectedTokens(agentHistory, summaryBefore, markerBefore) else 0L
    val afterProjected =
        if (compacted) CompactEffect.projectedTokens(agentHistory, summaryAfter, markerAfter) else 0L
    val compactEffect = CompactEffect.verdict(compacted, beforeProjected, afterProjected)
    val folded = compactEffect == CompactEffect.Verdict.FOLDED_AND_SHRANK
    if (!folded) {
        if (compactEffect == CompactEffect.Verdict.FOLDED_NO_GAIN) {
            AppLogger.warning(
                ChatViewModel.TAG,
                "[AutoCompactLoop] compact folded but the context did not shrink " +
                    "(before=${beforeProjected}tok after=${afterProjected}tok " +
                    "gain=${beforeProjected - afterProjected}tok min=${CompactEffect.MIN_GAIN_TOKENS}tok " +
                    "anchor=${markerBefore?.take(8) ?: "nil"}->${markerAfter?.take(8) ?: "nil"} " +
                    "summaryChars=${summaryBefore?.length ?: 0}->${summaryAfter?.length ?: 0} " +
                    "historySize=${agentHistory.size}) — keeping the hard trim enabled this turn",
            )
        } else {
            AppLogger.warning(
                ChatViewModel.TAG,
                "[AutoCompactLoop] compact attempted but folded nothing " +
                    "(anchor=${markerBefore?.take(8) ?: "nil"} summaryChars=${summaryBefore?.length ?: 0} " +
                    "historySize=${agentHistory.size}) — keeping the hard trim enabled this turn",
            )
        }
        // [fix/compact-exhausted-rescue-1005] (C3) A rescue that folded nothing is
        // the load-bearing observable: it failed, yet the gate stays CLOSED (rescue
        // is once-only per user-action cycle, failure does not re-arm it) — the
        // transcript above the ceiling never shrank, so retrying would just storm
        // provider calls. Single-line rescue= suffix keeps grep-ability; the
        // plain-AUTO_COMPACT case still logs the bare warning, byte-identical.
        if (decision == ContextCompactor.Decision.RESCUE) {
            // [LOOP-1030 R3] A rescue that folded a range but did not shrink the
            // projection is a different failure than "folded nothing": it spent a
            // provider round-trip and still left the transcript above the ceiling,
            // so the gate stays closed for the same reason — retrying would storm.
            val outcome =
                if (compactEffect == CompactEffect.Verdict.FOLDED_NO_GAIN) "did not shrink the context"
                else "folded nothing"
            AppLogger.warning(
                ChatViewModel.TAG,
                "[AutoCompactLoop] rescue compact $outcome — gate stays closed until next user action; rescue=failed",
            )
        }
    } else if (decision == ContextCompactor.Decision.RESCUE) {
        AppLogger.info(
            ChatViewModel.TAG,
            "[AutoCompactLoop] rescue compact folded; the storm gate stays closed until the next user action; rescue=succeeded",
        )
    } else {
        // [LOOP-1030 R3] Positive reading with numbers: the previous signal was a
        // boolean, so an audit could not tell a 4000-token fold from a 180-token one.
        AppLogger.info(
            ChatViewModel.TAG,
            "[AutoCompactLoop] compact shrank the context " +
                "(before=${beforeProjected}tok after=${afterProjected}tok " +
                "gain=${beforeProjected - afterProjected}tok historySize=${agentHistory.size})",
        )
    }
    return folded
}

/**
 * Called at the top of the send coroutine: if [maybeTriggerAutoCompact]
 * fired (or a compact is otherwise in flight), wait for it to finish so
 * the persisted user message is appended AFTER the compacted range and
 * the request the agent loop assembles is summary + tail + new message.
 * Bounded by [ContextCompactor.AUTO_COMPACT_MAX_WAIT_MS] — on timeout we
 * return an unfinished result; final request preparation decides whether the
 * current projection can run safely or needs a recoverable waiting pause.
 */
internal suspend fun ChatViewModel.awaitAutoCompactIfNeeded(): Boolean {
    if (!_isCompacting.value) return true
    val deadline = System.currentTimeMillis() + ContextCompactor.AUTO_COMPACT_MAX_WAIT_MS
    while (_isCompacting.value) {
        if (System.currentTimeMillis() > deadline) {
            AppLogger.warning(ChatViewModel.TAG, "[AutoCompact] timed out waiting for compact ($deadline); request must be checked against the current projection")
            return false
        }
        delay(ContextCompactor.AUTO_COMPACT_POLL_MS)
    }
    AppLogger.info(ChatViewModel.TAG, "[AutoCompact] compact finished; preparing current request")
    return true
}
