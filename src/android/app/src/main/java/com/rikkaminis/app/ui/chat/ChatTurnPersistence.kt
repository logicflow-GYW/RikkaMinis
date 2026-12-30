package com.rikkaminis.app.ui.chat

// [FE-5 batch 4/5] Turn persistence & stream-tail management extracted
// verbatim from ChatViewModel as extension functions: per-turn DB writes
// (persistAssistantTurn / persistToolResultMessage), the parts_json builder
// shell, turn-limit finalization, incomplete-turn rollback, and the
// rerun-stream tail shared by retry/switch/rerunFromToolBlock. Same pattern
// as ChatViewModelUiStateExt — the functions still operate on the VM's own
// repository / state-flow members, only their file location changed. No
// logic change.

import com.rikkaminis.app.agent.runtime.AgentRunEvent
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AnthropicReplay
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.LLMUsage
import com.rikkaminis.app.provider.LLMProvider
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.service.SessionConcurrencyManager
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.launch

/** Failure-only barrier for the current, not-yet-durable tool turn. */
internal class CompletedToolTurnPersistence(
    private val assistantParts: () -> List<AgentContentPart>,
    private val completedResults: () -> List<AgentContentPart.ToolResult>,
    private val syncHistory: suspend (List<AgentContentPart>, List<AgentContentPart.ToolResult>) -> Unit,
    private val persistAssistant: suspend (List<AgentContentPart>) -> String?,
    // [fix/tool-result-receipt-1201] The RESULT ROW RECEIPT. `Unit` could not
    // distinguish "the result row is durable" from "the write returned without
    // one", so the barrier marked the slice persisted and the caller advanced
    // its cursor over blocks whose result row never landed. Null now means
    // "no receipt" and the slice stays recoverable.
    private val persistResults: suspend (List<AgentContentPart.ToolResult>) -> String?,
) {
    private var persisted = false

    /**
     * [fix/tool-result-receipt-1201] The assistant row this barrier already
     * wrote, if any. A second flush must refresh THAT row instead of inserting
     * another one: the first flush may have committed the assistant row and
     * then failed on the result row, and re-running the assistant insert would
     * duplicate the turn.
     */
    private var assistantRowId: String? = null

    fun markPersisted() { persisted = true }

    /**
     * Persist the finished pairs of this turn. Returns the assistant row id
     * that now covers the slice, or null when nothing was written — the
     * caller may only advance the unpersisted cursor on a non-null row.
     */
    suspend fun flush(): String? {
        if (persisted) return null
        // UI statuses alone are not completion evidence. No synthetic results.
        val byId = completedResults().associateBy { it.id }
        val snapshotParts = assistantParts()
        val uses = snapshotParts.filterIsInstance<AgentContentPart.ToolUse>()
            .filter { it.id in byId }.distinctBy { it.id }
        val ids = uses.map { it.id }.toSet()
        val parts = snapshotParts.filter { it !is AgentContentPart.ToolUse || it.id in ids }
        val results = uses.map { byId.getValue(it.id) }
        // Keep in-memory continuation paired even when the disk write fails.
        syncHistory(parts, results)
        // Reuse the row a previous flush already committed: an insert per flush
        // would duplicate the turn after a result-row failure.
        val rowId = assistantRowId ?: persistAssistant(parts).also { if (it != null) assistantRowId = it }
        // A result row without its assistant row would be an orphan pair.
        if (rowId == null) return null
        if (results.isNotEmpty()) {
            // ONLY a real result-row receipt retires the slice. A null here
            // (insert rejected / no row written) must leave the range
            // recoverable: reporting success would move the cursor past blocks
            // whose result row is missing, and the next turn would re-send a
            // tool_result the transcript never recorded.
            val resultRowId = persistResults(results)
            if (resultRowId == null) return null
        }
        persisted = true
        return rowId
    }
}

