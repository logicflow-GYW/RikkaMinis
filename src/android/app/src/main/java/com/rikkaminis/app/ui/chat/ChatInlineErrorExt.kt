package com.rikkaminis.app.ui.chat

import android.util.Log
import androidx.lifecycle.viewModelScope
import com.rikkaminis.app.R
import com.rikkaminis.app.service.SessionActivityTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

// [FE-5 batch 8] Inline-error cluster (setInlineError /
// clearPersistedLastAssistantError) extracted verbatim from ChatViewModel.


/** Never search backwards past a new question, or guess a DB row for a
 * placeholder whose insert failed. Queued prompts have not started a turn. */
internal fun List<ChatMessage>.currentAssistantIndex(): Int {
    val index = indexOfLast { it.role == "assistant" || (it.role == "user" && !it.isQueued) }
    return if (index >= 0 && this[index].role == "assistant") index else -1
}

internal fun ChatMessage.persistedAssistantId(live: Map<String, List<String>>): String? =
    if (role == "assistant") sourceDbIds.lastOrNull() ?: live[id]?.lastOrNull() else null

/** Set error inline on the last assistant message (iOS: message.error).
 *
 *  Also clears [ChatMessage.isAwaitingModelResponse] — without this, an
 *  exception thrown after a tool turn (which sets isAwaitingModelResponse=
 *  true at runAgentLoop ~4015) leaves the "Minis is thinking" indicator
 *  on screen even though streaming is over. The flag is per-message and
 *  is not implicitly cleared by isStreaming=false. Returns the exact in-memory
 *  row that received the banner, or null for a top-level error. */
internal fun ChatViewModel.setInlineError(
    errorText: String,
    detail: String? = null,
    limitedRoute: String? = null,
): String? {
    // [T-error-persist-android] Never let an empty/blank error string reach
    // the banner. The UI gate is `message.error?.let { … }` — a non-null ""
    // would render an EMPTY error banner, and (now that errors persist) it
    // would stick across reloads. An exception with a blank `message`
    // (`e.message ?: "Unknown error"` only guards null, not "") is the
    // realistic source. Coalesce to a generic non-empty message.
    val safeError = errorText.ifBlank { context.getString(R.string.error_empty_response_generic) }
    // [fix/da1015-sched-errorprop] A terminal failure is reaching the banner —
    // tell the activity tracker BEFORE the run unwinds, or the completion
    // signal (notification variant + ScheduledTaskRunner outcome) reports a
    // clean finish and the task fuse never counts the failure.
    //
    // This is the single funnel every terminal failure path uses: the engine's
    // 9 internal `host.setInlineError` sites (content filter / length-wall
    // ceiling / deterministic-empty / repetition abort / EOF stub /
    // empty-response hint) plus every run boundary's catch via
    // `reportAgentLoopError`, plus the turn-limit / budget-stop finalizers.
    // Paired with SessionActivityTracker.clearStreamError in `clearInlineError`
    // (same-run recovery) and the stale-flag drop in setActive (next run).
    val sid = realSessionId.ifEmpty { sessionId }
    if (sid.isNotEmpty()) SessionActivityTracker.markStreamError(sid)
    // T-streaming-side-channel: before mutating the canonical message,
    // drain any in-flight streaming delta so the error frame carries
    // the actual accumulated content (otherwise the user sees content
    // snap back to a pre-stream prefix when the error banner appears).
    flushAllStreamingDeltas()
    val msgs = _messages.value.toMutableList()
    val lastAssistantIdx = msgs.currentAssistantIndex()
    if (lastAssistantIdx >= 0) {
        val msg = msgs[lastAssistantIdx]
        msgs[lastAssistantIdx] = msg.copy(
            error = safeError,
            // [T-error-no-permanent-scars] errorDetail is in-memory only
            // (never persisted) — see ChatMessage.errorDetail.
            errorDetail = detail,
            limitedRoute = limitedRoute,
            isStreaming = false,
            isAwaitingModelResponse = false,
        )
        _messages.value = msgs
        // Resolve synchronously: a delayed write must never mark another turn.
        val rowId = msg.persistedAssistantId(liveRowIdsSnapshot())
        if (sid.isNotEmpty() && rowId != null) {
            viewModelScope.launch(Dispatchers.IO) {
                try { chatRepository.updateMessageErrorInfo(rowId, safeError) }
                catch (e: Exception) { Log.w(ChatViewModel.TAG, "persist error_info failed: ${e.message}") }
            }
        }
        return msg.id
    }
    // No assistant message yet — fall back to top-level error.
    _error.value = safeError
    return null
}

internal fun ChatViewModel.clearPersistedLastAssistantError() {
    val sid = realSessionId.ifEmpty { sessionId }
    if (sid.isEmpty()) return
    val msgs = _messages.value
    val rowId = msgs.getOrNull(msgs.currentAssistantIndex())?.persistedAssistantId(liveRowIdsSnapshot()) ?: return
    viewModelScope.launch(Dispatchers.IO) {
        try { chatRepository.updateMessageErrorInfo(rowId, null) }
        catch (e: Exception) { Log.w(ChatViewModel.TAG, "clear error_info (persisted) failed: ${e.message}") }
    }
}
