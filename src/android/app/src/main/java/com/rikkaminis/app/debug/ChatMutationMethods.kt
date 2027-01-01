package com.rikkaminis.app.debug

import android.content.Context
import com.rikkaminis.app.agent.runtime.ChildDispatchPolicy
import com.rikkaminis.app.agent.runtime.ParentRunDispatches
import androidx.core.content.FileProvider
import com.rikkaminis.app.MinisApp
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.service.SessionBadgeStore
import com.rikkaminis.app.service.DispatchTasks
import com.rikkaminis.app.ui.chat.BackgroundDispatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import com.rikkaminis.app.ui.chat.ChatViewModelStore
import com.rikkaminis.app.ui.chat.InputAttachment
import org.json.JSONObject
import java.io.File

/** Session creation and parent-run admission are independent decisions. */
internal class PromptDispatchMode(existingSessionId: String?, parentId: String?) {
    val createSession: Boolean = existingSessionId == null
    val childDispatch: Boolean = parentId != null

    fun background(
        id: String,
        onEnterRun: BackgroundDispatch.(String) -> Unit,
        onFinish: BackgroundDispatch.(String) -> Unit,
    ): BackgroundDispatch = BackgroundDispatch(
        id, isChild = childDispatch,
        childCeiling = ChildDispatchPolicy.ceiling.takeIf { childDispatch },
        onEnterRun = onEnterRun, onFinish = onFinish,
    )
}

/**
 * Mutation handlers for `chat.*` RPC methods — Phase 2.
 *
 * The `chat.prompt` / `chat.retry` paths drive the existing [ChatViewModel]
 * machinery via [HeadlessChatRunner]; `chat.session.cancel` calls
 * [ChatViewModel.cancelStream] on the cached VM; `chat.session.delete` writes
 * directly to the repo (no VM needed). This keeps the agent-loop / streaming
 * code single-sourced — the RPC is purely a transport.
 */
internal object ChatMutationMethods {

    private fun app(context: Context): MinisApp =
        context.applicationContext as? MinisApp
            ?: throw RPCException(-32000, "MinisApp not initialized")

