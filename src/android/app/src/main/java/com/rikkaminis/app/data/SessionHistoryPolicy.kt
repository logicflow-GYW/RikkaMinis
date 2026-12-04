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
 * The monitor is ChatViewModelStore itself in production. Admission and deletion
 * see the SAME critical section; no read-boolean-then-create window.
 * Owners without a positive exit proof stay protected until process death.
 * This is deliberately a cold-session gate, not a global writer/GC barrier.
 */
class SessionHistoryGate(private val monitor: Any) {
    private val deleting = mutableSetOf<String>()
    private val deleted = mutableSetOf<String>()
    private val owners = mutableMapOf<String, String>()
    private var unknownOwner = false

    fun admit(id: String?, kind: String): Boolean = synchronized(monitor) {
        if (id == null) {
            if (deleting.isNotEmpty()) return@synchronized false
            unknownOwner = true
        } else {
            if (id in deleting || id in deleted) return@synchronized false
            owners.putIfAbsent(id, kind)
        }
        true
    }

    fun available(id: String): Boolean = synchronized(monitor) { id !in deleting && id !in deleted }
    fun reason(id: String): String? = synchronized(monitor) {
        when {
            id in deleting -> "deletion_in_progress"
            unknownOwner -> "runtime_owner_unknown"
            else -> owners[id]
        }
    }

    fun acquire(id: String, resident: Boolean): AutoCloseable? = synchronized(monitor) {
        if (resident || id in deleting || unknownOwner || owners.containsKey(id)) return@synchronized null
        deleting.add(id)
        AutoCloseable { synchronized(monitor) { deleting.remove(id) } }
    }
    fun committed(id: String) = synchronized(monitor) { deleted.add(id); Unit }
}
