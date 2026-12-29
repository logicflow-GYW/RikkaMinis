package com.rikkaminis.app.ui.chat

import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample

internal data class ChatMessageWindow(
    val messages: List<ChatMessage>,
    val hasOlderMessages: Boolean,
)

/** Count only visible rows for both the header and the tail. Stop as soon
 * as one row beyond both limits proves that an older page exists. */
internal fun chatMessageWindow(raw: List<ChatMessage>, cap: Int, threshold: Int): ChatMessageWindow {
    val rows = raw.listIterator(raw.size)
    val limit = maxOf(cap, threshold)
    var visible = 0
    var start = raw.size
    while (rows.hasPrevious() && visible <= limit) {
        if (rows.previous().isInternalBridge) continue
        visible++
        if (visible == cap) start = rows.nextIndex()
    }

    val hasOlder = visible > limit
    val tail = if (hasOlder) raw.subList(start, raw.size) else raw
    val count = if (hasOlder) cap else visible
    return ChatMessageWindow(
        messages = if (tail.size == count) tail else tail.filterNot { it.isInternalBridge },
        hasOlderMessages = hasOlder,
    )
}

/** A queued prompt does not supersede the active assistant. A sent one does. */
internal fun typingAssistant(messages: List<ChatMessage>): ChatMessage? {
    val latest = messages.lastOrNull { it.role == "assistant" || (it.role == "user" && !it.isQueued) }
    return latest?.takeIf {
        it.role == "assistant" && it.isStreaming && it.content.isEmpty() &&
            it.toolBlocks.all { block -> block.kind == "info" }
    }
}

/** The floating bar and detail sheet share the same chronological tool list. */
internal fun visibleToolBlocks(messages: List<ChatMessage>): List<AssistantBlock> = buildList {
    for (message in messages) {
        if (message.role != "assistant") continue
        for (block in message.toolBlocks) {
            if (block.toolStatus != null && block.kind != "thinking" && block.kind != "info") {
                add(block)
            }
        }
    }
}

internal data class ChatRenderSnapshot(
    val messages: List<ChatMessage>,
    val streaming: Map<String, StreamingDelta>,
)

/**
 * Read all arguments from the owning VM synchronously, without a suspension.
 * No previous render is retained: clear/delete/retry and legitimate empty text
 * remain authoritative, while a successful drain exposes its real final row.
 */
internal class ChatRenderReader {
    private var previousRaw: List<ChatMessage>? = null
    private var previousCap = -1
    private var previousThreshold = -1
    private var visible: List<ChatMessage> = emptyList()

    fun read(
        raw: List<ChatMessage>,
        cap: Int,
        threshold: Int,
        streaming: Map<String, StreamingDelta>,
        epoch: Long,
    ): ChatRenderSnapshot {
        // Cache only the projection, NEVER a merged/live frame. Every source
        // list/cap change invalidates it, including empty, deletion and retry.
        // Tokens must not re-scan the entire unwindowed session for bridges.
        if (raw !== previousRaw || cap != previousCap || threshold != previousThreshold) {
            visible = chatMessageWindow(raw, cap, threshold).messages
            previousRaw = raw
            previousCap = cap
            previousThreshold = threshold
        }
        return ChatRenderSnapshot(mergeStreamingOverlay(visible, streaming, epoch), streaming)
    }
}

/**
 * Emissions are wake-ups only, NOT render payloads. A messages-keyed collector
 * may outlive its captured placeholder, and even a two-flow combine can have
 * an older pair queued at sample time. Read current canonical + delta AFTER
 * the existing 80ms throttle, so a drain can never reveal that old placeholder.
 */
@OptIn(FlowPreview::class)
internal fun Flow<Map<String, StreamingDelta>>.sampleChatRenderSnapshots(
    readCurrent: () -> ChatRenderSnapshot,
): Flow<ChatRenderSnapshot> = conflate().sample(80L).map { readCurrent() }
