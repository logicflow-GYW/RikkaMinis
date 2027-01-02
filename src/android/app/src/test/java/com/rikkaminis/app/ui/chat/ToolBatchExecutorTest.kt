package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.agent.runtime.ToolExecutionAdmission
import com.rikkaminis.app.agent.runtime.ToolSlotAcquisition
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Exercises ownership handoff around the actual executor, including an unstarted child. */
@OptIn(ExperimentalCoroutinesApi::class)
class ToolBatchExecutorTest {
    private fun budget() = AgentExecutionBudget(
        startedAtMonotonicMs = 0L,
        deadlineMonotonicMs = 1_000L,
        maxTurns = 100,
        maxProviderAttempts = 100,
        maxToolCalls = 100,
        maxShellCommands = 100,
        maxCompactionCalls = 100,
        maxConcurrentTools = 1,
        maxEstimatedTokens = null,
        monotonicClock = { 0L },
    )

    @Test fun `cancelling an unstarted child returns its lease and admits the next call`() = runTest {
        val budget = budget()
        val admission = ToolExecutionAdmission(budget)
        val lease = (admission.acquire() as ToolSlotAcquisition.Granted).lease
        var bodyCalls = 0
        val child = ToolBatchExecutor.asyncWithLease(this, lease) { bodyCalls++ }
        assertEquals(1, budget.snapshot().concurrentToolsActive)
        // StandardTestDispatcher has queued the child without entering its body.
        child.cancel()
        child.join()
        runCurrent()
        assertEquals(0, bodyCalls)
        assertEquals(0, budget.snapshot().concurrentToolsActive)
        val next = admission.acquire() as ToolSlotAcquisition.Granted
        assertEquals(1, budget.snapshot().concurrentToolsActive)
        lease.close()
        assertEquals("old child's repeated close cannot release the next call", 1, budget.snapshot().concurrentToolsActive)
        next.lease.close()
        assertEquals(0, budget.snapshot().concurrentToolsActive)
    }

    @Test fun `async leaf failure propagates and returns its lease`() = runTest {
        val budget = budget()
        val admission = ToolExecutionAdmission(budget)
        val primary = IllegalArgumentException("leaf failed")
        supervisorScope {
            val lease = (admission.acquire() as ToolSlotAcquisition.Granted).lease
            val child = ToolBatchExecutor.asyncWithLease(this, lease) { throw primary }
            try {
                child.await()
                fail("leaf failure must propagate")
            } catch (caught: IllegalArgumentException) {
                assertEquals(primary.message, caught.message)
                assertTrue(generateSequence<Throwable>(caught) { it.cause }.any { it === primary })
            }
            assertEquals(0, budget.snapshot().concurrentToolsActive)
            (admission.acquire() as ToolSlotAcquisition.Granted).lease.close()
            assertEquals(0, budget.snapshot().concurrentToolsActive)
        }
    }

    @Test fun `serial leaf failure propagates and returns its lease`() = runTest {
        val budget = budget()
        val admission = ToolExecutionAdmission(budget)
        val lease = (admission.acquire() as ToolSlotAcquisition.Granted).lease
        val primary = IllegalStateException("serial leaf failed")
        try {
            ToolBatchExecutor.withLease(lease) { throw primary }
            fail("leaf failure must propagate")
        } catch (caught: IllegalStateException) {
            assertTrue(generateSequence<Throwable>(caught) { it.cause }.any { it === primary })
        }
        assertEquals(0, budget.snapshot().concurrentToolsActive)
        (admission.acquire() as ToolSlotAcquisition.Granted).lease.close()
        assertEquals(0, budget.snapshot().concurrentToolsActive)
    }
}
