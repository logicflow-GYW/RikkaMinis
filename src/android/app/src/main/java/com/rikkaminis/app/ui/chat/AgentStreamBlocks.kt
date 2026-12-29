package com.rikkaminis.app.ui.chat

/** Loop-coroutine only. The engine owns dispatch to Main; these transitions never post UI work. */
internal fun AgentLoopState.appendThinkingDelta(
    turn: Int,
    buffer: StringBuilder,
    delta: String,
    nowMs: Long = System.currentTimeMillis(),
): Boolean {
    buffer.append(delta)
    // Gate before searching blocks or materialising the growing buffer. Text has a separate clock.
    if (nowMs - lastThinkingUiUpdateMs < textDeltaThrottleMs(buffer.length)) return false
    return writeThinkingBlock(turn, buffer, nowMs, tailOnly = false)
}

/** Text, tool start, completion and error all drain the skipped tail, even inside a throttle window. */
internal fun AgentLoopState.flushThinkingTail(
    turn: Int,
    buffer: StringBuilder,
    nowMs: Long = System.currentTimeMillis(),
): Boolean {
    if (buffer.isEmpty()) return false
    return writeThinkingBlock(turn, buffer, nowMs, tailOnly = true)
}

private fun AgentLoopState.thinkingIndex(turn: Int): Int =
    allToolBlocks.indexOfFirst { it.kind == "thinking" && it.id == "thinking_$turn" }

private fun AgentLoopState.writeThinkingBlock(
    turn: Int,
    buffer: StringBuilder,
    nowMs: Long,
    tailOnly: Boolean,
): Boolean {
    val index = thinkingIndex(turn)
    if (index < 0) {
        // A whole phase can fit inside one throttle window. Its first publication may be the tail.
        allToolBlocks.add(AssistantBlock(
            id = "thinking_$turn",
            kind = "thinking",
            content = buffer.toString(),
            toolTitle = "Thinking",
            startTimeMs = nowMs,
        ))
    } else {
        val block = allToolBlocks[index]
        if (tailOnly && block.content.contentEquals(buffer)) return false
        // Text/tool transitions may already have frozen the duration before the final flush.
        allToolBlocks[index] = block.copy(content = buffer.toString())
    }
    lastThinkingUiUpdateMs = nowMs
    return true
}

/** Freeze duration once, even if text, a tool and the stream end all finish the same phase. */
internal fun AgentLoopState.finishThinkingBlock(turn: Int, nowMs: Long = System.currentTimeMillis()) {
    val index = thinkingIndex(turn)
    if (index < 0) return
    val block = allToolBlocks[index]
    if (block.toolStatus == ToolBlockStatus.SUCCESS) return
    allToolBlocks[index] = block.copy(
        toolStatus = ToolBlockStatus.SUCCESS,
        durationMs = if (block.startTimeMs > 0L) (nowMs - block.startTimeMs).coerceAtLeast(0L) else 0L,
    )
}

/** Retry, provider fallback and normal completion must all reopen every first-delta gate. */
internal fun AgentLoopState.resetStreamThrottle() {
    lastUiUpdateMs = 0L
    lastFlushedLen = 0
    lastThinkingUiUpdateMs = 0L
    lastFileToolInputMs = 0L
    lastOtherToolInputMs = 0L
}
