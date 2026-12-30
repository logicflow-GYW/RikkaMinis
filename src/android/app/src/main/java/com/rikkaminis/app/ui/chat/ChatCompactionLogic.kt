package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.CompactMarkerEntity
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.LLMMessage

/**
 * Pure compaction-domain helpers extracted from [ChatViewModel.compactAll].
 *
 * These are deliberately side-effect-free and state-free: they take the
 * agent history (plus the caller's explicit inputs) and return an index.
 * This makes them trivially JVM-testable, and is the first step of the
 * FE-4 ChatViewModel split (route A: pull out pure logic before any
 * state-access interface is designed).
 *
 * Extracted verbatim from ChatViewModel.compactAll (fcf9470) — behavior is
 * byte-for-byte identical to the inline logic it replaces.
 */

/**
 * [fix/compact-cancel-on-stop-1002] Queue-drain deference predicate for
 * [ChatViewModel.resumeQueueAfterCancel]: defer ONLY while a compact is
 * genuinely in flight, proceed once it is gone.
 *
 * Before the compact had a cancel entry, "compacting" implied a live compact
 * whose success tail would re-kick the drain, so deferring on the
 * `_isCompacting` flag alone was safe. With stop able to cancel the compact,
 * the flag's reset is asynchronous (the cancelled job's finally runs on the
 * IO dispatcher) and the success kick never comes — deferring on the stale
 * flag would stall a pending queue forever (no loop is running to re-trigger
 * it). A null [compactJobActive] means the compact came from an unknown path;
 * keep the old conservative defer in that case.
 */
internal fun queueDrainShouldDeferForCompact(
    isCompacting: Boolean,
    compactJobActive: Boolean?,
): Boolean = isCompacting && compactJobActive != false

/**
 * Resolves the compact anchor index within [history].
 *
 * Mirrors iOS `AIChatViewModel+Compaction.swift` tail-walk-back logic:
 *
 *  - When [anchorIdxOverride] is supplied (compact-before path), walk back
 *    from that index to the closest entry with a non-empty [LLMMessage.dbMessageId],
 *    bounded to `[0..override]`.
 *  - Otherwise (compact-all path), walk back from the tail to the closest
 *    persisted entry, then apply the `[Compact-keep-answer-active]` rule:
 *    fall back to the last persisted USER prompt (skipping pure tool-result
 *    entries) so the just-delivered answer stays in the active region.
 *
 * @return the anchor index, or -1 when no persisted message exists.
 */
