package com.rikkaminis.app.sandbox.offload

import android.content.Context
import android.os.SystemClock
import com.rikkaminis.app.MinisApp
import com.rikkaminis.app.data.SessionHistoryCleanup
import com.rikkaminis.app.data.SessionHistoryMetadata
import com.rikkaminis.app.data.SessionHistoryPolicy
import com.rikkaminis.app.data.SessionHistoryReceipts
import com.rikkaminis.app.data.historyWorkerProtection
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.storage.SessionHistoryFiles
import com.rikkaminis.app.sandbox.ExecutionCoordinator
import com.rikkaminis.app.sandbox.NativeOffloadRequest
import com.rikkaminis.app.sandbox.SessionHistoryFileDelegate
import com.rikkaminis.app.sandbox.TerminalSession
import com.rikkaminis.app.ui.chat.ChatViewModelStore
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Main-process adapter for `candidates` / `delete`. Available by default: no
 * permission switch, consent token or confirmation hop is consulted here, and
 * the DEBUG-only `chat.delete` RPC is not involved.
 *
 * Protection is answered from each owner's own live map at call time, so a
 * closed chat / stopped shell does not freeze its session forever, while a
 * live one does protect it. The per-sid lease from [SessionHistoryGate] is what
 * closes the "cold when checked, opened while deleting" window.
 */
internal class SessionHistoryAccess(private val context: Context, private val repo: ChatRepository) {
    private val app get() = context.applicationContext as MinisApp
    private val gate get() = ChatViewModelStore.historyGate

    /** One staging walk per request: identity only, never request/stream bodies. */
    private class WorkerSnapshot(val pending: Set<String>, val unattributable: Int)

    private fun workerSnapshot(): WorkerSnapshot {
        val root = File(context.cacheDir, StreamOwnership.STAGING_ROOT)
        if (!Files.exists(root.toPath(), NOFOLLOW_LINKS)) return WorkerSnapshot(emptySet(), 0)
        if (Files.isSymbolicLink(root.toPath()) || !root.isDirectory) return WorkerSnapshot(setOf("*"), 1)
        val dirs = root.listFiles() ?: return WorkerSnapshot(setOf("*"), 1)
        val pending = mutableSetOf<String>()
        var unattributable = 0
        for (dir in dirs) {
            if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) continue
            val runId = ModelExecutionDispatcher.runIdOf(dir)
            // Positive-exit evidence, not an active-request counter: this process
            // no longer owns it, the worker cannot still write, its pid is not
            // ALIVE-or-UNKNOWN, and the run reached a terminal marker.
            val quiet = !StreamOwnership.isLive(dir) &&
                !ModelExecutionRunDir.workerMayWrite(dir, runId) &&
                ModelExecutionRunDir.probeLiveness(dir, runId) != ModelExecutionRunDir.WorkerLiveness.UNKNOWN &&
                ModelExecutionRunDir.terminalPresent(dir)
            val meta = TranscriptCommit.readMeta(dir)
            if (meta == null || !SessionHistoryPolicy.validId(meta.sessionId)) {
                // Identity writes may fail without stopping the worker. Missing
                // attribution is UNKNOWN, not proof that no target is owned.
                if (!quiet) unattributable++
            }
            historyWorkerProtection(meta?.sessionId, quiet, TranscriptCommit.isCommitted(dir))?.let(pending::add)
        }
        return WorkerSnapshot(pending, unattributable)
    }

    private fun runtimeProtection(id: String, caller: String?, ownLease: Boolean, workers: WorkerSnapshot): String? {
        if (caller == id) return "calling_session"
        ChatViewModelStore.historyProtection(id)?.let { reason ->
            if (!(ownLease && reason == "deletion_in_progress")) return reason
        }
        val concurrency = com.rikkaminis.app.service.SessionConcurrencyManager
        if (id in concurrency.runningSessions.value || id in concurrency.suspendedSessions.value) return "running_or_queued"
        if (id in com.rikkaminis.app.data.ComposerDraftStore.activeDraftIds(context)) return "draft"
        if (ExecutionCoordinator.hasLiveShell(id)) return "live_shell"
        if (TerminalSession.hasLiveTerminal(id)) return "live_terminal"
        if (app.existingSharedBrowserPool?.hasActiveWorkFor(id) == true) return "browser_download_in_flight"
        if (id in workers.pending || "*" in workers.pending) return "pending_stream_or_recovery"
        return null
    }

    suspend fun candidates(args: OffloadArgs, request: NativeOffloadRequest): JSONObject {
        val now = System.currentTimeMillis()
        val workers = workerSnapshot()
        val all = repo.historyMetadata()
        val reasons = linkedMapOf<String, Int>()
        val eligible = all.filter { row ->
            val reason = SessionHistoryPolicy.protection(row, now) ?: runtimeProtection(row.id, request.sessionId, false, workers)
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
            .put("protection_counts", JSONObject(reasons as Map<*, *>))
            .put("unattributable_worker_dirs", workers.unattributable)
            .put("count", page.size).put("has_more", hasMore).put("dynamic_snapshot", true)
            .put("next_cursor", if (hasMore) page.last().let { SessionHistoryPolicy.Cursor(it.lockActivity, it.id).encode() } else JSONObject.NULL)
            .put("sessions", JSONArray().apply { page.forEach { put(metadataJson(it)) } })
    }

    private fun metadataJson(m: SessionHistoryMetadata) = JSONObject().put("session_id", m.id)
        .put("title", m.title ?: JSONObject.NULL).put("created_at_ms", m.createdAt)
        .put("last_chat_activity_at_ms", m.messageActivity ?: JSONObject.NULL)
        .put("last_touched_at_ms", m.lockActivity)
        .put("protected_until_ms", m.lockActivity + SessionHistoryPolicy.PROTECTION_MS)
        .put("pinned", m.pinned).put("message_count", m.messageCount)

    suspend fun delete(ids: List<String>, dryRun: Boolean, request: NativeOffloadRequest,
        cancelled: () -> Boolean): List<SessionHistoryCleanup.Result> = withContext(Dispatchers.IO) {
        val delegate = SessionHistoryFileDelegate(context)
        // Preflight BEFORE any DB work: an unusable PRoot launcher must refuse
        // every target, never leave "messages deleted, files orphaned".
        if (!dryRun && !delegate.healthy()) {
            return@withContext ids.map { SessionHistoryCleanup.Result(it, "skipped", "file_delegate_unavailable") }
        }
        val workers = workerSnapshot()
        val ports = object : SessionHistoryCleanup.Ports {
            override fun acquire(id: String) = ChatViewModelStore.acquireHistoryDeletion(id)
            override suspend fun metadata(id: String) = repo.historyMetadata(id).singleOrNull()
            override suspend fun protection(id: String): String? =
                runtimeProtection(id, request.sessionId, ownLease = true, workers = workers)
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
        // Shared rootfs lifecycle lock: a reset/repair must not delete the tree
        // under the delegate's process.
        com.rikkaminis.app.sandbox.RootfsManager.getInstance(context).runBootTransaction {
            SessionHistoryCleanup(ports, SessionHistoryReceipts(File(context.filesDir, "history-cleanup-receipts")),
                System::currentTimeMillis, SystemClock::elapsedRealtime).run(ids, dryRun, 300_000L, cancelled)
        }
    }
}
