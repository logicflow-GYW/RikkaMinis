package com.rikkaminis.app.ui.chat

import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample

/** Shared projection for the asynchronous UI flow and the synchronous render read. */
internal fun visibleChatMessages(raw: List<ChatMessage>, cap: Int, threshold: Int): List<ChatMessage> {
    val full = if (raw.any { it.isInternalBridge }) raw.filterNot { it.isInternalBridge } else raw
    return if (full.size <= threshold || full.size <= cap) full
    else full.subList(full.size - cap, full.size)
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
            visible = visibleChatMessages(raw, cap, threshold)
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