fun resolveCompactAnchorIdx(
    history: List<LLMMessage>,
    anchorIdxOverride: Int?,
): Int {
    if (history.isEmpty()) return -1
    return if (anchorIdxOverride != null) {
        // compactBefore() supplied a specific anchor — walk back from
        // there to the closest entry with a dbMessageId.
        var i = anchorIdxOverride.coerceIn(0, history.lastIndex)
        while (i >= 0 && history[i].dbMessageId.isNullOrEmpty()) i -= 1
        i
    } else {
        // compactAll() — walk back from the tail to the closest
        // persisted entry.
        var i = history.lastIndex
        while (i >= 0 && history[i].dbMessageId.isNullOrEmpty()) i -= 1
        // [Compact-keep-answer-active] keep the answer OUTSIDE the compaction
        // — fall back to the last persisted USER prompt so everything after it
        // (tool work + the final answer) stays in the active, un-grayed region.
        // Skip pure tool-result entries (role=USER but contentParts all ToolResult).
        if (i > 0) {
            while (i >= 0 && !history[i].isPersistedUserPrompt()) i -= 1
        }
        // [fix/compact-keep-instruction-active] The USER prompt we just landed
        // on may be the CURRENT turn's driving instruction (run in progress, or
        // a just-sent message with no answer yet). Anchoring ON it puts the
        // instruction inside the compacted range: the summary replaces it, the
        // model loses the instruction (the "swallowed instruction" report), and
        // the run continues on the summary alone. Walk back past the trailing
        // block of user-text prompts so the whole current turn (instruction +
        // tool work + answer) stays on the ACTIVE side of the divider. Manual
        // compact-before (anchorIdxOverride) is unaffected — an explicit anchor
        // is the user's own choice.
        //
        // [audit-0915] SCOPE — stated because the block above describes only
        // half of it. This walk-back is UNCONDITIONAL on the compact-all path:
        // it does NOT test whether a run is in flight, so it also applies to a
        // manual compact of a settled session. Two visible consequences, both
        // deliberate:
        //   1. the compacted range ends one turn earlier than before (the
        //      PREVIOUS answer is compacted along with the rest, the LAST whole
        //      turn stays active). The instruction is the thing least safe to
        //      replace with a summary, so this direction is the safer one.
        //   2. a second compact with no new turn in between resolves to the
        //      same anchor, so `effectiveStartIdx > anchorIdx` reports
        //      "already compacted" instead of re-compacting the last prompt.
        // If in-flight-only scope is ever wanted, gate this block on the run
        // state at the CALL SITE — never read `_isStreaming` from in here: this
        // helper is side-effect-free and JVM-tested.
        if (i > 0) {
            var j = i
            while (j > 0 && history[j - 1].isPersistedUserPrompt()) j -= 1
            if (j > 0) {
                var k = j - 1
                while (k >= 0 && history[k].dbMessageId.isNullOrEmpty()) k -= 1
                i = k // may end at -1 when nothing persisted precedes → caller aborts
            } else {
                // [audit-0916] The walk reached the very start: every entry
                // before the tail is a persisted user-text prompt with no
                // assistant reply in between. A role bridge does not persist,
                // so a reload that collapses bridges produces exactly this
                // shape — and the tail prompt may be the CURRENT instruction,
                // still unanswered. Nothing settled exists to anchor on, and
                // anchoring on the tail would swallow the instruction (the
                // failure this walk-back exists to prevent). Abort, mirroring
                // the sole-prompt branch below.
                return -1
            }
        } else if (i == 0 &&
            history[0].role == LLMMessage.Role.USER &&
            // [fix/da1018-compact-pin] Was the bare `contentParts.any { it !is
            // ToolResult }`, which is vacuously FALSE on an empty
            // `contentParts` — so the most common shape (a plain-text prompt,
            // content set, no structured parts) failed this guard and the sole
            // instruction could be compacted away. [isToolResultOnly] carries
            // the emptiness guard (non-empty AND all ToolResult), so its
            // negation is the single truth source for "not a tool-result
            // carrier".
            !history[0].isToolResultOnly() &&
            history.drop(1).none { it.role == LLMMessage.Role.ASSISTANT }
        ) {
            // Sole unanswered user prompt and nothing anchored before it —
            // compacting [0..0] would swallow the only instruction. Abort.
            return -1
        }
        i
    }
}

/**
 * True when [this] carries at least one content part and every part is a
 * tool result — i.e. the message is a tool-result carrier, not a prompt.
 *
 * Note the explicit `isNotEmpty()`: Kotlin's `all {}` is **vacuously true**
 * on an empty list, so the un-guarded form misclassifies every plain-text
 * user message (`content` set, `contentParts` empty) as a tool-result
 * carrier. See [isPersistedUserPrompt].
 *
 * [fix/da1018-compact-pin] This predicate is the single truth source for
 * "is this a tool-result carrier" and now also backs the two sites that had
 * hand-rolled the same test inline in the *opposite* polarity:
 * [resolveCompactAnchorIdx]'s sole-prompt guard (`any { it !is ToolResult }`,
 * vacuously FALSE on empty) and [injectSummaryIntoPostAnchor]'s injection
 * target (`!all { it is ToolResult }`, also FALSE on empty). Both are now
 * `!isToolResultOnly()`, so the empty-`contentParts` case resolves the same
 * way everywhere in the compaction domain.
 */
internal fun LLMMessage.isToolResultOnly(): Boolean =
    contentParts.isNotEmpty() && contentParts.all { it is AgentContentPart.ToolResult }

