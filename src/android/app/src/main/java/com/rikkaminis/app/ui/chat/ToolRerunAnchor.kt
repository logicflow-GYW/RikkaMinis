package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.MessageEntity
import org.json.JSONArray

internal data class ToolRerunTarget(val messageIndex: Int, val blockIndex: Int)

/** The UI sends a per-call key. Older debug callers send a provider id.
 * Accept either only when it identifies exactly one call in the session. */
internal fun findToolRerunTarget(messages: List<ChatMessage>, key: String): ToolRerunTarget? {
    if (key.isBlank()) return null
    var found: ToolRerunTarget? = null
    messages.forEachIndexed { messageIndex, message ->
        if (message.role != "assistant") return@forEachIndexed
        for ((index, block) in message.toolBlocks.withIndex()) {
            if (block.kind != "tool_use" || block.id.isBlank()) continue
            if (block.uiKey != key && block.id != key) continue
            if (found != null) return null
            found = ToolRerunTarget(messageIndex, index)
        }
    }
    return found
}

/** A whole-turn retry is equivalent only for the immediately preceding
 * question. Never walk past an attachment-only prompt or an earlier tool. */
internal fun precedingToolRerunUser(messages: List<ChatMessage>, assistantIndex: Int): ChatMessage? =
    messages.getOrNull(assistantIndex - 1)?.takeIf {
        it.role == "user" && !it.isQueued &&
            userRowHasVisibleContent(it.content, it.imageUris, it.attachmentUris)
    }

internal data class ToolRerunCut(val row: MessageEntity, val partIndex: Int)

/** Resolve an occurrence within the selected bubble's own persisted rows.
 * The UI projection skips private parts and may merge several assistant rows,
 * so its block index cannot be used as the raw parts_json offset. */
internal fun findToolRerunCut(
    rows: List<MessageEntity>,
    sourceIds: Set<String>,
    blocks: List<AssistantBlock>,
    blockIndex: Int,
): ToolRerunCut? {
    val target = blocks.getOrNull(blockIndex) ?: return null
    if (target.kind != "tool_use" || target.id.isBlank() || sourceIds.isEmpty()) return null
    fun sameCall(block: AssistantBlock) = block.kind == "tool_use" && block.id == target.id
    val ordinal = blocks.subList(0, blockIndex).count(::sameCall)
    val expected = blocks.count(::sameCall)
    var seen = 0
    var cut: ToolRerunCut? = null
    for (row in rows) {
        if (row.id !in sourceIds || row.role != "assistant") continue
        val parts = try { JSONArray(row.partsJson) } catch (_: Exception) { return null }
        for (index in 0 until parts.length()) {
            val part = parts.optJSONObject(index) ?: continue
            if (part.optString("type") != "toolUse") continue
            val value = part.optJSONObject("value") ?: return null
            if (value.optString("toolUseId") != target.id) continue
            if (seen++ == ordinal) {
                if (value.optString("name") != target.toolName) return null
                cut = ToolRerunCut(row, index)
            }
        }
    }
    // A stale snapshot could otherwise shift the ordinal onto a different call.
    return cut?.takeIf { seen == expected }
}

/**
 * Keep the persisted outcomes of calls before a sub-row cut. A normal turn
 * has one result row. Older transcripts can split a batch across consecutive
 * result-only rows, so collect the matching parts into the first carrier.
 * Never rebuild an output from the UI (which contains only a display tail).
 */
internal fun retainedToolResultsForRerun(
    rows: List<MessageEntity>,
    assistant: MessageEntity,
    keptParts: JSONArray,
): MessageEntity? {
    val pending = mutableMapOf<String, ArrayDeque<String>>()
    for (index in 0 until keptParts.length()) {
        val part = keptParts.optJSONObject(index) ?: continue
        if (part.optString("type") != "toolUse") continue
        val value = part.optJSONObject("value") ?: continue
        val id = value.optString("toolUseId")
        if (id.isNotBlank()) pending.getOrPut(id) { ArrayDeque() }.addLast(value.optString("name"))
    }
    if (pending.isEmpty()) return null

    val start = rows.indexOfFirst { it.id == assistant.id }
    if (start == -1) return null
    val carrier = rows.getOrNull(start + 1) ?: return null
    val retained = JSONArray()
    for (index in start + 1 until rows.size) {
        val row = rows[index]
        if (row.role != "user" || row.sessionId != assistant.sessionId) break
        val parts = com.rikkaminis.app.data.AnthropicReplayPublicProjection.project(row.partsJson).parts ?: break
        var resultOnly = true
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i)
            if (part == null || part.optString("type") != "toolResult") {
                resultOnly = false
                continue
            }
            val value = part.optJSONObject("value") ?: continue
            val id = value.optString("toolUseId")
            val calls = pending[id] ?: continue
            val name = value.optString("name")
            if (name.isNotBlank() && calls.first().isNotBlank() && name != calls.first()) continue
            retained.put(part)
            calls.removeFirst()
            if (calls.isEmpty()) pending.remove(id)
        }
        if (!resultOnly || pending.isEmpty()) break
    }
    if (retained.length() == 0) return null
    return carrier.copy(partsJson = retained.toString())
}