/**
 * Persist a single agent turn: the ordered list of AgentContentParts produced
 * in this turn (text segments and tool_use blocks interleaved in the order they
 * were emitted). Mirrors iOS's per-turn `persistAgentMessage` — one DB row per
 * turn, no cross-turn accumulation, preserving `parts` array order.
 *
 * This is the right entry point for the agent loop; the legacy
 * `persistAssistantMessage(text, usage, toolBlocks, ...)` accumulated all history
 * on every call, which caused:
 *   - Duplicate tool_use rows across turns (crashed LazyColumn key uniqueness)
 *   - Orphan tool_result detection thrashing (sanitize injecting placeholders)
 *   - Lost chronological text ↔ tool_use ordering within a single turn
 */
/**
 * Serialize a turn's [AgentContentPart] list into the on-disk parts_json
 * shape (text + toolUse blocks). Shared by [persistAssistantTurn] (the
 * authoritative per-turn row write) and the live session-list preview
 * update ([T-android-session-last-message-live-tool-call]) so both produce
 * an identical payload that [ChatRepository.extractTextPreview] understands.
 */
internal fun ChatViewModel.buildAssistantPartsJson(
    parts: List<AgentContentPart>,
    toolBlockMeta: Map<String, AssistantBlock>,
    anthropicReplay: AnthropicReplay? = null,
): String = buildAssistantTurnPartsJson(parts, toolBlockMeta, anthropicReplay)


internal suspend fun ChatViewModel.persistAssistantTurn(
    parts: List<AgentContentPart>,
    usage: LLMUsage?,
    reasoningContent: String? = null,
    toolBlockMeta: Map<String, AssistantBlock> = emptyMap(),
    // [T-usage-attribution] Actual provider/model identity that produced
    // this turn (fallback-resolved). Optional so legacy call sites are
    // untouched; recorded into the message row for correct usage grouping.
    modelId: String? = null,
    entryId: String? = null,
    // [surgery-1120 A-01] Stable row id for a streamed attempt. Recovery
    // derives the same id from the run dir's turn id, so a crash between the
    // insert and the commit marker finds the row instead of duplicating it.
    stableId: String? = null,
    anthropicReplay: AnthropicReplay? = null,
): String? {
    if (parts.isEmpty()) return null
    val partsJson = buildAssistantPartsJson(parts, toolBlockMeta, anthropicReplay)
    val tokenJson = usage?.let { buildUsageJson(it) }
    // [T-persistence-failed] Emission point for the state machine's
    // PersistenceFailed event [backlog item 14]: the reducer / recovery policy
    // handle it (any running state -> FINALIZING + SUCCEEDED forbidden), but
    // nothing ever emitted it - the protection was dead code. Emit before
    // rethrowing so the existing error path is unchanged.
    val entity = try {
        chatRepository.appendMessage(
            realSessionId.ifEmpty { sessionId }, "assistant", partsJson, tokenJson,
            reasoningContent = reasoningContent,
            usageModelId = modelId,
            usageEntryId = entryId,
            stableId = stableId,
    )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        traceObserver.t7Reduce(
            AgentRunEvent.PersistenceFailed("assistantTurn: ${e.message?.take(120)}")
        )
        throw e
    }
    // [gpt62-chat-state S2] Bind this row to the LIVE bubble that stands for
    // it. Until this call the bubble created by the running turn had no DB
    // identity at all — its id is a runtime `assistant_<millis>` present in no
    // table — so a delete issued before the session reloaded matched nothing,
    // left the answer on screen over a transcript that no longer held it, and
    // made the tail look untouched (Resume/fallback/error survived). Recorded
    // from the id the INSERT returned, never derived from the bubble id.
    recordLiveRow(persistingBubbleId, entity.id)
    // [gpt62-chat-state S3] The transcript grew: a badge derivation that read
    // the tail before this point is now describing an older world.
    com.rikkaminis.app.service.SessionBadgeRevision.bump()
    return entity.id
}


/**
 * [fix/early-turn-persist] Overwrite the parts of an assistant row that was
 * persisted before its tools ran. Same payload shape as
 * [persistAssistantTurn] (text + toolUse blocks) so a reload sees one
 * identical row — this only moves WHEN the turn becomes durable, not what it
 * contains. No-op on an empty part list, mirroring the append path's guard.
 */
