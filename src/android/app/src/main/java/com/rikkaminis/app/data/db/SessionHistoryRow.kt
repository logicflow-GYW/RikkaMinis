package com.rikkaminis.app.data.db

import androidx.sqlite.db.SimpleSQLiteQuery
import com.rikkaminis.app.data.SessionHistoryMetadata

/** Column-only projection: no parts_json, preview or first-message fallback. */
data class SessionHistoryRow(
    val id: String,
    val title: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val messageActivity: Long?,
    val compactActivity: Long?,
    val messageCount: Int,
    val pinned: Int,
    val invalidTimes: Int,
    val shortcutReference: Int,
) {
    fun metadata() = SessionHistoryMetadata(id, title, createdAt, updatedAt, messageActivity,
        compactActivity, messageCount, pinned != 0, invalidTimes != 0, shortcutReference != 0)
}

object SessionHistorySql {
    fun query(id: String? = null) = SimpleSQLiteQuery(SELECT + if (id == null) "" else " WHERE s.id = ?",
        if (id == null) emptyArray() else arrayOf<Any>(id))

    private const val SELECT = """
        SELECT s.id, s.title, s.created_at AS createdAt, s.updated_at AS updatedAt,
        (SELECT MAX(MAX(m.created_at, COALESCE(m.updated_at, m.created_at))) FROM messages m WHERE m.session_id = s.id) AS messageActivity,
        (SELECT MAX(c.created_at) FROM compact_markers c WHERE c.session_id = s.id) AS compactActivity,
        (SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) AS messageCount,
        CASE WHEN s.pinned_at IS NULL THEN 0 ELSE 1 END AS pinned,
        CASE WHEN s.created_at <= 0 OR s.updated_at <= 0 OR
          EXISTS(SELECT 1 FROM messages m WHERE m.session_id=s.id AND (m.created_at <= 0 OR (m.updated_at IS NOT NULL AND m.updated_at <= 0))) OR
          EXISTS(SELECT 1 FROM compact_markers c WHERE c.session_id=s.id AND c.created_at <= 0)
          THEN 1 ELSE 0 END AS invalidTimes,
        CASE WHEN EXISTS(SELECT 1 FROM webapp_shortcuts w WHERE w.path_scope='session_attachment' AND w.scope_context=s.id)
          THEN 1 ELSE 0 END AS shortcutReference
        FROM sessions s
    """
}
