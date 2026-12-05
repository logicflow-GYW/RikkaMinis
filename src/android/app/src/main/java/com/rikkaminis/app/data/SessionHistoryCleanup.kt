package com.rikkaminis.app.data

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Host-private intents, not approval tokens; no message text or credentials. */
class SessionHistoryReceipts(root: File) {
    private val root = root.canonicalFile
    data class Receipt(val id: String, val stage: String, val dbDeleted: Boolean,
        val files: String, val cleanup: String, val updatedAt: Long)

    private fun directory() {
        if (!root.exists()) check(root.mkdirs() || root.isDirectory)
        check(!Files.isSymbolicLink(root.toPath()) && root.canonicalFile == root.absoluteFile) { "Unsafe receipt directory" }
    }
    fun read(id: String): Receipt? {
        require(SessionHistoryPolicy.validId(id))
        directory()
        val f = File(root, "$id.json")
        if (!Files.exists(f.toPath(), NOFOLLOW_LINKS)) return null
        check(!Files.isSymbolicLink(f.toPath()) && f.isFile && f.length() in 1..4096) { "Unsafe receipt" }
        val obj = JSONObject(f.readText())
        check(obj.getInt("version") == 1 && obj.getString("id") == id) { "Invalid receipt identity" }
        val stage = obj.getString("stage")
        check(stage in setOf("prepared", "committed", "partial", "done")) { "Invalid receipt phase" }
        return Receipt(id, stage, obj.getBoolean("db_deleted"), obj.getString("files"),
            obj.getString("cleanup"), obj.getLong("updated_at"))
    }
    fun write(receipt: Receipt) {
        require(SessionHistoryPolicy.validId(receipt.id))
        directory()
        val f = File(root, "${receipt.id}.json")
        check(!Files.isSymbolicLink(f.toPath()))
        val tmp = File.createTempFile("intent-", ".tmp", root)
        try {
            val bytes = JSONObject().put("version", 1).put("id", receipt.id).put("stage", receipt.stage)
                .put("db_deleted", receipt.dbDeleted).put("files", receipt.files)
                .put("cleanup", receipt.cleanup).put("updated_at", receipt.updatedAt).toString().toByteArray()
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            Files.move(tmp.toPath(), f.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp.toPath()) }
    }
    /** Completed IDs expire after 30 days. Incomplete intents never expire here. */
    fun prune(now: Long) {
        directory()
        val names = root.listFiles() ?: error("Receipt directory unreadable")
        for (file in names) {
            if (!file.name.endsWith(".json")) continue
            val id = file.name.removeSuffix(".json")
            if (!SessionHistoryPolicy.validId(id)) continue
            val receipt = read(id) ?: continue
            if (receipt.stage == "done" && receipt.updatedAt > 0 && receipt.updatedAt <= now - 30L * 24 * 60 * 60 * 1000)
                Files.deleteIfExists(file.toPath())
        }
    }
}

