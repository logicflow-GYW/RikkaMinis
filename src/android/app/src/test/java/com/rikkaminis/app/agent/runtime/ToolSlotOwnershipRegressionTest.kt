package com.rikkaminis.app.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * T1 ownership regressions. Both cases leave B running while another
 * caller exits; B must keep its slot until B itself finishes.
 */
class ToolSlotOwnershipRegressionTest {
    private fun budget() = AgentExecutionBudget(
        startedAtMonotonicMs = 0L,
        deadlineMonotonicMs = 1_000L,
        maxTurns = 100,
        maxProviderAttempts = 100,
        maxToolCalls = 100,
        maxShellCommands = 100,
        maxCompactionCalls = 100,
        maxConcurrentTools = 2,
        maxEstimatedTokens = null,
        monotonicClock = { 0L },
    )

    @Test
    fun `a denied caller finishing must not release an active callers slot`() {
        val budget = budget()
        val a = (budget.tryAcquireToolSlot() as ToolSlotAcquisition.Granted).lease
        val b = (budget.tryAcquireToolSlot() as ToolSlotAcquisition.Granted).lease
        val denied = budget.tryAcquireToolSlot()
        assertEquals(
            ToolSlotAcquisition.Denied(BudgetExhaustedReason.CONCURRENT_TOOLS_LIMIT),
            denied, // C
        )

        // The caller's nullable lease cleanup has nothing to close for C.
        (denied as? ToolSlotAcquisition.Granted)?.lease?.close()

        assertEquals("A and B still own their slots", 2, budget.snapshot().concurrentToolsActive)
        assertEquals(0, budget.remaining().concurrentToolSlotsRemaining)
        a.close()
        b.close()
    }

    @Test
    fun `closing A twice must leave B active`() {
        val budget = budget()
        val a = (budget.tryAcquireToolSlot() as ToolSlotAcquisition.Granted).lease
        val b = (budget.tryAcquireToolSlot() as ToolSlotAcquisition.Granted).lease

        a.close()
        a.close()

        assertEquals("B must remain active", 1, budget.snapshot().concurrentToolsActive)
        assertEquals(1, budget.remaining().concurrentToolSlotsRemaining)
        b.close()
    }
}
