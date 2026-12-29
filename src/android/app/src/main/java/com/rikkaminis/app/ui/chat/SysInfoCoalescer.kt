package com.rikkaminis.app.ui.chat

/** Pure: identity pass-through today; reserved for future dedup/trim rules. */
internal fun coalesceSystemInfoBlocks(blocks: List<AssistantBlock>): List<AssistantBlock> = blocks

/** Pure: last non-null payload wins; all-null → null. */
internal fun resolveCoalescedPayload(payloads: List<String?>): String? =
    payloads.lastOrNull { it != null }

// [FIX-G da1016-sysinfo-race] Single home for the pending system-notice coalesce
// window. Before this class the window lived in four loose `pendingSysInfo*`
// fields on ChatViewModel that two threads mutated: Main (UI notices —
// checkContextBeforeSend, `/compact`, revertCompact, setProviderName) and the
// agent loop's IO coroutine (ChatContextWindow.trimContextHistoryWindow, reached
// from AgentLoopEngine :658 / :864). Interleaving them lost notices, emitted a
// ChatMessage whose id came from one window while its toolBlocks came from
// another, and could tear the backing ArrayList on the UI thread.
//
// Every mutation and every snapshot now happens under one lock, and the publish
// callback of a drain runs inside that lock, so the owner's read-modify-write on
// its message list is atomic as well.
//
// Generic on purpose: pure JVM, no Android/ViewModel dependency, so the state
// machine is directly unit-testable (SysInfoCoalescerTest).
internal class SysInfoCoalescer<T>(private val idOf: (T) -> String) {

    /**
     * One drained coalesce window.
     *
     * [blocks] is never empty: a window is created and given its first block
     * inside one critical section, and only an existing window can be drained.
     */
    internal class Window<T>(
        val firstId: String,
        val iconKind: String,
        /** Last non-null payload seen in the window; null when every call passed null. */
        val payload: String?,
        val blocks: List<T>,
    )

    /** Window identity — the trio that must never disagree with each other. */
    private class WindowState(val iconKind: String, val firstId: String, val payload: String?)

    private val lock = Any()
    private var current: WindowState? = null
    private val blocks = ArrayList<T>()

    /**
     * Append [block] to the pending window. A pending window of a different
     * [iconKind] is drained — and handed to [publish] — before the new window
     * starts, which preserves call order. [publish] runs INSIDE the lock.
     */
    fun append(block: T, iconKind: String, payload: String?, publish: (Window<T>) -> Unit) {
        synchronized(lock) {
            val open = current
            if (open != null && open.iconKind != iconKind) {
                publishLocked(publish)
            }
            val stillOpen = current
            if (stillOpen == null) {
                current = WindowState(iconKind = iconKind, firstId = idOf(block), payload = payload)
            } else if (payload != null) {
                // Last non-null payload wins — parity with the old
                // pendingSysInfoPayload write, which nothing consumed
                // (backlog :2525 R5 is a deliberate negative decision). Kept so
                // the write sequence stays identical; do NOT wire it up here.
                current = WindowState(stillOpen.iconKind, stillOpen.firstId, payload)
            }
            blocks.add(block)
        }
    }

    /**
     * Drain the pending window (if any) into [publish]. No-op when no window is
     * open, so a stale timer that fires after a flush cannot emit an empty card.
     * [publish] runs INSIDE the lock.
     */
    fun flush(publish: (Window<T>) -> Unit) {
        synchronized(lock) {
            publishLocked(publish)
        }
    }

    /** Caller must hold [lock]: snapshot the window, clear it, then publish. */
    private fun publishLocked(publish: (Window<T>) -> Unit) {
        val state = current ?: return
        val drained = Window(
            firstId = state.firstId,
            iconKind = state.iconKind,
            payload = state.payload,
            blocks = blocks.toList(),
        )
        current = null
        blocks.clear()
        publish(drained)
    }
}