/**
 * True when [this] is a persisted USER turn a compaction may anchor on: a
 * real user prompt (not a tool-result carrier) with a DB row behind it.
 *
 * [fix/compact-anchor-resolution] The anchor walk-back in
 * [resolveCompactAnchorIdx] used to test `contentParts.all { it is ToolResult }`
 * inline. On an empty `contentParts` that is vacuously true, so **every
 * plain-text user message was skipped as if it were a tool result**, and the
 * anchor walked past them onto the first entry that happens to carry a Text
 * part — or off the front of the history (-1). Two production symptoms:
 *
 *  - the compacted range collapsed to `[0..0]` (one message), so the summary
 *    was pure add-on while the history kept growing;
 *  - once the anchor pinned index 0, `resolveCompactStartIdx` returned
 *    `anchor + 1 > anchor`, so every later auto-compact took the
 *    "already compacted" early return — the log showed
 *    `compactAll() invoked` and nothing else, every turn, forever
 *    (the reported "it keeps compacting at the first message and nothing
 *    changes"). The divider that was visible on screen anchored on
 *    message 0 for the same reason.
 *
 * One named predicate now backs both walk-back loops in
 * [resolveCompactAnchorIdx] so the two cannot drift apart again.
 */
internal fun LLMMessage.isPersistedUserPrompt(): Boolean =
    role == LLMMessage.Role.USER && !isToolResultOnly() && !dbMessageId.isNullOrEmpty()

/**
 * [compact-budget-anchor] Ratio applied to the user-tunable compact-tail
 * threshold to derive [compactBudgetTailKeepTokens].
 *
 * Why a ratio and not a constant: the budget anchor's "nothing to fold" test
 * and [com.rikkaminis.app.conversation.ContextCompactor.decide]'s "the tail
 * grew enough to be worth folding" test are two gates over the *same* region,
 * so their thresholds must be ordered. `decide` admits a compact at
 * `tail >= minTailTokens`, while the anchor returns -1 while
 * `tail <= keepTailTokens`. Whenever `keepTailTokens >= minTailTokens` there
 * is a band (`[minTailTokens, keepTailTokens]`) where the loop asks for a
 * compact on every turn and the anchor refuses every time — the compact folds
 * nothing, the caller keeps the hard trim enabled, and the context grows
 * unbounded. Measured on 2026-09-20: 61 consecutive no-op compacts across two
 * sessions, all with `tail` in [10510, 17275] and `keepTailTokens` = 20_000
 * (`[compact-budget-anchor] dead zone`).
 *
 * Keeping the ratio strictly below 1 makes the two gates disjoint, so a
 * compact that fires can always fold something, and the retained tail
 * (`0.8 × minTail`) leaves the remaining 20% of growth before the next
 * compact is admitted — the "room for the next few tool rounds" the original
 * comment intended, now an explicit invariant instead of an accident of the
 * -1 return.
 *
 * Not 1.0: at exactly 1.0 the tail left after a fold equals the admit
 * threshold, so the very next turn re-fires (verified — `keepTail == minTail`
 * thrashes on every tunable setting).
 */
internal const val COMPACT_BUDGET_TAIL_KEEP_RATIO = 0.8

/**
 * [compact-budget-anchor] Verbatim tail (estimated tokens) kept outside the
 * summary when a compact has no new complete user turn to anchor on —
 * see [resolveBudgetAnchorIdx].
 *
 * Derived from the caller's *effective* `minTailTokens` so the two gates can
 * never drift: the threshold is user-tunable (2000..32000, see
 * `AgentRuntimeLimitsPrefs.COMPACT_TAIL_TOKENS_*`), so a hard-coded keep
 * budget would silently re-open the dead zone as soon as the user raises the
 * setting above it. Invariant enforced by construction here:
 * `result < minTailTokens` for every `minTailTokens > 0`.
 *
 * ponytail: absolute fraction of minTail, not window-relative |
 * 天花板: on a small-window model (32k) a tail of `0.8 × minTail` can still
 * eat a large share of the budget and the compact buys little | 升级触发:
 * a 32k/64k-window model shows auto-compact firing repeatedly with no
 * context drop.
 */
