package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

// Branch trial values in dp (converted by the viewport); never device pixels.
internal const val ProcessSwipeDistanceDp = 56f
internal const val ProcessSwipeAxisRatio = 1.5f

/** Cache this STRUCTURAL index on messages, not the per-token merged overlay. */
internal fun processSwipeRoundIndex(messages: List<ChatMessage>): Int = messages.indexOfLast {
    !it.isQueued && !it.isInternalBridge && (it.role == "assistant" || it.role == "user")
}

/** A queued prompt is not an execution boundary. Never search for an older useful process. */
internal fun processSwipeMessage(
    messages: List<ChatMessage>,
    running: Boolean,
    roundIndex: Int = processSwipeRoundIndex(messages),
): ChatMessage? {
    val current = messages.getOrNull(roundIndex)
    return current?.takeIf {
        it.role == "assistant" && (!running || it.isStreaming) &&
            chatProcessStatus(it.toolBlocks, it.canShowProcessThinking()).canOpenChatProcess(it.isStreaming)
    }
}

internal data class ProcessSwipeTarget(val session: String, val epoch: Long, val message: String)

/** Remember the public closed anchor after layout, never infer readiness from isOpen alone. */
internal class ProcessSwipeHistoryGate {
    private var closedOffset = Float.NaN
    fun observe(closed: Boolean, targetClosed: Boolean, animating: Boolean, offset: Float) {
        if (closed && targetClosed && !animating && offset.isFinite() && offset < 0f &&
            (closedOffset.isNaN() || offset < closedOffset)) closedOffset = offset
    }
    fun ready(closed: Boolean, targetClosed: Boolean, animating: Boolean, offset: Float): Boolean =
        closed && targetClosed && !animating && closedOffset.isFinite() && offset == closedOffset
}

/** Pure per-finger decision state, also exercised by the real pointer modifier below. */
internal class ProcessSwipeDrag(
    private val target: ProcessSwipeTarget,
    private val direction: Float,
    private val slop: Float,
    private val distance: Float,
) {
    var claimed = false
        private set
    private var cancelled = false
    private var x = 0f
    private var y = 0f

    fun move(dx: Float, dy: Float, consumed: Boolean, current: ProcessSwipeTarget?): Boolean {
        if (cancelled) return false
        if (consumed || current != target) { cancelled = true; return false }
        x += dx
        y += dy
        if (!claimed && maxOf(abs(x), abs(y)) > slop) {
            if (x * direction <= slop || abs(x) < abs(y) * ProcessSwipeAxisRatio) {
                cancelled = true
                return false
            }
            claimed = true
        }
        return claimed
    }

    fun release(normal: Boolean, current: ProcessSwipeTarget?): Boolean =
        !cancelled && claimed && normal && current == target &&
            x * direction >= distance && abs(x) >= abs(y) * ProcessSwipeAxisRatio
}

/**
 * Inside the history drawer, outside scroll/selection/content. Main gives children
 * first refusal of MOVEMENT (not down/up, which text tap handlers also consume).
 * Initial is read-only, solely to distinguish real UP from synthetic CANCEL and
 * to snapshot gates before an outside-tap spy dismisses a nonmodal menu.
 */
@Composable
internal fun Modifier.processSwipe(
    session: String,
    direction: Float,
    distancePx: Float,
    leftInsetPx: Float,
    rightInsetPx: Float,
    target: () -> ProcessSwipeTarget?,
    open: (ProcessSwipeTarget) -> Unit,
): Modifier {
    val latestTarget by rememberUpdatedState(target)
    val latestOpen by rememberUpdatedState(open)
    val latestDistance by rememberUpdatedState(distancePx)
    val latestLeft by rememberUpdatedState(leftInsetPx)
    val latestRight by rememberUpdatedState(rightInsetPx)
    return pointerInput(session, direction) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val start = latestTarget()
            if (start == null || currentEvent.changes.size != 1 ||
                down.position.x < latestLeft || down.position.x > size.width - latestRight ||
                down.position.y < 0f || down.position.y > size.height
            ) return@awaitEachGesture
            val drag = ProcessSwipeDrag(start, direction, viewConfiguration.touchSlop, latestDistance)
            var previous = down.position
            // Finish this event before advancing to the next Initial pass.
            awaitPointerEvent(PointerEventPass.Main)
            while (true) {
                val initial = awaitPointerEvent(PointerEventPass.Initial)
                val raw = initial.changes.singleOrNull() ?: break // multi-touch invalidates the whole stroke
                if (raw.id != down.id) break
                val normalUp = raw.changedToUp()
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.singleOrNull() ?: break
                if (change.id != down.id) break
                if (!drag.claimed && change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                val delta = change.position - previous
                previous = change.position
                val moved = delta.x != 0f || delta.y != 0f
                val consume = drag.move(delta.x, delta.y, moved && change.isConsumed, latestTarget())
                if (!change.pressed) {
                    if (drag.release(normalUp, latestTarget())) latestOpen(start)
                    break
                }
                if (consume && moved) change.consume()
            }
        }
    }
}
