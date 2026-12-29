package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.LLMMessage

/**
 * [deep-audit-1017 ISSUE-03] Per-turn visible-content predicate for the
 * `toolCalls.isEmpty()` tail of `runAgentLoop`.
 *
 * The tail used to ask this question of the RUN-scoped accumulators
 * (`loopState.accumulatedText` / `loopState.allToolBlocks`): both are
 * append-only for the whole run (cleared only by the queued-prompt interrupt
 * checkpoint), so once ANY earlier turn streamed text or dispatched a tool
 * they stayed non-empty forever and `if (!hasVisibleContent && finishedCleanly)`
 * could never fire again. That made the empty-turn recovery — including
 * `EmptyTurnRecovery.Plan.NudgeExistingPart(isToolResult = true)`, the arm the
 * reminder exists for ("model stalled after a tool result") — unreachable from
 * the engine: the run silently stopped on an empty reply with no nudge, no
 * retry, no hint.
 *
 * The question is per turn, so the inputs are per turn: `turnText` is this
 * turn's text (the seam-trimmed message body) and `turnBlocks` is this turn's
 * block slice (`allToolBlocks.drop(turnStartBlockIndex)`). Mirrors iOS
 * AIChatViewModel.swift, which asks the question of the current turn.
 *
 * Top-level + pure so the decision is directly unit-testable
 * (`TurnVisibleContentTest`), as is [RequestBudgetRecompute].
 */
internal object TurnVisibleContent {

    /** This turn showed the user something: streamed text or a rendered block. */
    fun hasVisibleContent(turnText: String, turnBlocks: List<AssistantBlock>): Boolean =
        turnText.isNotBlank() ||
            turnBlocks.any { it.kind == "tool_use" || (it.kind == "text" && it.content.isNotBlank()) }

    /**
     * [T-truncated-stream-retry] A truncated turn (EOF without a
     * `finish_reason`) is NOT a clean finish even when the stop reason is null
     * or "stop" — the EOF retry branch owns it, so the empty-turn path must not
     * swallow it with an error hint. Same for any non-terminal finish reason.
     */
    fun finishedCleanly(turnFinishReason: String?, turnTruncated: Boolean): Boolean =
        (turnFinishReason == null ||
            turnFinishReason == "stop" || turnFinishReason == "end_turn") &&
            !turnTruncated

    /** The empty-turn trigger: nothing visible this turn AND a clean finish. */
    fun isEmptyTurn(
        turnText: String,
        turnBlocks: List<AssistantBlock>,
        turnFinishReason: String?,
        turnTruncated: Boolean,
    ): Boolean = !hasVisibleContent(turnText, turnBlocks) &&
        finishedCleanly(turnFinishReason, turnTruncated)
}

/**
 * [FIX-R4-Q F-08] Keeps the in-memory transcript in step with the single DB row
 * a continuation run produces.
 *
 * A length-wall / EOF-stub continuation does not open a new bubble: the branches
 * that decide to continue `continue` back into the same turn loop, keep streaming
 * into `loopState.assistantId`, and the terminal persist writes ONE `assistant`
 * row covering every segment (the run-scoped `unpersistedBlockStart` slice). The
 * history, on the other hand, got one ASSISTANT entry per segment — plus the
 * transient "<system-reminder>…continue where you left off" USER turn the branch
 * injected, which then stayed in the transcript forever. Three segments meant
 * three assistant turns (only the last one carrying the row's dbMessageId) and
 * two leftover reminder turns, while the user saw one bubble.
 *
 * [mergeIntoPreviousAssistant] folds the segment into the previous assistant
 * entry and drops those reminders, so the request sent to the next provider is
 * "one assistant message per answer" — the same shape the DB and the UI have.
 *
 * Pure (no host/ViewModel access) so the fold is JVM-testable; the caller decides
 * whether to append or to fold.
 */
internal object ContinuationHistoryMerge {

    /** Marker unique to [lengthWallReminder] (vs the EOF-stub sibling). */
    internal const val LENGTH_WALL_REMINDER_MARKER = "cut off mid-sentence"

    private val CONTINUATION_REMINDER_MARKERS = listOf(
        EofStubReminderStackGuard.REMINDER_MARKER,
        LENGTH_WALL_REMINDER_MARKER,
    )

    /**
     * True when [message] is one of the synthetic continuation reminders — a
     * USER turn whose single Text part carries the EOF-stub or length-wall
     * payload. Anything else (tool_result, user text, statement tails) is NOT
     * a continuation anchor and must stop the peel.
     */
    fun isContinuationReminder(message: LLMMessage?): Boolean {
        if (message == null || message.role != LLMMessage.Role.USER) return false
        if (message.contentParts.size != 1) return false
        val text = (message.contentParts.first() as? AgentContentPart.Text)?.text ?: return false
        return CONTINUATION_REMINDER_MARKERS.any { text.contains(it) }
    }

    /**
     * [R5-C2] The OTHER half of the stacking guard for the error-shaped
     * continuation branch: that branch can equally follow a length-wall
     * segment, and [EofStubReminderStackGuard] deliberately does not
     * cross-match its family (a "cut off mid-sentence" reminder is not an
     * "cut off by a network error" one — `EofStubStackingGuardTest` pins that
     * separation). The injection site therefore ORs the two family predicates:
     * one source per family, no composed predicate that would become a third
     * copy to drift.
     *
     * The length-wall reminder's shape: a USER turn with one Text part carrying
     * [LENGTH_WALL_REMINDER_MARKER]. Shape-only, mirroring the EOF predicate.
     */
    fun isLengthWallReminder(message: LLMMessage?): Boolean {
        if (message == null || message.role != LLMMessage.Role.USER) return false
        if (message.contentParts.size != 1) return false
        val text = (message.contentParts.first() as? AgentContentPart.Text)?.text ?: return false
        return text.contains(LENGTH_WALL_REMINDER_MARKER)
    }

