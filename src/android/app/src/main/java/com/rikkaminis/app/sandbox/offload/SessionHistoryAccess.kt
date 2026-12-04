package com.rikkaminis.app.sandbox.offload

import android.content.Context
import android.os.SystemClock
import com.rikkaminis.app.data.SessionHistoryCleanup
import com.rikkaminis.app.data.SessionHistoryMetadata
import com.rikkaminis.app.data.SessionHistoryPolicy
import com.rikkaminis.app.data.SessionHistoryReceipts
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.storage.SessionHistoryFiles
import com.rikkaminis.app.sandbox.NativeOffloadRequest
import com.rikkaminis.app.sandbox.SessionHistoryFileDelegate
import com.rikkaminis.app.ui.chat.ChatViewModelStore
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Main-process adapter. No permissions/consent switches and no debug RPC mutation. */
internal class SessionHistoryAccess(private val context: Context, private val repo: ChatRepository) {
    private val gate get() = ChatViewModelStore.historyGate

    private fun runtimeProtection(id: String, caller: String?, ownDeletionLease: Boolean = false): String? {
        if (caller == id) return "calling_session"
        ChatViewModelStore.historyProtection(id)?.let {
            if (!(ownDeletionLease && it == "deletion_in_progress")) return it
        }
        val concurrency = com.rikkaminis.app.service.SessionConcurrencyManager
        if (id in concurrency.runningSessions.value || id in concurrency.suspendedSessions.value) return "running_or_queued"
        if (id in com.rikkaminis.app.data.ComposerDraftStore.activeDraftIds(context)) return "draft"
        return stagingProtection(id)
    }

    /** Inspect identity/ownership only, never request/stream bodies or the whole cache tree. */
    private fun stagingProtection(id: String): String? {
        val root = File(context.cacheDir, StreamOwnership.STAGING_ROOT)
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) return null
        if (Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return "worker_state_unknown"
        val dirs = root.listFiles() ?: return "worker_state_unknown"
        for (dir in dirs) {
            if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return "worker_state_unknown"
            val runId = ModelExecutionDispatcher.runIdOf(dir)
            val noWriter = !StreamOwnership.isLive(dir) &&
                ModelExecutionRunDir.terminalPresent(dir) &&
                !ModelExecutionRunDir.workerMayWrite(dir, runId) &&
                ModelExecutionRunDir.probeLiveness(dir, runId) != ModelExecutionRunDir.WorkerLiveness.UNKNOWN
            val metaFile = File(dir, TranscriptCommit.FILE_META)
            val meta = TranscriptCommit.readMeta(dir)
            if (meta == null) {
                // A non-chat terminal has no session meta and cannot append a
                // transcript. Everything else unknown must be kept.
                if (!metaFile.exists() && noWriter) continue
                return "worker_state_unknown"
            }
            if (meta.sessionId == id && (!noWriter || !TranscriptCommit.isCommitted(dir)))
                return "pending_stream_or_recovery"
        }
        return null
    }

    suspend fun candidates(args: OffloadArgs, request: NativeOffloadRequest): JSONObject {
        val now = System.currentTimeMillis()
        val all = repo.historyMetadata()
        val reasons = linkedMapOf<String, Int>()
        val eligible = all.filter { row ->
            val reason = SessionHistoryPolicy.protection(row, now) ?: runtimeProtection(row.id, request.sessionId)
            if (reason != null) reasons[reason] = (reasons[reason] ?: 0) + 1
            reason == null
        }
        val cursor = args.get("cursor")?.let { SessionHistoryPolicy.Cursor.decode(it) }
        val limit = args.get("limit")?.toInt() ?: 100
        val window = SessionHistoryPolicy.page(eligible, cursor, limit)
        val page = window.take(limit)
        val hasMore = window.size > limit
        return JSONObject().put("protection_hours", 168).put("evaluated_at_ms", now)
            .put("total_sessions", all.size).put("total_candidates", eligible.size)
            .put("protection_counts", JSONObject(reasons as Map<*, *>)).put("count", page.size)
            .put("has_more", hasMore).put("dynamic_snapshot", true)
            .put("next_cursor", if (hasMore) page.last().let { SessionHistoryPolicy.Cursor(it.lockActivity, it.id).encode() } else JSONObject.NULL)
            .put("sessions", JSONArray().apply { page.forEach { put(metadataJson(it)) } })
    }

    private fun metadataJson(m: SessionHistoryMetadata) = JSONObject().put("session_id", m.id)
        .put("title", m.title ?: JSONObject.NULL).put("created_at_ms", m.createdAt)
        .put("last_chat_activity_at_ms", m.messageActivity ?: JSONObject.NULL)
        .put("last_touched_at_ms", m.lockActivity).put("protected_until_ms", m.lockActivity + SessionHistoryPolicy.PROTECTION_MS)
        .put("pinned", m.pinned).put("message_count", m.messageCount)

    suspend fun delete(ids: List<String>, dryRun: Boolean, request: NativeOffloadRequest,
        cancelled: () -> Boolean): List<SessionHistoryCleanup.Result> {
        val delegate = SessionHistoryFileDelegate(context)
        val ports = object : SessionHistoryCleanup.Ports {
            override fun acquire(id: String) = ChatViewModelStore.acquireHistoryDeletion(id)
            override suspend fun metadata(id: String) = repo.historyMetadata(id).singleOrNull()
            override suspend fun protection(id: String): String? = runtimeProtection(id, request.sessionId, ownDeletionLease = true)
            override fun prepareFiles(id: String): Any = delegate.prepare(id)
            override suspend fun deleteDatabase(id: String, invocationTime: Long) = repo.deleteColdHistory(id, invocationTime)
            override fun databaseCommitted(id: String) { gate.committed(id) }
            override suspend fun deleteFiles(plan: Any) = withContext(Dispatchers.IO) {
                delegate.delete(plan as SessionHistoryFiles.Plan)
            }
            override suspend fun cleanup(id: String): Map<String, Boolean> {
                val result = repo.cleanupHistorySession(id).toMutableMap()
                // debug-ok: release CLI already uses this shared runner; forget only drops the cold cache, never executes debug RPC.
                result["headless_cache"] = runCatching { com.rikkaminis.app.debug.HeadlessChatRunner.forget(id) }.isSuccess
                result["view_model"] = runCatching { withContext(Dispatchers.Main) { ChatViewModelStore.release(id) } }.isSuccess
                result["badge_final"] = runCatching { com.rikkaminis.app.service.SessionBadgeStore.clear(id) }.isSuccess
                return result
            }
            override fun invalidate() { com.rikkaminis.app.ui.settings.invalidateStorageSnapshot() }
        }
        return com.rikkaminis.app.sandbox.RootfsManager.getInstance(context).runBootTransaction {
            SessionHistoryCleanup(ports, SessionHistoryReceipts(File(context.filesDir, "history-cleanup-receipts")),
                System::currentTimeMillis, SystemClock::elapsedRealtime).run(ids, dryRun, 300_000L, cancelled)
        }
    }
}