internal fun compactBudgetTailKeepTokens(minTailTokens: Long): Long =
    if (minTailTokens <= 0L) 0L
    // floor(ratio × minTail) < minTail for every minTail >= 1 (0.8·n < n), so
    // the invariant holds by construction — do NOT clamp the result up to 1,
    // which would make keep == minTail at a threshold of 1 and re-open the
    // dead zone. A threshold that small is unreachable in practice (the
    // tunable floor is 2000) but the invariant is total here on purpose.
    else (minTailTokens * COMPACT_BUDGET_TAIL_KEEP_RATIO).toLong()

/**
 * [compact-budget-anchor] Budget for the verbatim pre-anchor slice in
 * [com.rikkaminis.app.ui.chat.effectiveAgentHistory] — see
 * [clampSliceStartByBudget].
 *
 * The slice exists as a warm-up (recent turns the model can read verbatim),
 * so it is deliberately smaller than the compact tail budget: it is re-sent
 * on top of the summary on every request, and anything expensive in it
 * defeats the point of compacting. Sized to comfortably hold the intended
 * 3 user-text turns of ordinary chat (which never reach this cap) while
 * cutting off a tool-heavy stretch.
 */
internal const val PRE_ANCHOR_MAX_TOKENS = 12_000L

/**
 * Budget-based anchor for the compact-all path.
 *
 * [resolveCompactAnchorIdx] anchors on a *turn* boundary — the last message
 * that still belongs to a complete, persisted user turn. That is right for a
 * chat, but a long agent run is **one** user turn: hundreds of tool rounds
 * under a single prompt. There the turn boundary is always message 0,
 * [resolveCompactStartIdx] then returns `anchor + 1 > anchor`, and every
 * auto-compact early-returns "already compacted" while the history (and the
 * re-injected summary) keeps growing — the "it keeps compacting at the first
 * message and nothing changes" report.
 *
 * This walks back from the tail instead: keep [keepTailTokens] worth of
 * estimated tokens verbatim as the active region, and fold everything before
 * it into the summary.
 *
 * Boundary safety — two ways an anchor can produce a rejected request:
 *  - the folded range must not end on a message whose tool result sits
 *    *after* it, which would leave a lone `tool_result` in the kept region
 *    (provider: "tool must be a response to preceding tool_calls");
 *  - the marker can only anchor on an id that exists in the DB, so an
 *    entry without a persisted id is not a valid anchor.
 * Both cases step the candidate back rather than accept it.
 *
 * @param startIdx first foldable index (the previous marker's anchor + 1) —
 *   never fold earlier than this, the summary already covers it.
 * @return the fold anchor, or -1 when the budget already covers everything
 *   from [startIdx] onward (nothing to fold).
 */
internal fun resolveBudgetAnchorIdx(
    history: List<LLMMessage>,
    startIdx: Int,
    keepTailTokens: Long,
    estimate: (LLMMessage) -> Long,
): Int {
    if (startIdx < 0 || startIdx >= history.size) return -1
    // Grow the kept tail from the newest message backwards while it fits the
    // budget; `activeStart` ends up on the oldest message we keep verbatim.
    var activeStart = history.size
    var acc = 0L
    while (activeStart - 1 >= startIdx) {
        val tokens = estimate(history[activeStart - 1])
        if (acc + tokens > keepTailTokens) break
        acc += tokens
        activeStart -= 1
    }
    var cand = activeStart - 1
    // Don't fold up to a message whose tool result would stay in the kept
    // region (history[cand + 1] is that result).
    while (cand >= startIdx && cand + 1 < history.size && history[cand + 1].isToolResultOnly()) {
        cand -= 1
    }
    // The marker anchors on a persisted id only.
    while (cand >= startIdx && history[cand].dbMessageId.isNullOrEmpty()) {
        cand -= 1
    }
    return if (cand >= startIdx) cand else -1
}

