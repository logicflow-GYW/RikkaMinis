package com.rikkaminis.app.agent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class ChildRunDeadlineExceeded : Exception("Child run deadline reached")
/** Propagates to provider-flow cleanup so a deadline preserves recoverable spool data. */
internal class ChildOperationDeadline : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ChildOperationDeadline>
    @Volatile var expired = false
}

private class ChildDeadlineCancellation : CancellationException("Child run deadline reached")

/**
 * Bound admitted child operations without cancelling the engine's persistence/
 * pause scope. A distinct cancellation also makes PersistentShell stop the
 * command: TimeoutCancellationException is reserved there for its own 124 path.
 */
internal class ChildRunDeadline(private val budget: AgentExecutionBudget) {
    suspend fun <T> within(block: suspend () -> T): T = coroutineScope {
        currentCoroutineContext().ensureActive()
        val remaining = budget.remaining().millisRemaining
        if (remaining <= 0) throw ChildRunDeadlineExceeded()
        val marker = ChildOperationDeadline()
        val operation = async(marker) { block() }
        val timer = launch {
            delay(remaining)
            marker.expired = true
            operation.cancel(ChildDeadlineCancellation())
        }
        try {
            operation.await()
        } catch (deadline: ChildDeadlineCancellation) {
            currentCoroutineContext().ensureActive()
            throw ChildRunDeadlineExceeded()
        } finally {
            timer.cancel()
        }
    }
}

internal suspend fun <T> ChildRunDeadline?.withinChildDeadline(block: suspend () -> T): T =
    if (this == null) block() else within(block)
