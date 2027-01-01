package com.rikkaminis.app.data.repository

import androidx.sqlite.db.SimpleSQLiteQuery
import com.rikkaminis.app.data.AnthropicReplayPublicProjection
import com.rikkaminis.app.data.MessageDisplayText
import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.MessageSearchRow
import com.rikkaminis.app.provider.openai.stripOrphanThinkClosers

/** Spaces separate terms. Quotes, backslashes and embedded line breaks are data. */
internal fun messageSearchKeywords(query: String): List<String> =
    query.split(' ', '\t', '\u3000').filter { it.isNotEmpty() }.distinct()

internal class MessageSearchPage(
    private val sessionIds: List<String>?,
    private val startMs: Long?,
    private val endMs: Long?,
    private val role: String?,
    private val beforeTime: Long?,
    private val beforeId: String?,
) {
    fun query(refLimit: Int? = null): SimpleSQLiteQuery {
        val filters = mutableListOf("m.role IN ('user', 'assistant')")
        val args = mutableListOf<Any>()
        if (!sessionIds.isNullOrEmpty()) {
            filters += "m.session_id IN (${sessionIds.joinToString(",") { "?" }})"
            args.addAll(sessionIds)
        }
        if (startMs != null) {
            filters += "m.created_at >= ?"
            args += startMs
        }
        if (endMs != null) {
            filters += "m.created_at <= ?"
            args += endMs
        }
        if (role != null) {
            filters += "m.role = ?"
            args += role
        }
        if (beforeTime != null && beforeId != null) {
            filters += "(m.created_at, m.id) < (?, ?)"
            args += beforeTime
            args += beforeId
        }
        val body = if (refLimit != null) "'' AS parts_json" else "m.parts_json"
        val sql = """
            SELECT m.session_id, m.id, m.role, m.created_at, $body
            FROM messages m
            WHERE ${filters.joinToString(" AND ")}
            ORDER BY m.created_at DESC, m.id DESC
            LIMIT ?
        """.trimIndent()
        args += refLimit ?: SIZE
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    companion object {
        // Full message bodies can be hundreds of KB. Bound memory independently
        // of the result limit and the number of rows rejected after decoding.
        const val SIZE = 32
        const val REF_WINDOW = 8 * SIZE
    }
}

/** Load at most one body page by primary key, without sorting the session again. */
internal suspend fun ChatDao.loadMessageSearchBodies(refs: List<MessageSearchRow>): List<MessageSearchRow> {
    require(refs.size in 1..MessageSearchPage.SIZE)
    val query = SimpleSQLiteQuery(
        "SELECT session_id, id, role, created_at, parts_json FROM messages " +
            "WHERE id IN (${refs.joinToString(",") { "?" }})",
        refs.map { it.id }.toTypedArray<Any>(),
    )
    val byId = runMessageSearchQuery(query).associateBy { it.id }
    // IN has no ordering guarantee. A deleted or replaced row must still advance
    // the original cursor but must not contribute text from a different scope.
    return refs.map { ref ->
        val row = byId[ref.id]
        if (row != null && row.sessionId == ref.sessionId && row.role == ref.role &&
            row.createdAt == ref.createdAt
        ) row else ref
    }
}

/** Use the transcript's public text parts only. A malformed row displays a
 * placeholder, so a raw JSON fallback would expose otherwise hidden content. */
internal fun MessageSearchRow.visibleSearchSnippet(terms: List<String>): String? {
    val parts = AnthropicReplayPublicProjection.project(partsJson).parts ?: return null
    val text = buildString {
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: return null
            if (part.optString("type") != "text") continue
            val raw = part.opt("value") as? String ?: continue
            val clean = if (role == "assistant") stripOrphanThinkClosers(raw) else raw
            append(MessageDisplayText.clean(clean))
        }
    }
    if (text.isBlank() || (role == "assistant" && MessageDisplayText.isInternalBridgeText(text))) return null

    var first = text.length
    for (term in terms) {
        val index = text.indexOf(term, ignoreCase = true)
        if (index < 0) return null
        first = minOf(first, index)
    }
    if (first == text.length) return null
    val size = ChatRepository.SNIPPET_MAX
    if (text.length <= size) return text
    val start = (first - size / 3).coerceIn(0, text.length - size)
    val end = start + size
    return (if (start > 0) "…" else "") + text.substring(start, end) +
        (if (end < text.length) "…" else "")
}