internal suspend fun ChatViewModel.updatePersistedAssistantTurn(
    dbId: String,
    parts: List<AgentContentPart>,
    toolBlockMeta: Map<String, AssistantBlock> = emptyMap(),
    anthropicReplay: AnthropicReplay? = null,
) {
    if (parts.isEmpty()) return
    // [fix/early-persist-row-cap] Same 500 KB row ceiling the append path
    // applies (ChatRepository.capPartsJsonForRow) — this UPDATE now writes the
    // final payload of a tool-running turn, so it must not be the one write
    // that skips the guard the append had already enforced on the same row.
    chatRepository.updateMessageParts(
        dbId,
        ChatRepository.capPartsJsonForRow(buildAssistantPartsJson(parts, toolBlockMeta, anthropicReplay)),
    )
}


/** Persist tool results as a user-role message (mirrors iOS behavior). */
internal suspend fun ChatViewModel.persistToolResultMessage(
    parts: List<AgentContentPart>,
    transcriptRedactions: Map<String, String> = emptyMap(),
): String? {
    val results = parts.filterIsInstance<AgentContentPart.ToolResult>()
    if (results.isEmpty()) return null
    // [T-sensitive-transcript] Replace the payload of calls whose command line
    // invoked a redacted helper (android-clipboard / android-speech). Only the
    // persisted copy changes — [parts] itself, which the running turn keeps
    // reasoning over, is left alone, so a redaction never costs the model
    // information it already had. Why the decision cannot be deferred to
    // backup-export time is documented in [SensitiveCommandPolicy].
    val persisted = if (transcriptRedactions.isEmpty()) {
        results
    } else {
        results.map { result ->
            transcriptRedactions[result.id]?.let { result.copy(content = it) } ?: result
        }
    }
    val partsJson = buildToolResultPartsJson(persisted)
    val entity = try {
        // [fix/tool-result-receipt-1201] The ONLY caller that opts into
        // "committed row wins over a derived-metadata failure". The agent
        // loop's failure barrier calls this again after an exception, and that
        // retry has no stableId to find an already-committed row by -- so a
        // committed row reported as a failure becomes a duplicate tool_result.
        chatRepository.appendMessage(
            realSessionId.ifEmpty { sessionId }, "user", partsJson,
            tolerateDerivedMetadataFailure = true,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        traceObserver.t7Reduce(
            AgentRunEvent.PersistenceFailed("toolResult: ${e.message?.take(120)}")
        )
        throw e
    }
    return entity.id
}

/**
 * [fix/budget-stop-banner → feat/runtime-limits-panel] The provider-attempt
 * budget shown in the budget-stop banner. The first ship hardcoded "64"
 * while the budget had already been raised to 128 (user hit the wall and
 * saw a stale number); the fix pointed the banner at the real constant. The
 * panel now makes the limit user-tunable, so the banner reads the LIVE value
 * via [providerAttemptLimitNow] — this val remains only as the documented
 * default (== T7_OBSERVE_MAX_PROVIDER_ATTEMPTS == 256) and for any code
 * that wants the shipped default explicitly.
 */
internal val PROVIDER_ATTEMPT_LIMIT_FOR_BANNER: Int =
    ChatAgentTraceObserver.T7_OBSERVE_MAX_PROVIDER_ATTEMPTS

/**
 * [feat/runtime-limits-panel] The REAL provider-attempt limit in force right
 * now (prefs-backed, user-tunable). The budget-stop banner uses this so the
 * number can never drift from the enforced limit, whatever the user set.
 */
internal fun providerAttemptLimitNow(): Int =
    com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxProviderAttempts()

internal fun ChatViewModel.finalizeAtTurnLimit(
    assistantId: String,
    text: String,
    blocks: List<AssistantBlock>,
    /** [fix/runtime-limits-audit] This run's actual turn ceiling (snapshot at run entry) — banner quotes it, not a live re-read. */
    maxTurnsThisRun: Int = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxTurns(),
) {
    updateAssistantMessage(
        assistantId, text, false, blocks,
        isAwaitingModelResponse = false,
)
    // [T-android-thinking-indicator-linger] updateAssistantMessage drains
    // _streamingById[assistantId] above, but the agent loop ran on
    // Dispatchers.IO while this finalize hops to Main — a late streaming
    // delta can re-add the side-channel entry AFTER the drain, and since
    // the loop has now exited no further isStreaming=false write will ever
    // clear it. mergeStreamingOverlay (ChatScreen) forces isStreaming=true
    // on any message with a side-channel entry, so that orphan keeps the
    // "thinking" row alive forever. Defensively drop the entry here as the
    // last Main-thread write of this turn.
    // [T-android-stream-flush-review] Cancel the trailing flush too, so it
    // can't re-add this orphan entry after we drop it on the error path.
    clearStreamFlushState(assistantId)
    if (_streamingById.value.containsKey(assistantId)) {
        _streamingById.value = _streamingById.value - assistantId
    }
    setInlineError(
        // [fix/runtime-limits-audit] The banner must quote THIS run's budget,
        // not a live re-read: the engine snapshots limits at runAgentLoop
        // entry, so a mid-run setting change would otherwise make the banner
        // disagree with the budget that actually stopped the run (the exact
        // "64 vs 128" drift bug this banner was built to prevent).
        "Stopped after $maxTurnsThisRun agent turns to prevent runaway " +
        "tool use. The model kept calling tools without finishing — tap " +
        "Resume to continue from here, or send a new message to start over.",
)
    _canResume.value = true
}

/**
 * [fix/budget-stop-silent-exit] Budget-stop finalization — same teardown
 * shape as [finalizeAtTurnLimit] with a budget-specific banner. The run was
 * interrupted mid-work by an execution budget (provider attempts / turns /
 * deadline), NOT by the model finishing: without this, the loop exited with
 * only a logcat WARN and the UI silently dropped the streaming state — the
 * field-reported "reply just stops" (2026-09-07 log: provider_attempt_limit
 * after 64 attempts, 3 empty turns burned in 4ms, zero user-visible signal).
 */
internal fun ChatViewModel.finalizeBudgetStop(
    assistantId: String,
    text: String,
    blocks: List<AssistantBlock>,
    reason: String,
    /** [fix/runtime-limits-audit] This run's budget limits (snapshot at run entry) — banners quote them, not live re-reads. */
    maxProviderAttemptsThisRun: Int = providerAttemptLimitNow(),
    maxTurnsThisRun: Int = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxTurns(),
) {
    updateAssistantMessage(
        assistantId, text, false, blocks,
        isAwaitingModelResponse = false,
    )
    clearStreamFlushState(assistantId)
    if (_streamingById.value.containsKey(assistantId)) {
        _streamingById.value = _streamingById.value - assistantId
    }
    val detail = when (reason) {
        "provider_attempt_limit" ->
            // [fix/runtime-limits-audit] Quote the run's snapshot limit (passed
            // from the engine), not a live re-read — mid-run settings changes
            // must not make the banner lie about which budget fired.
            "the run reached its provider-call limit ($maxProviderAttemptsThisRun calls)"
        "turn_limit" ->
            "the run reached its turn limit ($maxTurnsThisRun turns)"
        "deadline_reached" ->
            "the run reached its time limit"
        else -> "an execution budget was exhausted ($reason)"
    }
    setInlineError(
        "Run paused: $detail. Your work so far is kept — tap Resume to " +
        "continue with a fresh budget, or send a new message to start over.",
    )
    _canResume.value = true
}



/** Retry the last agent turn (triggered by inline error Retry button).
 *
 *  T258: ports iOS AIChatViewModel.retry() (AIChatViewModel.swift:2079).
 *  Earlier behaviour blew away the entire failed assistant ChatMessage —
 *  including its already-completed tool_use cards — and reset
 *  agentHistory back to the last "real" user message, so on Retry every
 *  succeeded tool re-executed from scratch (the bug the user reported).
 *
 *  New behaviour:
 *   - Keep the assistant ChatMessage in the UI; clear its error sticker
 *     and the streaming/awaiting flags. Drop only tool blocks still in
 *     STREAMING / PENDING / RUNNING state — those have no matching
 *     tool_result and would orphan the request body.
 *   - From agentHistory, pop ONLY a trailing assistant entry (i.e. the
 *     turn whose stream errored). If the tail is already user(tool_result),
 *     the failure happened on the NEXT LLM call before any output —
 *     history is already valid, leave it.
 *   - GC orphaned tool_result rows whose tool_use is no longer in
 *     agentHistory (defends against the API "unexpected tool_use_id" 400).
 *   - Sync the DB: if we popped a trailing assistant, drop just its
 *     persisted row so a re-load doesn't resurrect the failed turn.
 */
/**
 * Roll back an incomplete assistant turn before re-running the loop on a
 * different provider. Extracted verbatim from [retryLast] steps 1-3 so
 * the model-switch-during-streaming path (switchModelAndRerun) shares
 * exactly the same rollback semantics.
 *
 * Returns [Boolean]?:
 *   - null  : there is no assistant message in the UI at all — nothing to
 *             roll back. Caller should treat this as "abort the re-run".
 *   - false : an assistant message exists, but agentHistory ends on a
 *             user(tool_result) entry — no trailing assistant was popped.
 *   - true  : a trailing assistant entry was popped from agentHistory and
 *             orphaned tool_result parts were GC'd.
 */
internal fun ChatViewModel.rollbackIncompleteTurn(): Boolean? {
    val msgs = _messages.value.toMutableList()
    val lastAssistantIdx = msgs.indexOfLast { it.role == "assistant" }
    if (lastAssistantIdx < 0) return null
    // [T-android-tool-autoscroll] Start-of-turn snap — see resume().
    _forceScrollToBottom.tryEmit(Unit)

    // 1. Keep the assistant message; clear error + streaming flags + drop
    //    in-flight tool blocks (STREAMING args / PENDING dispatch /
    //    RUNNING execution all have no tool_result, so they'd orphan).
    val lastMsg = msgs[lastAssistantIdx]
    val keptToolBlocks = lastMsg.toolBlocks.filter { block ->
        block.toolStatus !in ChatViewModel.IN_FLIGHT_TOOL_STATUSES
    }
    msgs[lastAssistantIdx] = lastMsg.copy(
        error = null,
        isStreaming = false,
        isAwaitingModelResponse = false,
        toolBlocks = keptToolBlocks,
)
    _messages.value = msgs
    // [T-error-persist-android] Clear the persisted error sticker on the last
    // assistant row up-front. The DB-sync below only DELETES the trailing
    // assistant row when a trailing assistant was popped (Case A); in the
    // Case B path (tail = user(tool_result), next LLM call errored) the
    // stamped row is an EARLIER completed turn that is NOT deleted, so
    // without this clear the new successful turn would merge-resurrect the
    // old error banner on reload (msg.error ?: prev.error). Harmless in
    // Case A too — the row is deleted moments later regardless.
    clearPersistedLastAssistantError()

    // 2. Pop ONLY a trailing assistant entry from agentHistory (mirrors
    //    iOS retry() :2107-2109). If the tail is already user(tool_result),
    //    the next-turn LLM call errored — leave history alone.
    val poppedAssistant = if (agentHistory.lastOrNull()?.role == LLMMessage.Role.ASSISTANT) {
        agentHistory.removeAt(agentHistory.size - 1)
        true
    } else false

    // 3. GC orphaned tool_result parts whose tool_use is gone (mirrors
    //    iOS retry() :2114-2128). Walks backward so removeAt is safe.
    val liveToolUseIds = agentHistory.flatMap { m ->
        m.contentParts.filterIsInstance<AgentContentPart.ToolUse>().map { it.id }
    }.toSet()
    for (i in agentHistory.indices.reversed()) {
        val m = agentHistory[i]
        if (m.role != LLMMessage.Role.USER) continue
        val cleanedParts = m.contentParts.filter { p ->
            p !is AgentContentPart.ToolResult || p.id in liveToolUseIds
        }
        when {
            cleanedParts.isEmpty() && m.contentParts.isNotEmpty() ->
                agentHistory.removeAt(i)
            cleanedParts.size < m.contentParts.size ->
                agentHistory[i] = m.copy(contentParts = cleanedParts)
        }
    }
    return poppedAssistant
}


/**
 * [fullscan-1119 F-04] Is the turn claim still ours after the prompt build?
 *
 * Four signals, all published at claim time and all checked before the stream
 * may start:
 *  - [claimIsActive] — the claiming coroutine has not been cancelled. A Stop
 *    cancels the setup shell ([sendShellJob]); a launch from a cancelled
 *    coroutine would create a stream nobody can reach.
 *  - [streaming] — `_isStreaming` is still true. This is the signal the pre-fix
 *    guard was missing: `cancelStream()` clears the flag SYNCHRONOUSLY but only
 *    re-mints epoch/token for a NEW turn, so Stop-during-prep left
 *    `sendEpoch == claimEpoch` and the same token — a perfect match — while the
 *    turn had already been stopped.
 *  - [sendEpoch]/[claimEpoch] — a newer turn claimed the slot (superseded).
 *  - [callerToken]/[currentToken] — identity check against the token minted at
 *    claim time (catches a re-claim that reused the same epoch).
 *
 * Pure on purpose: every cell is JVM-testable without the ViewModel.
 */
internal fun streamClaimStillOwned(
    claimIsActive: Boolean,
    streaming: Boolean,
    sendEpoch: Long,
    claimEpoch: Long,
    callerToken: Any,
    currentToken: Any,
): Boolean = claimIsActive && streaming &&
    sendEpoch == claimEpoch && callerToken === currentToken

/** Recheck a queued job's claim atomically with tracker activation. Stop
 * owns the same monitor for cancellation and settlement, so it either sees
 * this active run or revokes the claim before activation is possible. */
internal suspend fun ChatViewModel.activateClaimedStream(sendEpoch: Long, claimToken: Any) {
    val streamContext = coroutineContext
    val activated = activateStreamClaim(
        lock = _isStreaming,
        claimStillOwned = {
            streamClaimStillOwned(
                claimIsActive = streamContext[Job]?.isActive != false,
                streaming = _isStreaming.value,
                sendEpoch = sendEpoch,
                claimEpoch = streamingClaimEpoch,
                callerToken = claimToken,
                currentToken = streamingClaimToken,
            )
        },
        activate = { SessionActivityTracker.setActive(activeSessionId, onStop = { cancelStream() }) },
    )
    if (!activated) throw CancellationException("Stream claim revoked before tracker activation")
}

/**
 * [fullscan-1119 F-04] Launch the stream job as a CHILD of the coroutine that
 * claimed the turn.
 *
 * Why not `viewModelScope.launch`: `viewModelScope` outlives the setup shell,
 * so a launch issued from a cancelled shell still ran — the audited
 * "Stop during preparation starts a zombie stream". A child of the caller
 * inherits its cancellation: the job is created already-cancelled and its body
 * never runs, and a Stop that lands right after the launch takes the stream
 * down together with the shell.
 */
internal fun launchTurnStream(
    parentContext: CoroutineContext,
    block: suspend CoroutineScope.() -> Unit,
): Job = CoroutineScope(parentContext).launch(Dispatchers.IO) { block() }

/**
 * [T-android-rerun-from-tool-block-position] Shared streaming tail used by
 * both [retryFromMessage] and [rerunFromToolBlock]: refresh the OAuth
 * token if needed, build the (OAuth-prefixed) system prompt, and launch
 * the agent-loop stream job. Callers must have already (a) claimed
 * `_isStreaming = true` synchronously, (b) truncated UI + DB to the desired
 * re-entry point, and (c) rebuilt [agentHistory]. Returns true once the
 * stream job is launched (the caller's outer `finally` resets
 * `_isStreaming` only when this returns false / throws first).
 */
internal suspend fun ChatViewModel.runRerunStreamTail(
    initialProvider: LLMProvider,
    label: String,
    sendEpoch: Long,
    claimToken: Any,
): Boolean {
    var provider = initialProvider

    val baseSystemPrompt = systemPromptForSession()
    val systemPrompt = baseSystemPrompt

    // _isStreaming was already set synchronously by the caller.
    // [dv29-B01] The claim identity is a PARAMETER, not a re-read of
    // [streamingClaimEpoch] / [streamingClaimToken] here: reading the fields
    // after this function's own suspensions (the system-prompt build above)
    // compares the current value with itself — a tautology that can never
    // catch a Stop. The caller captures both at claim time and passes them in.
    val launchEpoch = sendEpoch
    val launchedProvider = provider
    // [dv29-B01] Revocation guard: Stop (cancelStream) or a newer turn revokes
    // this claim while the prompt build above runs. Never start a stream for a
    // turn nobody owns any more.
    //
    // [fullscan-1119 F-04] The epoch/token pair alone CANNOT see a Stop:
    // cancelStream() writes `_isStreaming = false` and leaves both fields
    // untouched (only a NEW turn re-mints them), so a stopped turn still
    // "matches itself" and the old two-signal guard let the tail start a
    // zombie stream after Stop-during-prep. The flag and the coroutine's own
    // liveness are now part of the predicate — see [streamClaimStillOwned].
    if (!streamClaimStillOwned(
            claimIsActive = coroutineContext[Job]?.isActive != false,
            streaming = _isStreaming.value,
            sendEpoch = sendEpoch,
            claimEpoch = streamingClaimEpoch,
            callerToken = claimToken,
            currentToken = streamingClaimToken,
        )
    ) {
        AppLogger.info(
            ChatViewModel.TAG_STREAM,
            "$label tail aborted before stream (claim revoked; sendEpoch=$sendEpoch claimEpoch=$streamingClaimEpoch " +
                "streaming=${_isStreaming.value})",
        )
        return false
    }
    // [fullscan-1119 F-04] The stream is launched as a CHILD of the setup
    // shell that claimed the turn, not as a sibling under viewModelScope.
    // `viewModelScope` is not cancelled by Stop, so a sibling launch survived
    // the shell's cancellation and started a stream the user had already
    // stopped; a child inherits the cancellation (a launch from a cancelled
    // coroutine yields an already-cancelled job whose body never runs, and a
    // cancel landing after the launch tears the stream down with the shell).
    // Same shape as resumeQueueAfterCancel's `streamJob = launch(...)`.
    streamJob = launchTurnStream(coroutineContext) {
        AppLogger.info(ChatViewModel.TAG_STREAM, "$label streamJob ENTER sid=$activeSessionId")
        try {
            SessionConcurrencyManager.acquireSlot(activeSessionId)
            AppLogger.debug(ChatViewModel.TAG_STREAM, "$label streamJob slot acquired")
            // [audit-0917] Everything between acquireSlot and the releaseSlot
            // finally must live INSIDE the guarded region. setActive and
            // buildFallbackProviders used to sit between the outer try and the
            // inner try, so an exception from either (tracker callback
            // registration, provider-config read) skipped releaseSlot and the
            // session's concurrency slot was never returned — the next send for
            // that session then queued forever behind a phantom holder.
            try {
                clearContextPauseForHistoryRewrite()
                activateClaimedStream(sendEpoch, claimToken)
                val activeFallbackStrategy = run {
                    val groupId = _selectedGroupId.value
                    groupId?.let { providerRepository.config.value.modelGroups.find { g -> g.id == it }?.fallbackStrategy }
                        ?: com.rikkaminis.app.data.model.FallbackStrategy.default
                }
                val fallbackProviders = buildFallbackProviders(launchedProvider)
                AppLogger.info(ChatViewModel.TAG_STREAM, "$label runAgentLoop CALL")
                val loopResult = runAgentLoop(
                    provider = launchedProvider,
                    systemPrompt = systemPrompt,
                    fallbackProviders = fallbackProviders,
                    fallbackStrategy = activeFallbackStrategy,
                )
                when (loopResult) {
                    AgentLoopRunResult.Completed -> AppLogger.info(ChatViewModel.TAG_STREAM, "$label runAgentLoop RETURN completed")
                    is AgentLoopRunResult.ContextPaused -> AppLogger.info(ChatViewModel.TAG_STREAM, "$label runAgentLoop RETURN context-paused")
                }
            } catch (e: CancellationException) {
                AppLogger.info(ChatViewModel.TAG_STREAM, "$label runAgentLoop CANCELLED")
                Log.d(ChatViewModel.TAG, "Agent loop cancelled")
            } catch (e: Exception) {
                AppLogger.error(ChatViewModel.TAG_STREAM, "$label runAgentLoop EXCEPTION ${e.javaClass.simpleName}: ${e.message}")
                Log.e(ChatViewModel.TAG, "Agent loop error ($label)", e)
                // [T-error-no-permanent-scars] The banner shows a human
                // summary; raw error codes / fallback trail go to the
                // collapsed technical-details disclosure (or are dropped
                // on reload since errorDetail is never persisted).
                reportAgentLoopError(e)
                // T298: flag the upcoming setInactive() so the
                // background completion notifier renders the ❌
                // variant instead of a clean success.
                SessionActivityTracker.markStreamError(activeSessionId)
            } finally {
                AppLogger.info(ChatViewModel.TAG_STREAM, "$label streamJob FINALLY enter")
                synchronized(_isStreaming) {
                    if (claimToken === streamingClaimToken) {
                        // [audit-0907 B2] Reset queue-position state — same
                        // rationale as the send path's finally: whatever the
                        // worker reported while queued must not leak into the
                        // next run's typing indicator.
                        resetQueueWaitingAhead()
                        // [fix/zero-chunk-cancel] Same rationale for the network-wait clock.
                        resetAwaitingResponseSince()
                        // [T-android-overlay-reply-status-34599] Surface
                        // the assistant's most recent reply text to the
                        // overlay BEFORE setInactive so the post-completion
                        // overlay state (no-running, has-outcome) carries a
                        // non-null excerpt. Reading _messages here is safe:
                        // we're in the finally block of the agent loop and
                        // the stream has already flushed its last delta.
                        publishOverlayReplyExcerpt(activeSessionId)
                        SessionActivityTracker.setInactive(activeSessionId, _canResume.value)
                    }
                }
                SessionConcurrencyManager.releaseSlot(activeSessionId)
                AppLogger.info(ChatViewModel.TAG_STREAM, "$label streamJob FINALLY exit")
            }
        } catch (e: CancellationException) {
            AppLogger.info(ChatViewModel.TAG_STREAM, "$label streamJob CANCELLED waiting for slot")
            Log.d(ChatViewModel.TAG, "Cancelled while waiting for concurrency slot")
        }
        // [T-android-stale-streamjob-clears-isstreaming] Only the current
        // streamJob is allowed to flip _isStreaming false. An orphaned
        // earlier job (cancelled but its finally still draining downstream
        // I/O) reaching this tail AFTER a fresh send/resume/retry has
        // already taken over would otherwise hide the Stop button while
        // the new turn is still streaming. See `var streamJob` KDoc and
        // XIN 2026-06-12 log (20:22:26 / 20:23:25).
        //
        // [T-stale-finally-vs-new-claim] Second gate, epoch-based. The
        // reference-equality guard alone has a claim window: the new turn
        // sets _isStreaming=true synchronously but only reassigns `streamJob`
        // later (after DB sync + system-prompt build). A cancelled previous
        // job's finally landing in that window passes the reference check
        // (streamJob still points at IT) and flips the flag off under the
        // brand-new turn — field-observed 2026-09-06 17:31:16 (third
        // mid-stream switchModel-groupEntry: new turn claimed true at
        // .466, old finally set false at .467, new loop then ran with the
        // Stop button dead until the next state flip). Capturing the claim
        // epoch at takeover and requiring THIS job's launch epoch to match
        // closes that window.
        val jobEpoch = launchEpoch
        synchronized(_isStreaming) {
            if (streamJob === coroutineContext[Job] && jobEpoch == streamingClaimEpoch && claimToken === streamingClaimToken) {
                AppLogger.info(ChatViewModel.TAG_STREAM, "$label _isStreaming=false (about to set)")
                _isStreaming.value = false
            } else {
                AppLogger.info(ChatViewModel.TAG_STREAM, "$label _isStreaming SKIPPED (stale job; current=${streamJob?.hashCode()} this=${coroutineContext[Job]?.hashCode()} jobEpoch=$jobEpoch claimEpoch=$streamingClaimEpoch)")
            }
        }
        AppLogger.info(ChatViewModel.TAG_STREAM, "$label streamJob EXIT")
    }
    return true
}
