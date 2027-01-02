package com.rikkaminis.app.agent.runtime

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore

/** A denied request has no release capability. */
sealed interface ToolSlotAcquisition {
    data class Granted(val lease: ToolSlotLease) : ToolSlotAcquisition
    data class Denied(val reason: BudgetExhaustedReason) : ToolSlotAcquisition
}

/** Ownership is captured at acquisition; close may be called from any thread. */
class ToolSlotLease internal constructor(private val onClose: () -> Unit) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    override fun close() {
        if (closed.compareAndSet(false, true)) onClose()
    }
}

/**
 * One admission instance per run. Waiting is cancellable and does not consume
 * tool_calls. The budget checks the deadline after a waiter obtains capacity.
 */
class ToolExecutionAdmission(private val budget: AgentExecutionBudget) {
    private val permits = budget.maxConcurrentTools.takeIf { it > 0 }?.let { Semaphore(it) }

    suspend fun acquire(): ToolSlotAcquisition {
        currentCoroutineContext().ensureActive()
        val semaphore = permits
            ?: return ToolSlotAcquisition.Denied(BudgetExhaustedReason.CONCURRENT_TOOLS_LIMIT)
        semaphore.acquire()
        var budgetLease: ToolSlotLease? = null
        var handedOff = false
        try {
            currentCoroutineContext().ensureActive()
            return when (val acquired = budget.tryAcquireToolSlot()) {
                is ToolSlotAcquisition.Denied -> acquired
                is ToolSlotAcquisition.Granted -> {
                    val owned = acquired.lease
                    budgetLease = owned
                    currentCoroutineContext().ensureActive()
                    val lease = ToolSlotLease {
                        try { owned.close() } finally { semaphore.release() }
                    }
                    handedOff = true
                    ToolSlotAcquisition.Granted(lease)
                }
            }
        } finally {
            if (!handedOff) {
                try { budgetLease?.close() } finally { semaphore.release() }
            }
        }
    }
}