/**
 * Budget clamp for the verbatim pre-anchor slice of
 * [com.rikkaminis.app.ui.chat.effectiveAgentHistory].
 *
 * [walkBackUserTurnsBounded] sizes that slice by *user turns* (N = 3, capped
 * at 100 messages). In a single-prompt tool loop there is only one user-text
 * turn, so the walk-back runs to the start of the history and the slice
 * becomes the entire compacted region — the summary saves nothing, because
 * everything it summarises is re-sent verbatim right in front of it.
 *
 * Trims the slice start forward until the estimated sum fits [maxTokens],
 * keeping the newest messages, and never leaves the slice opening on a lone
 * `tool_result` (its paired `tool_use` would fall outside the slice).
 *
 * @return the new slice start, always >= [startIdx]; may exceed [anchorIdx]
 *   when nothing fits, which the caller already treats as an empty
 *   pre-anchor region.
 */
internal fun clampSliceStartByBudget(
    history: List<LLMMessage>,
    startIdx: Int,
    anchorIdx: Int,
    maxTokens: Long,
    estimate: (LLMMessage) -> Long,
): Int {
    if (startIdx > anchorIdx) return startIdx
    var s = anchorIdx + 1
    var acc = 0L
    while (s - 1 >= startIdx) {
        val tokens = estimate(history[s - 1])
        if (acc + tokens > maxTokens) break
        acc += tokens
        s -= 1
    }
    while (s <= anchorIdx && history[s].isToolResultOnly()) s += 1
    return s
}

/**
 * Resolves the compact range's starting index (inclusive) from the previous
 * compact marker.
 *
 *  - `null` marker → start at 0.
 *  - v2 marker → prev anchor is [CompactMarkerEntity.lastCompactedMessageId];
 *    start at `prevIdx + 1` (anchor was inclusive).
 *  - v1 marker → prev anchor is `firstKeptMessageId ?: boundaryMessageId`;
 *    start AT `prevIdx` (right edge was exclusive).
 *  - prev anchor not present in current history → restart from top (0).
 *
 * @return the effective start index (>= 0).
 */
fun resolveCompactStartIdx(
    history: List<LLMMessage>,
    prevMarker: CompactMarkerEntity?,
): Int {
    if (prevMarker == null) return 0
    val prevAnchorOrFirstKept: String? = if (prevMarker.version >= 2) {
        prevMarker.lastCompactedMessageId?.takeIf { it.isNotEmpty() }
    } else {
        prevMarker.firstKeptMessageId?.takeIf { it.isNotEmpty() }
            ?: prevMarker.boundaryMessageId?.takeIf { it.isNotEmpty() }
    }
    val prevIdx = prevAnchorOrFirstKept?.let { id ->
        history.indexOfFirst { it.dbMessageId == id }
    } ?: -1
    return if (prevIdx < 0) 0   // prev anchor not in current history — restart from top
    else if (prevMarker.version >= 2) prevIdx + 1
    else prevIdx
}

/**
 * Builds the plain-text transcript fed to the compaction-summary model.
 *
 * Pure and side-effect-free (extracted verbatim from ChatViewModel,
 * fcf9470): each message is rendered as `role: <content>` plus one line per
 * structured content part (text / tool-use / tool-result / image), truncated
 * to bound the summarizer input.
 */
fun buildConversationTextForSummary(history: List<LLMMessage>): String = buildString {
    for (msg in history) {
        val role = msg.role.name.lowercase()
        // [fix/audit-1015-bug01b] When the message carries Text parts, those
        // parts ARE the canonical text (user messages are double-filled:
        // `content` mirrors the Text part verbatim). Emitting both meant the
        // same text reached the summarizer twice. Emit Text parts only and
        // fall back to top-level `content` when no Text part exists.
        val hasTextPart = msg.contentParts.any { it is AgentContentPart.Text }
        if (!hasTextPart) {
            val text = msg.content.take(500)
            if (text.isNotEmpty()) {
                append(role).append(": ").append(text).append('\n')
            }
        }
        for (part in msg.contentParts) {
            when (part) {
                is AgentContentPart.Text -> {
                    append(role).append(": ").append(part.text.take(500)).append('\n')
                }
                is AgentContentPart.ToolUse -> {
                    val preview = part.input.toString().take(200)
                    append(role).append(" [tool:").append(part.name).append("]: ")
                        .append(preview).append('\n')
                }
                is AgentContentPart.ToolResult -> {
                    append(role).append(" [result:").append(part.name).append("]: ")
                        .append(part.content.take(500)).append('\n')
                }
                is AgentContentPart.ImageData -> {
                    append(role).append(" [image: ").append(part.mimeType).append("]\n")
                }
            }
        }
    }
}

