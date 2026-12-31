package com.rikkaminis.app.ui.chat

/**
 * Collapse adjacent assistant rows after hidden tool results have been removed.
 * Accumulate each run once. Rebuilding the whole bubble at each tool step
 * repeatedly copies the text and rescans every earlier block in a long turn.
 */
internal fun mergeTranscriptRows(messages: List<ChatMessage>): List<ChatMessage> {
    val merged = mutableListOf<ChatMessage>()
    var start = 0
    while (start < messages.size) {
        val first = messages[start]
        var end = start + 1
        if (first.role == "assistant") {
            while (end < messages.size && messages[end].role == "assistant") end++
        }
        merged.add(if (end == start + 1) first else mergeAssistantRows(messages, start, end))
        start = end
    }
    return merged
}

private fun mergeAssistantRows(messages: List<ChatMessage>, start: Int, end: Int): ChatMessage {
    val text = StringBuilder()
    val sources = ArrayList<String>(end - start)
    val blocks = linkedMapOf<String, AssistantBlock>()
    var error: String? = null
    for (index in start until end) {
        val row = messages[index]
        if (row.content.isNotBlank()) {
            if (text.isNotEmpty()) text.append("\n\n")
            text.append(row.content)
        }
        sources.addAll(row.sourceDbIds)
        for (block in row.toolBlocks) {
            // Both the value and its position come from the LAST occurrence.
            blocks.remove(block.uiKey)
            blocks[block.uiKey] = block
        }
        if (row.error != null) error = row.error
    }
    val last = messages[end - 1]
    return messages[start].copy(
        id = last.id,
        content = if (text.isEmpty()) last.content else text.toString(),
        toolBlocks = blocks.values.toList(),
        sourceDbIds = sources,
        error = error,
    )
}
