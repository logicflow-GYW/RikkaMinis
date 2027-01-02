package com.rikkaminis.app.agent.runtime

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ToolExecutionAdmissionTest {
    private fun budget(cap: Int = 1, clock: () -> Long = { 0L }) = AgentExecutionBudget(
        startedAtMonotonicMs = 0L,
        deadlineMonotonicMs = 1_000L,
        maxTurns = 100,
        maxProviderAttempts = 100,
        maxToolCalls = 100,
        maxShellCommands = 100,
        maxCompactionCalls = 100,
        maxConcurrentTools = cap,
        maxEstimatedTokens = null,
        monotonicClock = clock,
    )

    private suspend fun ToolExecutionAdmission.lease(): ToolSlotLease =
        (acquire() as ToolSlotAcquisition.Granted).lease

    @Test fun `zero capacity explicitly refuses without entering a body`() = runTest {
        val budget = budget(cap = 0)
        val admission = ToolExecutionAdmission(budget)
        var entered = false
        val decision = admission.acquire()
        if (decision is ToolSlotAcquisition.Granted) {
            decision.lease.use { entered = true }
        }
        assertEquals(ToolSlotAcquisition.Denied(BudgetExhaustedReason.CONCURRENT_TOOLS_LIMIT), decision)
        assertFalse(entered)
        assertEquals(0, budget.snapshot().concurrentToolsActive)
        assertEquals(0, budget.snapshot().toolCallsUsed)
    }

    @Test fun `cancelled waiter never enters and leaves the full capacity reusable`() = runTest {
        val budget = budget()
        val admission = ToolExecutionAdmission(budget)
        val held = admission.lease()
        var entered = false
        val waiter = launch { admission.lease().use { entered = true } }
        runCurrent()
        assertFalse(waiter.isCompleted)
        assertEquals(1, budget.snapshot().concurrentToolsActive)
        assertEquals(0, budget.snapshot().toolCallsUsed)
        waiter.cancelAndJoin()
        held.close()
        admission.lease().close()
        assertFalse(entered)
        assertEquals(0, budget.snapshot().concurrentToolsActive)
    }

    @Test fun `late old run close cannot release a new runs occupied slot`() = runTest {
        val oldBudget = budget()
        val newBudget = budget()
        val oldAdmission = ToolExecutionAdmission(oldBudget)
        val newAdmission = ToolExecutionAdmission(newBudget)
        val oldLease = oldAdmission.lease()
        val newLease = newAdmission.lease()
        val entered = CompletableDeferred<Unit>()
        val waiter = launch { newAdmission.lease().use { entered.complete(Unit) } }
        runCurrent()
        oldLease.close()
        oldLease.close()
        runCurrent()
        assertEquals(0, oldBudget.snapshot().concurrentToolsActive)
        assertEquals(1, newBudget.snapshot().concurrentToolsActive)
        assertFalse(entered.isCompleted)
        newLease.close()
        waiter.join()
        assertTrue(entered.isCompleted)
        assertEquals(0, newBudget.snapshot().concurrentToolsActive)
    }

    @Test fun `deadline that expires while waiting refuses dispatch and returns capacity`() = runTest {
        var now = 0L
        val budget = budget(clock = { now })
        val admission = ToolExecutionAdmission(budget)
        val held = admission.lease()
        val waiter = async { admission.acquire() }
        runCurrent()
        assertFalse(waiter.isCompleted)
        now = 1_000L
        held.close()
        assertEquals(ToolSlotAcquisition.Denied(BudgetExhaustedReason.DEADLINE_EXPIRED), waiter.await())
        assertEquals(0, budget.snapshot().concurrentToolsActive)
        assertEquals(0, budget.snapshot().toolCallsUsed)
        // Another request must also finish with a refusal, rather than wait
        // forever on a permit leaked by the first deadline refusal.
        val next = async { admission.acquire() }
        runCurrent()
        assertTrue(next.isCompleted)
        assertEquals(ToolSlotAcquisition.Denied(BudgetExhaustedReason.DEADLINE_EXPIRED), next.await())
    }

    @Test fun `cancelling a resumed waiter before it runs returns the handed off permit`() = runTest {
        val budget = budget()
        val admission = ToolExecutionAdmission(budget)
        val held = admission.lease()
        var entered = false
        val waiter = launch { admission.lease().use { entered = true } }
        runCurrent()
        held.close()
        waiter.cancelAndJoin()
        admission.lease().close()
        assertFalse(entered)
        assertEquals(0, budget.snapshot().concurrentToolsActive)
    }

    @Test fun `cancellation during budget acquisition closes its slot before propagating`() = runTest {
        var cancelOnCheck = false
        var requester: Job? = null
        val budget = budget(clock = {
            if (cancelOnCheck) requester!!.cancel()
            0L
        })
        val admission = ToolExecutionAdmission(budget)
        var entered = false
        cancelOnCheck = true
        requester = launch { admission.lease().use { entered = true } }
        requester.join()
        cancelOnCheck = false
        assertTrue(requester.isCancelled)
        assertFalse(entered)
        assertEquals(0, budget.snapshot().concurrentToolsActive)
        admission.lease().close()
        assertEquals(0, budget.snapshot().concurrentToolsActive)
    }

    @Test fun `acquisition exception preserves the failure and does not leak the permit`() = runTest {
        val primary = IllegalStateException("clock failed")
        var throwOnCheck = true
        val budget = budget(clock = { if (throwOnCheck) throw primary else 0L })
        val admission = ToolExecutionAdmission(budget)
        try {
            admission.acquire()
            fail("clock failure must propagate")
        } catch (e: IllegalStateException) {
            assertSame(primary, e)
        }
        throwOnCheck = false
        admission.lease().close()
        assertEquals(0, budget.snapshot().concurrentToolsActive)
    }

    @Test fun `repeated combined lease close cannot admit a third active caller`() = runTest {
        val budget = budget(cap = 2)
        val admission = ToolExecutionAdmission(budget)
        val a = admission.lease()
        val b = admission.lease()
        a.close()
        a.close()
        val c = admission.lease()
        val waiting = async { admission.acquire() }
        runCurrent()
        assertFalse(waiting.isCompleted)
        assertEquals(2, budget.snapshot().concurrentToolsActive)
        b.close()
        (waiting.await() as ToolSlotAcquisition.Granted).lease.close()
        c.close()
        assertEquals(0, budget.snapshot().concurrentToolsActive)
        assertEquals(0, budget.snapshot().toolCallsUsed)
    }
}