/**
 * [fix/audit-1015-bug01] Splices the wrapped compaction summary
 * (`<context-summary>…`) into the post-anchor messages of the v2 compact
 * slice, keeping strict role alternation (the summary is inlined into the
 * first post-anchor USER message rather than added as a standalone turn).
 *
 * Injects into BOTH `content` and `contentParts`: all four serialization
 * exits (OpenAI:2111-2130 / Anthropic:709 / Gemini:363 / Responses:2947)
 * ignore `content` whenever `contentParts` is non-empty, and user messages
 * are always double-filled — so editing `content` alone silently swallowed
 * the summary for any target that carries parts.
 *
 * Pure and side-effect-free (extracted verbatim from
 * [ChatViewModel.effectiveAgentHistory]) so the injection contract is
 * JVM-testable.
 */
internal fun injectSummaryIntoPostAnchor(
    postAnchor: List<LLMMessage>,
    summaryWrappedText: String,
): List<LLMMessage> {
    // [T-compact-slice-summary-toolresult] Skip tool_result-only messages
    // when choosing the summary injection target: tool_result messages
    // carry `content="" + ToolResult parts`, and serialization uses
    // `contentParts` (ignoring the `content` string when parts are
    // present) — injecting the summary into a tool_result message's
    // content field would be silently swallowed. Find the first USER
    // message that is NOT a tool_result-only message, and inject the
    // summary there.
    // [fix/da1018-compact-pin] Was `!it.contentParts.all { … ToolResult }`,
    // whose empty-list form is `!true == false` — a plain-text user message
    // (the ordinary instruction shape) was therefore skipped as if it were a
    // tool-result carrier, and the summary landed on a later turn or as a
    // standalone head instead of inlining into the current instruction.
    // [isToolResultOnly] is the single source for that classification.
    val firstTextUserOffset = postAnchor.indexOfFirst {
        it.role == LLMMessage.Role.USER && !it.isToolResultOnly()
    }
    return if (firstTextUserOffset >= 0) {
        val result = mutableListOf<LLMMessage>()
        if (firstTextUserOffset > 0) {
            result.addAll(postAnchor.subList(0, firstTextUserOffset))
        }
        val target = postAnchor[firstTextUserOffset]
        // Prepend `<context-summary>...` to the user content AND keep
        // contentParts in sync: prepend to the FIRST Text part only; if none
        // exists, insert a leading Text part so serialization (which reads
        // contentParts when present) still carries the summary.
        val firstTextPartIdx = target.contentParts.indexOfFirst { it is AgentContentPart.Text }
        val injectedParts: List<AgentContentPart> = if (firstTextPartIdx >= 0) {
            // A user message can carry SEVERAL Text parts — typed text +
            // per-image captions + the attached-files XML
            // (ChatViewModel:3689-3695). Serialization emits every part in
            // order, so prepending to each one duplicated the summary once
            // per part; only the first part takes it.
            target.contentParts.mapIndexed { idx, part ->
                if (idx == firstTextPartIdx && part is AgentContentPart.Text) {
                    AgentContentPart.Text(summaryWrappedText + "\n\n" + part.text)
                } else {
                    part
                }
            }
        } else {
            listOf(AgentContentPart.Text(summaryWrappedText)) + target.contentParts
        }
        result.add(
            target.copy(
                content = summaryWrappedText + "\n\n" + target.content,
                contentParts = injectedParts,
            )
        )
        if (firstTextUserOffset + 1 < postAnchor.size) {
            result.addAll(postAnchor.subList(firstTextUserOffset + 1, postAnchor.size))
        }
        result
    } else {
        // Rare: no user message after anchor (or all are tool_result-only).
        // Append everything post-anchor (typically empty) then a standalone
        // summary user turn. Safe — no later user follows it to break
        // alternation. The turn carries the summary as a Text part too —
        // content-only construction would be dropped by serialization.
        postAnchor + LLMMessage(
            role = LLMMessage.Role.USER,
            content = summaryWrappedText,
            contentParts = listOf(AgentContentPart.Text(summaryWrappedText)),
        )
    }
}