/** Finite per-target workflow; the Android adapter owns real resources, not this test seam. */
class SessionHistoryCleanup(
    private val ports: Ports,
    private val receipts: SessionHistoryReceipts,
    private val wall: () -> Long,
    private val elapsed: () -> Long,
) {
    interface Ports {
        fun acquire(id: String): AutoCloseable?
        suspend fun metadata(id: String): SessionHistoryMetadata?
        suspend fun protection(id: String): String?
        fun prepareFiles(id: String): Any
        suspend fun deleteDatabase(id: String, invocationTime: Long): String?
        fun databaseCommitted(id: String)
        suspend fun deleteFiles(plan: Any): Boolean
        suspend fun cleanup(id: String): Map<String, Boolean>
        fun invalidate()
    }
    data class Result(val id: String, val status: String, val reason: String? = null,
        val dbDeleted: Boolean = false, val files: String = "not_started", val sessionCleanup: String = "not_started")

    suspend fun run(ids: List<String>, dryRun: Boolean,
        maxDurationMs: Long = 300_000L, cancelled: () -> Boolean): List<Result> {
        require(ids.isNotEmpty() && ids.all(SessionHistoryPolicy::validId) && ids.distinct().size == ids.size)
        val now = wall()
        val elapsedStart = elapsed()
        val clock = SessionHistoryClock(now, elapsedStart)
        val results = arrayListOf<Result>()
        if (!dryRun) receipts.prune(now)
        for (id in ids) {
            if (cancelled() || !clock.unchanged(wall(), elapsed())) {
                results.add(Result(id, "skipped", if (cancelled()) "cancelled" else "clock_changed"))
                continue
            }
            // The batch holds the rootfs lifecycle lock, so it must be bounded:
            // an unbounded 100-target run would block boot/rootfs work.
            if (elapsed() - elapsedStart > maxDurationMs) {
                results.add(Result(id, "skipped", "batch_deadline"))
                continue
            }
            val lease = ports.acquire(id)
            if (lease == null) { results.add(Result(id, "skipped", "runtime_busy_or_unknown")); continue }
            try {
                results.add(target(id, dryRun, now, clock, cancelled))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // Read the durable phase, not an optimistic local boolean.
                val saved = runCatching { receipts.read(id) }.getOrNull()
                results.add(Result(id, if (saved?.dbDeleted == true || saved?.stage == "prepared") "partial" else "failed",
                    "operation_failed_check_receipt", saved?.dbDeleted == true, saved?.files ?: "unknown", saved?.cleanup ?: "unknown"))
            } finally { lease.close() }
        }
        return results
    }

    private suspend fun target(id: String, dryRun: Boolean, now: Long, clock: SessionHistoryClock,
        cancelled: () -> Boolean): Result {
        ports.protection(id)?.let { return Result(id, "skipped", it) }
        val meta = ports.metadata(id)
        val prior = if (dryRun) null else receipts.read(id)
        if (meta == null && prior == null) return Result(id, "already_absent")
        if (meta == null && prior?.stage == "done") return Result(id, "already_absent", dbDeleted = true,
            files = prior.files, sessionCleanup = prior.cleanup)
        if (meta != null) SessionHistoryPolicy.protection(meta, now)?.let { return Result(id, "skipped", it) }
        val plan = try { ports.prepareFiles(id) } catch (_: Exception) { return Result(id, "skipped", "unsafe_files") }
        if (dryRun) return Result(id, "eligible", files = "not_started")
        if (cancelled() || !clock.unchanged(wall(), elapsed())) return Result(id, "skipped", "cancelled_or_clock_changed")
        // Recheck after file qualification, before both the intent and DB transaction.
        ports.protection(id)?.let { return Result(id, "skipped", it) }
        receipts.write(SessionHistoryReceipts.Receipt(id, "prepared", false, "not_started", "not_started", wall()))
        if (meta != null) {
            val refused = ports.deleteDatabase(id, now)
            if (refused != null && refused != "already_absent") return Result(id, "skipped", refused)
        }
        ports.databaseCommitted(id)
        try {
            receipts.write(SessionHistoryReceipts.Receipt(id, "committed", true, "not_started", "not_started", wall()))
            val cleanup = try { ports.cleanup(id) } catch (_: Exception) { mapOf("hook" to false) }
            val cleanupState = if (cleanup.isNotEmpty() && cleanup.values.all { it }) "done" else "partial"
            val files = if (cancelled()) "not_started" else try {
                if (ports.deleteFiles(plan)) "deleted" else "partial"
            } catch (_: Exception) { "partial" }
            val complete = files == "deleted" && cleanupState == "done"
            receipts.write(SessionHistoryReceipts.Receipt(id, if (complete) "done" else "partial", true, files, cleanupState, wall()))
            return Result(id, if (complete) "deleted" else "partial", dbDeleted = true, files = files, sessionCleanup = cleanupState)
        } finally { ports.invalidate() }
    }
}
