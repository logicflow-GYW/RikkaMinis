package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.agent.runtime.AgentTerminal
import com.rikkaminis.app.agent.runtime.BudgetExhaustedReason
import com.rikkaminis.app.tools.AgentTraceRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ToolRunOwnershipTest {
    @Test fun `only one stop path can claim a pending turn and a committed write cannot be claimed`() {
        val owner = ToolTurnStop()
        val snapshot = ToolTurnStop.Snapshot("message", emptyList(), emptyMap(), emptyMap())
        owner.open { snapshot }
        assertSame(snapshot, owner.take())
        assertNull(owner.take())
        val writer = ToolTurnStop()
        writer.open { snapshot }
        writer.beginWrite()
        assertNull(writer.take())
    }

    @Test fun `notification begins only at dispatch and is paired on exception`() = kotlinx.coroutines.test.runTest {
        val tracker = com.rikkaminis.app.service.SessionActivityTracker
        val session = "t1-owned-activity"
        tracker.setActive(session)
        try {
            val owner = ToolTurnStop()
            assertEquals(false, tracker.isToolRunning.value)
            val failure = IllegalStateException("controlled failure")
            val thrown = runCatching {
                owner.dispatch(session, "file_read", org.json.JSONObject()) {
                    assertEquals(true, tracker.isToolRunning.value)
                    throw failure
                }
            }.exceptionOrNull()
            assertSame(failure, thrown)
            assertEquals(false, tracker.isToolRunning.value)
        } finally {
            tracker.setInactive(session, false)
        }
    }

    @Test fun `late completion cannot clear the replacement session notification`() = kotlinx.coroutines.test.runTest {
        val tracker = com.rikkaminis.app.service.SessionActivityTracker
        val session = "owned-replacement"
        tracker.setActive(session)
        try {
            val first = ToolTurnStop()
            first.dispatch(session, "file_read", org.json.JSONObject()) {
                assertEquals(true, tracker.isToolRunning.value)
                first.take()
                tracker.setInactive(session, false)
                tracker.setActive(session)
                tracker.updateToolStatus(session, "Running: read_image", "read_image", true, null)
                com.rikkaminis.app.tools.ToolExecutionResult("old result", true)
            }
            assertEquals(true, tracker.isToolRunning.value)
            tracker.clearToolRunning(com.rikkaminis.app.service.ToolOutcome.Success, session)
            assertEquals(false, tracker.isToolRunning.value)
        } finally {
            tracker.setInactive(session, false)
        }
    }

    @Test fun `late cancellation of A must not disable the single tool allowance of B`() {
        val first = ChatAgentTraceObserver(traceDirResolver = { null })
        val second = first.forNewRun()
        val nextBudget = AgentExecutionBudget(0, 100, 1, 1, 1, 1, 1, 1, null) { 0L }
        first.activeRunId = "stopped"
        first.activeRunBudget = AgentExecutionBudget(0, 100, 1, 1, 0, 1, 1, 1, null) { 0L }
        second.activeRunId = "replacement"
        second.activeRunBudget = nextBudget
        first.t7EndRun(AgentTerminal.CANCELLED, null, 1)
        assertNull(first.activeRunBudget)
        assertSame(nextBudget, second.activeRunBudget)
        assertEquals("replacement", second.activeRunId)
        fun take() = second.t7ConsumeRefusal(AgentTraceRecorder.DIMENSION_TOOL_CALLS) { it.consumeToolCall() }
        assertNull(take())
        assertEquals(BudgetExhaustedReason.TOOL_CALL_LIMIT, take())
        assertEquals(1, nextBudget.snapshot().toolCallsUsed)
    }
}