    /**
     * [T-android-ui-prompt-rpc] Send a prompt through the ON-SCREEN chat's own
     * UI ChatViewModel (the one ChatScreen is composed with, cached in
     * [com.rikkaminis.app.ui.chat.ChatViewModelStore]). This explicit UI test
     * entry keeps foreground send/preemption semantics. [prompt] shares that VM
     * but uses an isolated background input and receipt instead.
     */
    suspend fun uiPrompt(context: Context, params: JSONObject): JSONObject {
        val text = params.optString("prompt", "").ifEmpty {
            throw RPCException(-32602, "Missing 'prompt' param")
        }
        val app = app(context)
        val store = com.rikkaminis.app.ui.chat.ChatViewModelStore
        val sessionId = params.optString("sessionId", "").ifEmpty { null }
            ?: store.activeSessionId
            ?: throw RPCException(-32000, "No chat is on screen (activeSessionId is null) and no sessionId was given")
        // [dv29-A2] Same existence gate as the headless entries: this drives the
        // SCREEN-owned VM, and `activeSessionId` can outlive the row it names (delete
        // while the screen is open) — the send would then append into a missing FK
        // parent. A draft (`__new__…`) passes through the resident-VM half.
        HeadlessChatRunner.requireSendableSession(app, sessionId)
        val vm = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            androidx.lifecycle.ViewModelProvider(
                store.ownerFor(sessionId),
                com.rikkaminis.app.ui.chat.ChatViewModel.factory(
                    sessionId = sessionId,
                    chatRepository = app.chatRepository,
                    providerRepository = app.providerRepository,
                    appContext = app.applicationContext,
                    memoryRepository = app.memoryRepository,
                    skillRepository = app.skillRepository,
                    mcpRepository = app.mcpRepository,
                ),
            )[com.rikkaminis.app.ui.chat.ChatViewModel::class.java]
        }
        // [deep-audit-1043 A-05] Cold-session guard. `loadSession` publishes in
        // two steps: `_activeEntryId` flips at step 1 (ChatSessionLifecycle:423)
        // while `_messages` is only assigned at step 2 (:477) and
        // `_sessionLoaded` flips in that block's `finally` (:786). Dispatching
        // into the window between them lets the turn start against an empty
        // in-memory history AND lets step 2's `_messages.value = loaded`
        // overwrite the just-appended user message — the exact race
        // `HeadlessChatRunner.prompt` closes with the same latch wait
        // ([fix/send-dispatch-race]). This entry drives the LIVE (screen-owned)
        // VM, so it cannot reuse that path; it uses the identical barrier:
        // OFF Main (the load resumes on Main.immediate — waiting on Main would
        // deadlock it) and bounded (an unbounded wait pins the RPC connection).
        val sessionReady = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            kotlinx.coroutines.withTimeoutOrNull(5000L) { vm.sessionLoaded.first { it } }
        }
        if (sessionReady == null) {
            throw RPCException(-32000, "session_not_loaded_in_5s: $sessionId")
        }
        val accepted = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            vm.sendMessage(text) != com.rikkaminis.app.ui.chat.SendAdmission.REJECTED
        }
        // A busy session may accept this prompt into its queue while the old
        // stream is being preempted; only the synchronous admission result can
        // distinguish that accepted message from a dropped send.
        val started = accepted
        return JSONObject().apply {
            put("ok", true)
            put("sessionId", sessionId)
            put("isStreaming", started && vm.contextPause.value == null)
            vm.contextPause.value?.let { pause ->
                put("status", "Paused")
                put("pauseReason", pause.reason)
                put("requiresUserAction", pauseRequiresAction(pause.reason))
            }
        }
    }

    suspend fun prompt(
        context: Context, params: JSONObject,
        // Internal callback only. Reserve the dispatch before the scheduler
        // creates its session and commits its own running marker.
        prepareScheduled: (suspend (java.util.UUID) -> Boolean)? = null,
        verifyCaller: (() -> Boolean)? = null,
    ): JSONObject {
        val text = params.optString("prompt", "").ifEmpty {
            throw RPCException(-32602, "Missing 'prompt' param")
        }
        val app = app(context)
        // Never associate a receipt with a transient drawer key. A promoted
        // draft has a real Room ID, and an unsent draft stays with the UI.
        val existingId = params.optString("sessionId", "").ifEmpty { null }
            ?.let(ChatViewModelStore::resolveSessionId)
        val parentId = (params.opt("parentSessionId") as? String)?.takeIf { it.isNotBlank() }
            ?.let(ChatViewModelStore::resolveSessionId)
        val mode = PromptDispatchMode(existingId, parentId)
        // Title at creation time (optional). A title set on the row suppresses
        // the auto-title generator (`title == "New Chat"` is its only trigger);
        // setting it after the first turn instead races that generator.
        val createdTitle = params.optString("title", "").trim().ifEmpty { null }
        // A duplicate or full queue must not leave an empty chat behind.
        val newSessionId = if (mode.createSession) java.util.UUID.randomUUID() else null
        val sessionId = existingId ?: requireNotNull(newSessionId).toString()

        val dispatchId = params.optString("dispatchId").takeIf { it.isNotBlank() && !params.isNull("dispatchId") }
            ?: java.util.UUID.randomUUID().toString()
        fun refusal(reason: String) = JSONObject().apply {
            put("sessionId", existingId.orEmpty())
            put("isNewSession", false)
            put("dispatchId", dispatchId)
            put("status", "Error")
            put("responseText", reason)
            put("userMessageId", JSONObject.NULL)
        }
        val parentRunId = (params.opt("parentRunId") as? String)?.takeIf { it.isNotBlank() }
        if (parentId != null && !com.rikkaminis.app.data.SubagentPrefs.isEnabled(context)) return refusal("subagent_disabled")
        DispatchTasks.begin(context, dispatchId, parentId, sessionId, mode.childDispatch, parentRunId, verifyCaller)?.let { return refusal(it) }
        val dispatch = mode.background(dispatchId,
            onEnterRun = { actualRun ->
                DispatchTasks.bindEnteredRun(context, id, sessionId, requireNotNull(userMessageId), actualRun, generation)
            }) { status ->
            DispatchTasks.finish(app, dispatchId, status, userMessageId, runId, assistantMessageId)
        }
        try {
            if (prepareScheduled != null) {
                if (!prepareScheduled(requireNotNull(newSessionId))) {
                    dispatch.finish("Cancelled")
                    return refusal("schedule_not_admitted")
                }
                dispatch.captureScheduledCeiling(sessionId)
            } else if (newSessionId != null) {
                HeadlessChatRunner.ensureSession(context, title = createdTitle, newSessionId = newSessionId)
            }
            if (newSessionId == null || prepareScheduled != null) {
                // Reject occupied sessions before changing their binding or staging files.
                val busy = withContext(Dispatchers.Main) {
                    ChatViewModelStore.peekViewModel(sessionId)?.backgroundRefusal()
                }
                if (busy != null) {
                    dispatch.finish("Error")
                    return refusal(busy)
                }
            }
            val modelEntryId = if (params.has("modelEntryId") && !params.isNull("modelEntryId")) params.optString("modelEntryId").ifEmpty { null } else null
            val modelGroupId = if (params.has("modelGroupId") && !params.isNull("modelGroupId")) params.optString("modelGroupId").ifEmpty { null } else null
            val overrideName = HeadlessChatRunner.applyModelOverride(context, sessionId, modelEntryId, modelGroupId)
            val attachments = parseAttachments(context, params)
            val wait = params.optBoolean("wait", false)
            val timeoutSec = params.optInt("waitTimeout", 600).coerceIn(1, 1800)
            val result = HeadlessChatRunner.prompt(
                context = context,
                sessionId = sessionId,
                text = text,
                attachments = attachments,
                thinkingLevel = parseThinkingLevel(params),
                wait = wait,
                timeoutMs = if (mode.childDispatch) minOf(timeoutSec * 1000L,
                    ParentRunDispatches.remainingMs(requireNotNull(parentId), parentRunId) ?: 0L)
                    else timeoutSec * 1000L,
                dispatch = dispatch,
            )
            // An admitted job owns its terminal update, including async dispatch
            // and a child still running after the caller's wait timed out.
            if (!dispatch.attached) dispatch.finish(result.status)
            if (result.timedOut) DispatchTasks.finish(
                app, dispatchId, "Timeout", dispatch.userMessageId, dispatch.runId,
            )
            val displayedModelName = overrideName ?: app.chatRepository.dao.getSession(sessionId)?.let { resolveDisplay(context, it.modelId) }
            return JSONObject().apply {
                put("sessionId", sessionId)
                put("isNewSession", mode.createSession)
                put("modelName", displayedModelName ?: JSONObject.NULL)
                put("status", result.status)
                put("prompt", text)
                put("responseText", result.responseText ?: JSONObject.NULL)
                put("dispatchId", dispatchId)
                put("userMessageId", dispatch.userMessageId ?: JSONObject.NULL)
                put("runId", dispatch.runId ?: JSONObject.NULL)
                put("assistantMessageId", dispatch.assistantMessageId ?: JSONObject.NULL)
                if (result.timedOut) put("timedOut", true)
                if (result.pauseReason != null) {
                    put("requiresUserAction", result.requiresUserAction)
                    put("pauseReason", result.pauseReason)
                }
            }
        } catch (e: Throwable) {
            if (!dispatch.attached) dispatch.finish(if (e is CancellationException) "Cancelled" else "Error")
            throw e
        }
    }

    suspend fun retry(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        val app = app(context)
        app.chatRepository.dao.getSession(sessionId)
            ?: throw RPCException(-32602, "Session not found")
        val messageId = if (params.has("messageId") && !params.isNull("messageId")) params.optString("messageId").ifEmpty { null } else null

        // Apply a model override only when the caller asked for one
        // ([dv25-A05] `applyModelOverride` no longer treats "no model passed" as
        // "apply the new-session default group" — a retry of a session the user
        // pinned keeps that pin; the runner reads the row's binding itself).
        val modelEntryId = if (params.has("modelEntryId") && !params.isNull("modelEntryId")) params.optString("modelEntryId").ifEmpty { null } else null
        val modelGroupId = if (params.has("modelGroupId") && !params.isNull("modelGroupId")) params.optString("modelGroupId").ifEmpty { null } else null
        val overrideName = HeadlessChatRunner.applyModelOverride(context, sessionId, modelEntryId, modelGroupId)

        val wait = params.optBoolean("wait", false)
        val timeoutSec = params.optInt("waitTimeout", 600).coerceIn(1, 1800)
        val result = HeadlessChatRunner.retry(
            context = context,
            sessionId = sessionId,
            messageId = messageId,
            wait = wait,
            timeoutMs = timeoutSec * 1000L,
        )
        val displayedModelName = overrideName
            ?: app.chatRepository.dao.getSession(sessionId)?.let { resolveDisplay(context, it.modelId) }
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("status", result.status)
            put("retriedMessageId", result.retriedMessageId ?: JSONObject.NULL)
            put("deletedMessageCount", result.deletedMessageCount)
            put("modelName", displayedModelName ?: JSONObject.NULL)
            put("responseText", result.responseText ?: JSONObject.NULL)
            if (result.timedOut) put("timedOut", true)
            if (result.pauseReason != null) {
                put("requiresUserAction", result.requiresUserAction)
                put("pauseReason", result.pauseReason)
            }
        }
    }

    /**
     * [T-android-rerun-from-tool-block-position] Drive the block-boundary
     * re-run headlessly (in-app trigger is a tool-bubble long-press). Needs
     * the UI assistant bubble id + the tool block's id (== tool_use id).
     */
    suspend fun rerunFromToolBlock(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        val assistantMessageId = params.optString("assistantMessageId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'assistantMessageId' param")
        }
        val blockId = params.optString("blockId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'blockId' param")
        }
        val app = app(context)
        app.chatRepository.dao.getSession(sessionId)
            ?: throw RPCException(-32602, "Session not found")
        val wait = params.optBoolean("wait", false)
        val timeoutSec = params.optInt("waitTimeout", 600).coerceIn(1, 1800)
        val result = HeadlessChatRunner.rerunFromToolBlock(
            context = context,
            sessionId = sessionId,
            assistantMessageId = assistantMessageId,
            blockId = blockId,
            wait = wait,
            timeoutMs = timeoutSec * 1000L,
        )
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("status", result.status)
            put("deletedMessageCount", result.deletedMessageCount)
            put("responseText", result.responseText ?: JSONObject.NULL)
            if (result.timedOut) put("timedOut", true)
            if (result.pauseReason != null) {
                put("requiresUserAction", result.requiresUserAction)
                put("pauseReason", result.pauseReason)
            }
        }
    }

    suspend fun status(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        val app = app(context)
        val s = app.chatRepository.dao.getSession(sessionId)
            ?: throw RPCException(-32602, "Session not found")
        val msgs = app.chatRepository.loadMessages(sessionId)
        val lastMsg = msgs.lastOrNull()
        // Read durable pause state without materialising a VM or resuming work.
        val pause = app.chatRepository.execution?.pause(sessionId)
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("title", s.title ?: JSONObject.NULL)
            put("modelName", resolveDisplay(context, s.modelId))
            put("isRunning", com.rikkaminis.app.service.SessionActivityTracker.isActive(sessionId))
            put("messageCount", msgs.size)
            put("lastMessageRole", lastMsg?.role ?: JSONObject.NULL)
            put("updatedAt", s.updatedAt)
            putContextPauseStatus(pause?.reason)
        }
    }

    suspend fun cancel(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        val wasRunning = HeadlessChatRunner.cancel(context, sessionId)
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("wasRunning", wasRunning)
            put("cancelled", wasRunning)
        }
    }

    /**
     * [T-android-thinking-level-arch] Switch the live session's bound model —
     * the same action as tapping a model in the in-app picker (calls
     * ChatViewModel.selectEntry). Use this (not chat.prompt's modelEntryId) to
     * test an in-session model switch: the thinking level is preserved, and the
     * response echoes the resolved model + the current thinking level so a caller
     * can assert cross-model transfer.
     */
    suspend fun selectModel(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        val entryId = params.optString("modelEntryId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'modelEntryId' param")
        }
        val (modelName, thinkingLevel) = HeadlessChatRunner.selectModel(context, sessionId, entryId)
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("modelEntryId", entryId)
            put("modelName", modelName)
            put("thinkingLevel", thinkingLevel)
        }
    }

    /**
     * Mirrors iOS `chat.compact.before` ([DebugRPCChat.compactBefore]).
     *
     * iOS supports two modes:
     *   - `includesBoundary=false` + `messageId` → fold history up to (but not
     *     including) that message; the boundary message itself is kept.
     *   - `includesBoundary=true` → compactAll semantics: fold the entire
     *     active range up to the anchor (last persisted active message).
     *
     * Android ChatViewModel currently only exposes the compactAll path
     * (`runCompactNow()`), so we accept `includesBoundary=true` and reject
     * the per-message variant with a typed error until [ChatViewModel] grows
     * a `compactBefore(messageId)` entrypoint. The wire format / return
     * shape matches iOS so cross-platform automation can use one harness.
     */
    suspend fun compactBefore(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        val app = app(context)
        app.chatRepository.dao.getSession(sessionId)
            ?: throw RPCException(-32602, "Session not found")
        val includesBoundary = params.optBoolean("includesBoundary", false)
        val messageId = if (params.has("messageId") && !params.isNull("messageId"))
            params.optString("messageId").ifEmpty { null } else null
        // includesBoundary=false requires an explicit boundary message id;
        // includesBoundary=true (compactAll semantics) ignores it. Mirrors
        // iOS chat.compact.before contract.
        if (!includesBoundary && messageId == null) {
            throw RPCException(-32602, "Missing 'messageId' param (required when includesBoundary=false)")
        }
        val waitTimeoutSec = params.optInt("waitTimeout", 120).coerceIn(1, 1800)
        val beforeMarkerCount = app.chatRepository.dao.listCompactMarkers(sessionId).size
        val result = HeadlessChatRunner.compact(
            context = context,
            sessionId = sessionId,
            wait = true,
            timeoutMs = waitTimeoutSec * 1000L,
            messageId = messageId,
            includesBoundary = includesBoundary,
        )
        val afterMarkers = app.chatRepository.dao.listCompactMarkers(sessionId)
        val latest = afterMarkers.maxByOrNull { it.createdAt }
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("messageId", messageId ?: JSONObject.NULL)
            put("includesBoundary", includesBoundary)
            put("beforeMarkerCount", beforeMarkerCount)
            put("afterMarkerCount", afterMarkers.size)
            put("wrote", afterMarkers.size > beforeMarkerCount)
            put("status", result.status)
            if (result.timedOut) put("timedOut", true)
            if (result.error != null) put("error", result.error)
            put("latestMarker", latest?.let { m ->
                JSONObject().apply {
                    put("id", m.id)
                    put("version", m.version)
                    put("anchorMessageId", m.lastCompactedMessageId ?: JSONObject.NULL)
                    put("summaryLength", m.summary.length)
                    put("compactedCount", m.compactedCount)
                    put("createdAt", m.createdAt)
                }
            } ?: JSONObject.NULL)
        }
    }

    /**
     * Mirrors iOS `chat.compact.markers.list` ([DebugRPCChat.compactMarkersList]).
     * Returns all markers oldest→newest with the fields a v2 marker actually
     * uses (anchorMessageId, version, summaryLength + summaryPreview).
     */
    suspend fun compactMarkersList(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        val app = app(context)
        app.chatRepository.dao.getSession(sessionId)
            ?: throw RPCException(-32602, "Session not found")
        val includeFullSummary = params.optBoolean("includeFullSummary", false)
        val markers = app.chatRepository.dao.listCompactMarkers(sessionId)
        val arr = org.json.JSONArray()
        for (m in markers) {
            val obj = JSONObject().apply {
                put("id", m.id)
                put("version", m.version)
                put("anchorMessageId", m.lastCompactedMessageId ?: JSONObject.NULL)
                put("firstKeptMessageId", m.firstKeptMessageId ?: JSONObject.NULL)
                put("summaryLength", m.summary.length)
                put("summaryPreview", m.summary.take(120))
                put("compactedCount", m.compactedCount)
                put("createdAt", m.createdAt)
                if (includeFullSummary) put("summary", m.summary)
            }
            arr.put(obj)
        }
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("count", arr.length())
            put("markers", arr)
        }
    }

    /**
     * Mirrors iOS `chat.compact.revert` ([DebugRPCChat.compactRevert]).
     * Removes the latest compact marker on the session. Refuses while a
     * stream or another compact is in flight (delegates to
     * [ChatViewModel.revertCompact] which handles the gating + system-info
     * notice).
     */
    suspend fun compactRevert(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        val app = app(context)
        app.chatRepository.dao.getSession(sessionId)
            ?: throw RPCException(-32602, "Session not found")
        val beforeMarkers = app.chatRepository.dao.listCompactMarkers(sessionId)
        val removed = beforeMarkers.maxByOrNull { it.createdAt }
        // ChatViewModel.revertCompact() does its DB delete in viewModelScope
        // .launch(IO) — fire-and-forget. We can't observe a completion flow
        // (no isReverting flag), so after kicking it off we poll the marker
        // list briefly until the count drops by one (or timeout).
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            HeadlessChatRunner.revertCompact(context, sessionId)
        }
        var afterMarkers = app.chatRepository.dao.listCompactMarkers(sessionId)
        val deadline = System.currentTimeMillis() + 5000L
        while (afterMarkers.size == beforeMarkers.size && System.currentTimeMillis() < deadline) {
            kotlinx.coroutines.delay(150L)
            afterMarkers = app.chatRepository.dao.listCompactMarkers(sessionId)
        }
        val newLatest = afterMarkers.maxByOrNull { it.createdAt }
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("beforeMarkerCount", beforeMarkers.size)
            put("afterMarkerCount", afterMarkers.size)
            put("removedMarkerId",
                if (afterMarkers.size < beforeMarkers.size) (removed?.id ?: JSONObject.NULL) else JSONObject.NULL)
            put("newLatestMarkerId", newLatest?.id ?: JSONObject.NULL)
        }
    }

    suspend fun delete(context: Context, params: JSONObject): JSONObject {
        val sessionId = params.optString("sessionId", "").ifEmpty {
            throw RPCException(-32602, "Missing 'sessionId' param")
        }
        if (!params.optBoolean("confirm", false)) {
            throw RPCException(-32602, "Pass confirm=true to delete a session")
        }
        val app = app(context)
        app.chatRepository.dao.getSession(sessionId)
            ?: throw RPCException(-32602, "Session not found")
        // Cancel any in-flight stream first so we don't leave a dangling job
        // writing into a deleted session row.
        HeadlessChatRunner.cancel(context, sessionId)
        app.chatRepository.deleteSession(sessionId)
        HeadlessChatRunner.forget(sessionId)
        // [audit-0909 T9-M1] Mirror the in-app delete path
        // (ChatHistoryDrawer.deleteSessionAndCleanup): release the cached
        // ChatViewModel (cancels its viewModelScope) and clear the session
        // badge. Without this the VM kept its scope alive for the whole
        // process lifetime and a deleted session could still be driven from
        // its screen.
        ChatViewModelStore.release(sessionId)
        SessionBadgeStore.clear(sessionId)
        return JSONObject().apply {
            put("sessionId", sessionId)
            put("deleted", true)
        }
    }

    /**
     * T9-L4: drop attachment blobs older than 24h before writing new ones.
     * [da1028-C] Delegates to the one shared pruner instead of keeping a second
     * hand-rolled copy of the same loop: two copies of the TTL/`isFile`/`<`
     * triple can drift apart silently (and did — the copy here and
     * `ui/components/pruneShareDir` were byte-identical only by luck).
     */
    private fun pruneStaleAttachments(dir: File) {
        com.rikkaminis.app.ui.components.pruneShareDir(dir)
    }

    private fun parseAttachments(context: Context, params: JSONObject): List<InputAttachment> {
        val arr = params.optJSONArray("attachments") ?: return emptyList()
        if (arr.length() == 0) return emptyList()
        val out = mutableListOf<InputAttachment>()
        val cacheDir = File(context.cacheDir, "rpc-attachments").also { it.mkdirs() }
        // T9-L4: nothing else ever deletes these blobs. `chat.prompt` writes one
        // file per attachment (MB-scale payloads are possible) and the
        // directory had no prune point at all, so a long-running harness grew
        // the cache without bound.
        pruneStaleAttachments(cacheDir)
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val name = obj.optString("name", "").ifEmpty { "attachment-$i" }
            val data = obj.optString("data", "")
            if (data.isEmpty()) continue
            val mime = obj.optString("mime", "").ifEmpty { guessMime(name) }
            val bytes = try {
                android.util.Base64.decode(data, android.util.Base64.NO_WRAP)
            } catch (_: Exception) { null } ?: continue
            // [audit-0917] Sanitize the RPC-supplied name before it reaches the
            // filesystem: a name carrying '/' or '..' escaped rpc-attachments
            // and could clobber arbitrary cache files. The display name stays
            // in `name`; only the on-disk basename is sanitized.
            val safeName = sanitizeAttachmentName(name)
            // [audit-0917] Uniqueness must not rest on System.currentTimeMillis()
            // alone: two attachments decoded in the same millisecond with the
            // same name resolved to one File and the second write silently
            // overwrote the first. A per-call counter + nanoTime suffix keeps
            // the names deterministic per call while making collisions
            // impossible inside the loop.
            val file = File(cacheDir, "${System.currentTimeMillis()}-${System.nanoTime()}-$i-$safeName")
            file.outputStream().use { it.write(bytes) }
            // Use FileProvider so the URI is consumable by Android components
            // (matches what the document/image pickers hand back to the app).
            val authority = context.packageName + ".fileprovider"
            val uri = try {
                FileProvider.getUriForFile(context, authority, file)
            } catch (_: Exception) {
                // Fall back to file:// (older code paths accept it; image
                // pipeline uses ContentResolver which copes with both).
                android.net.Uri.fromFile(file)
            }
            val kind = if (mime.startsWith("image/")) InputAttachment.Kind.IMAGE
                else InputAttachment.Kind.DOCUMENT
            out.add(InputAttachment(fileName = name, uri = uri, mimeType = mime, kind = kind))
        }
        return out
    }

    /**
     * [audit-0917] Reduce an RPC-supplied attachment name to a safe basename.
     * Strips any directory component (`../x`, `a/b`), rejects `.`/`..`, and
     * drops characters that are illegal or risky in a filename. Falls back to
     * "attachment" so the caller always gets a non-empty basename.
     */
    private fun sanitizeAttachmentName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base
            .map { c -> if (c.isLetterOrDigit() || c in "-._ " || c.code > 127) c else '_' }
            .joinToString("")
            .trim()
        return cleaned.takeIf { it.isNotEmpty() && it != "." && it != ".." } ?: "attachment"
    }

    /**
     * Map the RPC `thinkingLevel` string ("off"/"low"/"medium"/"high"/"xhigh")
     * to the [ThinkingLevel] enum. Unknown values raise -32602 so callers
     * notice typos rather than silently falling back to OFF. Returns null when
     * the param was omitted, signaling "leave the VM's existing level alone".
     */
    private fun parseThinkingLevel(params: JSONObject): ThinkingLevel? {
        if (!params.has("thinkingLevel") || params.isNull("thinkingLevel")) return null
        val raw = params.optString("thinkingLevel", "").trim().lowercase()
        if (raw.isEmpty()) return null
        return when (raw) {
            "off" -> ThinkingLevel.OFF
            "low" -> ThinkingLevel.LOW
            "medium" -> ThinkingLevel.MEDIUM
            "high" -> ThinkingLevel.HIGH
            "xhigh" -> ThinkingLevel.XHIGH
            // [T-android-thinking-level-arch] MAX/ULTRA are now distinct tiers.
            // "max" previously aliased XHIGH (when XHIGH's label was "Max"); it
            // now maps to the real MAX tier.
            "max" -> ThinkingLevel.MAX
            "ultra" -> ThinkingLevel.ULTRA
            // [T-thinking-auto-level] vendor-default choice ("let the model decide").
            "auto" -> ThinkingLevel.AUTO
            else -> throw RPCException(-32602, "Invalid thinkingLevel: $raw (expected off/low/medium/high/xhigh/max/ultra/auto)")
        }
    }

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "pdf" -> "application/pdf"
            "txt", "log", "md" -> "text/plain"
            "json" -> "application/json"
            else -> "application/octet-stream"
        }
    }

    private fun resolveDisplay(context: Context, modelId: String): String {
        // Single-sourced [da1032-B]: the predicate that decides what a model
        // reference means must not exist twice. This used to be a local copy
        // with the bare-id predicate only, so a composite entry id
        // (`providerInstanceId:modelId`, which chat.sessions.create / .update
        // accept) resolved to the raw id here while `chat.sessions.get`
        // resolved the display name — same session, two answers.
        return ChatDebugMethods.resolveModelDisplay(app(context).providerRepository, modelId)
    }
}

/** Additive RPC metadata: an inactive paused run is not a completed reply. */
internal fun JSONObject.putContextPauseStatus(reason: String?): JSONObject = apply {
    if (reason != null && !optBoolean("isRunning", false)) {
        put("status", "Paused")
        put("pauseReason", reason)
        put("requiresUserAction", pauseRequiresAction(reason))
    }
}
