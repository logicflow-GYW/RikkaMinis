package com.rikkaminis.app.data

import java.util.Base64
import java.util.UUID
import kotlin.math.abs

/** Metadata only: never carries message bodies, previews or model credentials. */
data class SessionHistoryMetadata(
    val id: String,
    val title: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val messageActivity: Long?,
    val compactActivity: Long?,
    val messageCount: Int,
    val pinned: Boolean,
    val invalidTimes: Boolean = false,
    val shortcutReference: Boolean = false,
) {
    val lockActivity: Long get() = maxOf(createdAt, updatedAt, messageActivity ?: createdAt, compactActivity ?: createdAt)
}

object SessionHistoryPolicy {
    const val PROTECTION_MS = 168L * 60 * 60 * 1000
    private val uuid = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    fun validId(id: String): Boolean = uuid.matches(id) && runCatching { UUID.fromString(id) }.isSuccess

    /** No trimming empty fields, prefixes or paths into destructive authority. */
    fun ids(value: String): List<String> {
        val ids = value.split(',')
        require(ids.isNotEmpty() && ids.all(::validId)) { "--ids requires comma-separated full UUIDs; empty items are forbidden" }
        require(ids.size <= 100) { "At most 100 explicit IDs per call; use several batches" }
        return ids.map { it.lowercase(java.util.Locale.ROOT) }.distinct()
    }

    fun protection(meta: SessionHistoryMetadata, invocationTime: Long): String? = when {
        !validId(meta.id) -> "invalid_session_id"
        meta.pinned -> "pinned"
        meta.shortcutReference -> "referenced_by_shortcut"
        invocationTime <= PROTECTION_MS || meta.invalidTimes ||
            listOfNotNull(meta.createdAt, meta.updatedAt, meta.messageActivity, meta.compactActivity)
                .any { it <= 0L || it > invocationTime } -> "invalid_or_future_time"
        meta.lockActivity >= invocationTime - PROTECTION_MS -> "recent_activity"
        else -> null
    }

    data class Cursor(val activity: Long, val id: String) {
        fun encode(): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("1|$activity|$id".toByteArray(Charsets.UTF_8))
        companion object {
            fun decode(value: String): Cursor {
                require(value.length <= 160) { "Invalid cursor" }
                val fields = runCatching { String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8).split('|') }
                    .getOrElse { throw IllegalArgumentException("Invalid cursor") }
                require(fields.size == 3 && fields[0] == "1" && validId(fields[2])) { "Invalid cursor" }
                val activity = fields[1].toLongOrNull() ?: throw IllegalArgumentException("Invalid cursor")
                require(activity > 0) { "Invalid cursor" }
                return Cursor(activity, fields[2])
            }
        }
    }

    /** Dynamic keyset, not an authorization snapshot. Ties are ordered by the full ID. */
    fun page(rows: List<SessionHistoryMetadata>, cursor: Cursor?, limit: Int): List<SessionHistoryMetadata> {
        require(limit in 1..100)
        return rows.asSequence().filter { cursor == null || it.lockActivity > cursor.activity ||
            (it.lockActivity == cursor.activity && it.id > cursor.id) }
            .sortedWith(compareBy<SessionHistoryMetadata> { it.lockActivity }.thenBy { it.id })
            .take(limit + 1).toList()
    }
}

/** Wall clock cannot broaden an in-flight batch. It is not an external trusted clock. */
class SessionHistoryClock(private val wallStart: Long, private val elapsedStart: Long) {
    private var lastWall = wallStart
    fun unchanged(wall: Long, elapsed: Long): Boolean {
        val ok = wall >= lastWall && elapsed >= elapsedStart && wall >= wallStart &&
            abs((wall - wallStart) - (elapsed - elapsedStart)) <= 2_000L
        if (ok) lastWall = wall
        return ok
    }
}

/**
 * Per-session mutual exclusion between "delete this session" and "start using
 * this session", evaluated in ONE monitor (ChatViewModelStore in production) —
 * no read-boolean-then-create window.
 *
 * Deliberately NOT an ownership ledger: whether a shell/PTY/VM/browser still
 * exists is answered by that owner's own live map (see [SessionHistoryLive]),
 * so a released VM or a stopped shell does not freeze its session forever.
 * Two entries only: the ids being deleted right now, and the ids already
 * committed in this process (a late reopen must not resurrect a row the DB no
 * longer has, and must not recreate the owned tree we just removed).
 *
 * Not a global writer barrier and not a historical-GC eligibility proof.
 */
class SessionHistoryGate(private val monitor: Any) {
    private val deleting = mutableSetOf<String>()
    private val deleted = mutableSetOf<String>()

    fun admit(id: String?, kind: String): Boolean = synchronized(monitor) {
        // [kind] is used by call sites for readable refusals; the decision is
        // per sid. An unbound PTY (null) binds only the shared PRoot mount
        // table, never a minis-sessions/<sid> tree, so it cannot hold a target.
        id == null || (id !in deleting && id !in deleted)
    }

    fun available(id: String): Boolean = synchronized(monitor) { id !in deleting && id !in deleted }
    fun reason(id: String): String? = synchronized(monitor) {
        if (id in deleting) "deletion_in_progress" else null
    }

    /**
     * Only [deleting] refuses a lease. A [deleted] tombstone blocks ADMISSION
     * (a late reopen must not resurrect the row) but must not block residual
     * retry: after a committed delete whose file pass failed, re-running the
     * same explicit id is how the intent converges, and it creates no owner.
     */
    fun acquire(id: String): AutoCloseable? = synchronized(monitor) {
        if (id in deleting) return@synchronized null
        deleting.add(id)
        AutoCloseable { synchronized(monitor) { deleting.remove(id) } }
    }
    fun committed(id: String) = synchronized(monitor) { deleted.add(id); Unit }
}
