package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.CompactMarkerEntity
import com.rikkaminis.app.data.model.AgentContentPart
import org.json.JSONObject

/**
 * [R5-C C-C-04①] Pure anchor test for sub-message truncation: does the live
 * compaction marker fold the history up to and INCLUDING [rowId]? The v2
 * marker's `lastCompactedMessageId` is the authoritative "everything to this
 * id is in the summary" anchor, so a sub-message cut that rewrites that row IN
 * PLACE (`updateMessageParts` keeps the primary key) leaves the summary
 * describing tool calls and turns that no longer exist.
 *
 * Pure + JVM-testable (no ViewModel dependencies).
 */
internal fun compactMarkerAnchoredOnRow(marker: CompactMarkerEntity?, rowId: String): Boolean =
    marker?.lastCompactedMessageId?.takeIf { it.isNotEmpty() } == rowId

/**
 * RC3: Roll the current turn's assistant blocks back to [turnStartBlockIndex],
 * dropping every block added since the current stream attempt began (the
 * failed attempt's partial / fake blocks). Blocks from earlier turns (all
 * indices before [turnStartBlockIndex]) are preserved.
 *
 * This is the canonical "no fake `tool_use` blocks survive a failed attempt"
 * semantic that BOTH the retry path and the fallback path of [runAgentLoop]
 * must honor. Extracted into a single production helper so the two paths
 * cannot drift (historically the fallback path missed this rollback and leaked
 * a failed provider's PENDING tool_use blocks into the completed turn's
 * persisted parts and the next request's sanitize-injected placeholder — see
 * F-T01-01). It operates on the mutable shared list in place and mirrors the
 * original `while (size > index) removeAt(last)` truncation.
 *
 * Pure + JVM-testable (no ViewModel/Android dependencies).
 *
 * @return true if any block was removed (i.e. there were partial blocks).
 */
internal fun rollbackTurnBlocksTo(
    blocks: MutableList<AssistantBlock>,
    turnStartBlockIndex: Int,
): Boolean {
    if (blocks.size <= turnStartBlockIndex) return false
    while (blocks.size > turnStartBlockIndex) {
        blocks.removeAt(blocks.size - 1)
    }
    return true
}

/**
 * RC3: Pure builder for a turn's persisted `AgentContentPart` list, walking the
 * slice of `allToolBlocks` that belongs to the current turn (from
 * [turnStartBlockIndex] to the end). Text blocks become `Text`, tool_use blocks
 * become `ToolUse` preserving stream order; thinking/info blocks are skipped.
 *
 * Extracted from the production instance method [ChatViewModel.buildTurnParts]
 * (which now delegates here) so the turn-persistence semantics are directly
 * JVM-testable and cannot drift from their tests. This is the seam that proves
 * the F-T01-01 acceptance invariant: after the fallback path rolls back a failed
 * provider's fake blocks via [rollbackTurnBlocksTo], the completed turn's parts
 * contain only tool_use blocks that were actually executed.
 *
 * Pure + JVM-testable (no ViewModel/Android dependencies).
 */
internal fun buildTurnPartsPure(
    allToolBlocks: List<AssistantBlock>,
    turnStartBlockIndex: Int,
    toolCallInputs: Map<String, String>,
): List<AgentContentPart> {
    if (turnStartBlockIndex >= allToolBlocks.size) return emptyList()
    val out = mutableListOf<AgentContentPart>()
    for (i in turnStartBlockIndex until allToolBlocks.size) {
        val block = allToolBlocks[i]
        when (block.kind) {
            "text" -> if (block.content.isNotEmpty()) {
                out.add(AgentContentPart.Text(block.content))
            }
            "tool_use" -> {
                val name = block.toolName
                if (name.isBlank()) continue
                val inputStr = toolCallInputs[block.id] ?: "{}"
                val inputJson = try { JSONObject(inputStr) } catch (_: Exception) { JSONObject() }
                out.add(AgentContentPart.ToolUse(block.id, name, inputJson))
            }
            // "thinking" / "info" → not persisted in parts
            else -> { /* skip */ }
        }
    }
    return out
}