    /**
     * [fix/r3-chat-1119 F-12] Does [incoming] carry anything the fold exists
     * for — visible text or a rendered block?
     *
     * The old guard tested "carries NOTHING at all" (`content.isEmpty() &&
     * contentParts.isEmpty()`). A continuation turn that streamed only
     * whitespace — a length-wall or EOF-stub retry that answered with a blank
     * — passed it, was folded into the previous assistant entry, and the
     * empty-turn recovery then dropped THAT entry by index
     * (`agentHistory.removeAt(size - 1)`): every character the user had already
     * received was deleted and the model rewrote the answer from scratch,
     * doubling it against the copy still on screen.
     *
     * "Nothing visible" is deliberately the same predicate the empty-turn
     * detector uses ([TurnVisibleContent.hasVisibleContent]), so the fold and
     * the recovery can never disagree about what an empty turn is.
     */
    fun hasContinuationContent(incoming: LLMMessage): Boolean {
        if (incoming.content.isNotBlank()) return true
        return incoming.contentParts.any { part ->
            when (part) {
                is AgentContentPart.Text -> part.text.isNotBlank()
                is AgentContentPart.ToolUse -> true
                else -> false
            }
        }
    }

    /**
     * Fold [incoming] (the assistant turn a continuation just re-entered) into
     * the previous assistant entry and drop the reminders that sat between the
     * segments. Returns false and mutates nothing when this is not a
     * continuation:
     *
     *  - [incoming] carries no VISIBLE content ([hasContinuationContent]) — an
     *    empty restarted turn must stay a separate entry:
     *    [EmptyTurnRecovery.plan] reads `history[size - 2]`, the entry behind
     *    "the assistant turn just appended", and folding the empty turn would
     *    make it nudge (and delete) the *previous* segment;
     *  - the entry behind the reminders is not an ASSISTANT, or is already
     *    persisted (`dbMessageId != null`) — folding into a persisted row would
     *    re-create the memory/DB mismatch in the other direction.
     */
    fun mergeIntoPreviousAssistant(history: MutableList<LLMMessage>, incoming: LLMMessage): Boolean {
        if (incoming.role != LLMMessage.Role.ASSISTANT) return false
        if (!hasContinuationContent(incoming)) return false

        val reminderIdx = mutableListOf<Int>()
        var idx = history.lastIndex
        while (idx >= 0 && isContinuationReminder(history[idx])) {
            reminderIdx.add(idx)
            idx--
        }
        if (idx < 0) return false
        val prev = history[idx]
        if (prev.role != LLMMessage.Role.ASSISTANT) return false
        if (prev.dbMessageId != null) return false

        history[idx] = prev.copy(
            content = prev.content + incoming.content,
            contentParts = mergeParts(prev.contentParts, incoming.contentParts),
            reasoningContent = when {
                prev.reasoningContent == null -> incoming.reasoningContent
                incoming.reasoningContent == null -> prev.reasoningContent
                else -> prev.reasoningContent + incoming.reasoningContent
            },
            anthropicReplay = null,
        )
        // Indices above were collected tail-first and all sit above `idx`.
        reminderIdx.forEach { history.removeAt(it) }
        return true
    }

    /** Adjacent Text parts collapse into one, so the folded entry does not grow
     *  a part boundary in the middle of a sentence. */
    private fun mergeParts(
        prev: List<AgentContentPart>,
        next: List<AgentContentPart>,
    ): List<AgentContentPart> {
        if (prev.isEmpty()) return next
        if (next.isEmpty()) return prev
        val lastPrev = prev.last()
        val firstNext = next.first()
        return if (lastPrev is AgentContentPart.Text && firstNext is AgentContentPart.Text) {
            prev.dropLast(1) + AgentContentPart.Text(lastPrev.text + firstNext.text) + next.drop(1)
        } else {
            prev + next
        }
    }
}

/**
 * [R5-C2] Pure decision: does the run owe the DB a turn row before the
 * post-loop finalize?
 *
 * The two finalize hand-holdings (`finalizeAtTurnLimit` / `finalizeBudgetStop`)
 * write the banner through `updateLastAssistantError` = "the session's LAST
 * assistant row". A run that exits on a turn/budget ceiling right after a
 * continuation `continue` never persisted that segment — `unpersistedBlockStart`
 * still points behind the blocks it already streamed and showed — so the old
 * shape lost the text on reload AND stamped the banner onto the previous
 * turn's row.
 *
 * The question is exactly "is there an un-persisted range", which is what the
 * two in-loop terminals already answer with the same index pair; kept pure and
 * top-level so the table can be pinned without driving the loop.
 */
internal object ContinuationFlushPolicy {

    /**
     * True when `[unpersistedBlockStart, blockCount)` is non-empty. Every value
     * outside `0 until blockCount` is NO flush: `start == count` is the
     * already-durable case, and a start beyond the list (or a negative one)
     * would slice nothing, so writing a row for it would fabricate an empty
     * assistant message.
     */
    fun mustFlushBeforeFinalize(unpersistedBlockStart: Int, blockCount: Int): Boolean =
        unpersistedBlockStart in 0 until blockCount
}