/**
 * Match provider error text against the substring set iOS
 * `isContextTooLargeError` uses (AIChatViewModel+Compaction.swift:879).
 * When true, the splitter halves the input and retries.
 */
fun isContextTooLargeError(error: Throwable): Boolean {
    return com.rikkaminis.app.data.model.isContextCapacityError(error.message ?: error.toString())
}

/** Result of [walkBackUserTurnsBounded]. */
data class WalkBackResult(
    val priorIdx: Int?,
    val userTextTurnsFound: Int,
    val messageCount: Int,
    /** "userTextTargetMet" | "messageCapWouldExceed" | "reachedStart" | "invalidAnchor" */
    val stopReason: String,
)

/**
 * Walk back from [anchorIdx] toward 0, deciding ONLY at user-message
 * boundaries whether to include the next round. Stops when:
 *  - we've collected [maxUserTextTurns] user-text turns (success), OR
 *  - including the next user round would push total messages over
 *    [maxMessages] (cap reason — don't split a user/assistant/tool round
 *    in the middle, otherwise a tool_use would be orphaned without its
 *    tool_result), OR
 *  - we hit index 0 (start of history).
 *
 * Port of iOS `walkBackUserTurnsBounded` (AIChatViewModel.swift, 8b76cd74).
 * Pure after parameterizing [agentHistory] as [history]; extracted verbatim.
 */
fun walkBackUserTurnsBounded(
    history: List<LLMMessage>,
    anchorIdx: Int,
    maxUserTextTurns: Int,
    maxMessages: Int,
): WalkBackResult {
    if (anchorIdx < 0 || anchorIdx >= history.size) {
        return WalkBackResult(null, 0, 0, "invalidAnchor")
    }
    var acceptedPriorIdx: Int? = null
    var acceptedUserTextTurns = 0
    var acceptedMessageCount = 0

    var i = anchorIdx
    while (i >= 0) {
        val msg = history[i]
        if (msg.role != LLMMessage.Role.USER) {
            i -= 1
            continue
        }
        val candidateMessageCount = anchorIdx - i + 1
        if (candidateMessageCount > maxMessages) {
            return WalkBackResult(
                priorIdx = acceptedPriorIdx,
                userTextTurnsFound = acceptedUserTextTurns,
                messageCount = acceptedMessageCount,
                stopReason = "messageCapWouldExceed",
            )
        }
        // Accept this user as the new tentative priorIdx.
        acceptedPriorIdx = i
        acceptedMessageCount = candidateMessageCount
        val hasText = msg.content.isNotBlank() ||
            msg.contentParts.any { it is AgentContentPart.Text && it.text.isNotBlank() }
        if (hasText) {
            acceptedUserTextTurns += 1
            if (acceptedUserTextTurns >= maxUserTextTurns) {
                return WalkBackResult(
                    priorIdx = acceptedPriorIdx,
                    userTextTurnsFound = acceptedUserTextTurns,
                    messageCount = acceptedMessageCount,
                    stopReason = "userTextTargetMet",
                )
            }
        }
        i -= 1
    }
    return WalkBackResult(
        priorIdx = acceptedPriorIdx,
        userTextTurnsFound = acceptedUserTextTurns,
        messageCount = acceptedMessageCount,
        stopReason = "reachedStart",
    )
}
