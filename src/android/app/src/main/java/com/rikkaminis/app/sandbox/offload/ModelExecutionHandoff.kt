package com.rikkaminis.app.sandbox.offload

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/** Shared by client publication and the worker's LAST reap check. Never unlink this lock file. */
object ModelExecutionHandoff {
    private const val LOCK = ".dispatch-reap.lock"
    const val CLAIM = "worker.claim"
    const val LEASE = "dispatch.lease"

    // POSIX locks are process-scoped: closing ANY fd for this inode can drop
    // another thread's lock. Keep one open channel per root and a local held bit.
    private class Entry(val file: RandomAccessFile, var held: Boolean = false)
    private val entries = mutableMapOf<String, Entry>()

    class Lease internal constructor(private val release: () -> Unit) : Closeable {
        override fun close() = release()
    }

    /** Nonblocking: a busy/unsupported lock is NOT permission to kill or publish. */
    fun tryLock(root: File): Lease? = synchronized(entries) {
        if (!root.isDirectory) return null
        val key = root.canonicalPath
        val entry = entries.getOrPut(key) { Entry(RandomAccessFile(File(root, LOCK), "rw")) }
        if (entry.held) return null
        val lock = try { entry.file.channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            ?: return null
        entry.held = true
        var closed = false
        Lease {
            synchronized(entries) {
                if (!closed) {
                    closed = true
                    try { lock.release() } finally { entry.held = false }
                }
            }
        }
    }

    /** Persistent one-owner claim. Never take over a dead owner's run (provider may have executed). */
    fun tryClaim(dir: File): Boolean {
        if (!dir.isDirectory || !File(dir, ModelExecutionMailbox.FILE_REQUEST).isFile || stopped(dir)) return false
        if (!File(dir, CLAIM).createNewFile()) return false
        return !stopped(dir)
    }

    fun stopped(dir: File): Boolean =
        File(dir, ModelExecutionMailbox.FILE_CANCEL).exists() ||
            File(dir, ModelExecutionMailbox.FILE_RESULT).exists() ||
            ModelExecutionRunDir.terminalPresent(dir)

    /** Called under the publication lock, BEFORE startService, using a cross-process monotonic clock. */
    fun publishLease(dir: File, deadlineMs: Long) {
        File(dir, LEASE).writeText(deadlineMs.toString())
    }

    /** Under the SAME lock held until process death. Unknown listing/read => defer, not kill. */
    fun hasUnacceptedRun(root: File, nowMs: Long): Boolean {
        val children = root.listFiles() ?: return true
        return children.any { dir ->
            if (!dir.isDirectory || stopped(dir)) return@any false
            val lease = File(dir, LEASE)
            if (!lease.isFile) return@any false // unpublished staging is protected by the publication lock
            val deadline = lease.readText().trim().toLongOrNull() ?: return@any true
            nowMs <= deadline && !accepted(dir)
        }
    }

    /** A claim, startService return, /proc lookup or worker.ready alone is NOT acceptance. */
    fun accepted(dir: File): Boolean =
        ModelExecutionRunDir.readWorkerRef(dir, dir.name.removePrefix("run-")) != null &&
            File(dir, CLAIM).isFile && ModelExecutionRunDir.beatAlive(dir)
}

/** Immutable per-logical-request settings snapshot; same budget across a recovery and typed retries. */
class ModelServiceAcceptBudget(val timeoutMs: Long, private val nowMs: () -> Long) {
    private val startedMs = nowMs()
    val deadlineMs: Long = startedMs + timeoutMs
    private var redispatched = false
    private var acceptedRun: String? = null
    enum class Action { WAIT, ACCEPTED, REDISPATCH, EXPIRED, FINISHED }

    fun elapsedMs(): Long = (nowMs() - startedMs).coerceAtLeast(0)
    fun expired(): Boolean = nowMs() >= deadlineMs
    fun redispatches(): Int = if (redispatched) 1 else 0

    /** Caller checks cancellation first and re-reads evidence at each boundary, before this decision. */
    fun decide(run: String, finished: Boolean, accepted: Boolean, hasOutput: Boolean): Action {
        if (finished) return Action.FINISHED
        if (accepted || hasOutput) acceptedRun = run
        if (acceptedRun == run) return Action.ACCEPTED
        if (expired()) return Action.EXPIRED
        if (!redispatched && elapsedMs() >= timeoutMs / 2) {
            redispatched = true
            return Action.REDISPATCH
        }
        return Action.WAIT
    }
}
