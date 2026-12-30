package com.rikkaminis.app.agent.runtime

import org.junit.Assert.*
import org.junit.Test

class ContextPauseReducerTest {
    private val reasons = listOf(AgentTerminalReason.CONTEXT_LIMIT_REACHED,
        AgentTerminalReason.RUN_BUDGET_EXHAUSTED, AgentTerminalReason.PROVIDER_RATE_LIMITED,
        AgentTerminalReason.IMAGE_BUDGET_EXCEEDED, AgentTerminalReason.CONTEXT_COMPACTION_PENDING)

    @Test fun `each capacity reason interrupts every active phase and preserves counters`() {
        val phases = listOf(AgentRunPhase.PREPARING, AgentRunPhase.CALLING_MODEL,
            AgentRunPhase.EXECUTING_TOOLS, AgentRunPhase.RETRYING,
            AgentRunPhase.FALLING_BACK, AgentRunPhase.COMPACTING)
        for (phase in phases) for (reason in reasons) {
            val before = AgentRunState(phase = phase, runId = "run", providerAttemptCount = 2, toolStartedCount = 3, toolFinishedCount = 3, compactCount = 1)
            val paused = (AgentRunReducer.reduce(before, AgentRunEvent.ContextPaused(reason)) as AgentRunTransition.Accepted).state
            assertEquals(AgentRunPhase.FINALIZING, paused.phase)
            assertEquals(reason, paused.terminalReason)
            assertEquals(2, paused.providerAttemptCount)
            assertEquals(3, paused.toolFinishedCount)
            val end = (AgentRunReducer.reduce(paused, AgentRunEvent.RunFinalized(AgentTerminal.INTERRUPTED)) as AgentRunTransition.Accepted).state
            assertEquals(AgentRunPhase.INTERRUPTED, end.phase)
            assertEquals(reason, end.terminalReason)
            assertFalse((AgentRunReducer.reduce(end, AgentRunEvent.RunFinalized(AgentTerminal.INTERRUPTED, reason)) as AgentRunTransition.Accepted).changed)
            assertEquals(AgentRunRejectionReason.TERMINAL_STATE_IMMUTABLE,
                (AgentRunReducer.reduce(end, AgentRunEvent.CompactionFinished()) as AgentRunTransition.Rejected).rejection.reason)
        }
    }

    @Test fun `pause cannot settle success cancellation or unrelated reason and late events cannot change it`() {
        for (reason in reasons) {
            val state = (AgentRunReducer.reduce(AgentRunState(AgentRunPhase.EXECUTING_TOOLS, "run"), AgentRunEvent.ContextPaused(reason)) as AgentRunTransition.Accepted).state
            for (terminal in listOf(AgentTerminal.SUCCEEDED, AgentTerminal.FAILED, AgentTerminal.CANCELLED)) {
                val rejected = AgentRunReducer.reduce(state, AgentRunEvent.RunFinalized(terminal)) as AgentRunTransition.Rejected
                assertEquals(AgentRunRejectionReason.CONTEXT_PAUSE_FINALIZATION_CONFLICT, rejected.rejection.reason)
            }
            assertTrue(AgentRunReducer.reduce(state, AgentRunEvent.RunFinalized(AgentTerminal.INTERRUPTED, AgentTerminalReason.PROCESS_INTERRUPTED)) is AgentRunTransition.Rejected)
            for (late in listOf(AgentRunEvent.CompactionFinished(), AgentRunEvent.ProviderAttemptStarted, AgentRunEvent.UserCancelled(), AgentRunEvent.ContextPaused(AgentTerminalReason.CONTEXT_LIMIT_REACHED))) {
                val ignored = AgentRunReducer.reduce(state, late) as AgentRunTransition.Accepted
                assertFalse(ignored.changed)
                assertEquals(state, ignored.state)
            }
        }
    }

    @Test fun `idle and unrelated typed reasons are rejected`() {
        assertEquals(AgentRunRejectionReason.RUN_NOT_STARTED,
            (AgentRunReducer.reduce(AgentRunState.initial(), AgentRunEvent.ContextPaused(reasons.first())) as AgentRunTransition.Rejected).rejection.reason)
        assertEquals(AgentRunRejectionReason.INVALID_CONTEXT_PAUSE_REASON,
            (AgentRunReducer.reduce(AgentRunState(AgentRunPhase.PREPARING, "run"), AgentRunEvent.ContextPaused(AgentTerminalReason.DEADLINE_EXCEEDED)) as AgentRunTransition.Rejected).rejection.reason)
    }
}
