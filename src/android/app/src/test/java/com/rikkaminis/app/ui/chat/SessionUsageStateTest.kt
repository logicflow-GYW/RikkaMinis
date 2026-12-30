package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.data.model.LLMModel.ContextWindowSource
import com.rikkaminis.app.data.routing.MemberHealth
import org.junit.Assert.*
import org.junit.Test

class SessionUsageStateTest {
    private fun budget() = AgentExecutionBudget(0, 10_000, 20, 30, 40, 6, 3, 2, null) { 0 }

    @Test fun effectiveWindowFollowsModelAndGroupIndependentlyOfLastReport() {
        val report = 36_200
        val initial = UsageWindow(128_000, ContextWindowSource.EXPLICIT, null)
        assertFalse(initial.exceededBy(report))
        val smaller = initial.copy(effective = 32_000, groupLimit = 64_000)
        assertTrue(smaller.exceededBy(report))
        assertFalse(smaller.exceededBy(null))
        assertFalse(smaller.exceededBy(32_000))
        assertFalse(smaller.groupApplied)
        val limited = initial.copy(effective = 32_000, groupLimit = 32_000, modelLimit = 128_000)
        assertTrue(limited.groupApplied)
        assertFalse(limited.copy(modelLimit = 32_000).groupApplied)
        val estimate = initial.copy(modelSource = ContextWindowSource.HEURISTIC)
        assertTrue(estimate.estimated)
        assertFalse(estimate.groupApplied)
        assertTrue(estimate.copy(effective = 256_000, groupLimit = 256_000).groupApplied)
        assertFalse(UsageWindow(null, null, null).exceededBy(report))
    }

    @Test fun eachActualLimitIsNamedAtTheTenthBoundary() {
        val budget = budget()
        repeat(17) { budget.consumeTurn() }
        repeat(26) { budget.consumeProviderAttempt() }
        repeat(35) { budget.consumeToolCall() }
        assertTrue(budget.displayBudget().lowLimits.isEmpty())
        budget.consumeToolCall()
        assertEquals(listOf(UsageLimit.TOOLS), budget.displayBudget().lowLimits)
        budget.consumeProviderAttempt()
        budget.consumeTurn()
        val view = budget.displayBudget()
        assertEquals(listOf(UsageLimit.TURNS, UsageLimit.ATTEMPTS, UsageLimit.TOOLS), view.lowLimits)
        assertEquals(UsageLimit.entries, view.copy(remaining = view.remaining.copy(millisRemaining = 1000)).lowLimits)
        assertFalse(view.copy(remaining = view.remaining.copy(millisRemaining = 1001)).lowTime)
    }

    @Test fun slotWaitPrecedesRunningOnlyForAnAdmittedStreamWithoutItsOwnBudget() {
        val budget = budget().displayBudget()
        assertEquals(UsageStatus.Queued, usageStatus(true, null, null, null, 0, queued = true))
        // A resumed turn may retain its saved pause until it acquires the slot.
        assertEquals(UsageStatus.Queued, usageStatus(true, null, "context_limit", null, 0, queued = true))
        assertEquals(UsageStatus.Running(null), usageStatus(true, null, null, null, 0, queued = false))
        assertEquals(UsageStatus.Running(budget), usageStatus(true, budget, null, null, 0, queued = true))
        assertEquals(UsageStatus.Pause.CONTEXT, usageStatus(false, null, "context_limit", null, 0, queued = true))
        assertNull(usageStatus(false, null, null, null, 0, queued = true))
    }

    @Test fun idleStreamingAndDurablePausesHaveDistinctStates() {
        assertNull(usageStatus(false, null, null, null, 0))
        assertEquals(UsageStatus.Pause.INTERRUPTED, usageStatus(false, null, null, null, 0, resumable = true))
        assertNull(usageStatus(false, null, null, null, 0, failedRequest = true, resumable = true))
        val active = budget().displayBudget()
        assertEquals(UsageStatus.Running(active), usageStatus(true, active, "context_limit", null, 0))
        assertEquals(UsageStatus.Running(null), usageStatus(true, null, null, null, 0))
        for ((reason, expected) in mapOf(
            "context_limit" to UsageStatus.Pause.CONTEXT,
            "image_budget" to UsageStatus.Pause.IMAGE,
            "compact_in_flight" to UsageStatus.Pause.COMPACT,
            "preparing_request" to UsageStatus.Pause.PENDING_SEND,
            "run_budget_turn_limit" to UsageStatus.BudgetPause("turn_limit"),
            "run_budget_tool_call_limit" to UsageStatus.BudgetPause("tool_call_limit"),
        )) assertEquals(expected, usageStatus(false, active, reason, null, 0))
    }

    @Test fun waitsRequireARealDeadlineAndFollowExtensionsWithoutInventingAutoResume() {
        val hold = MemberHealth.Cooling(85_000)
        val local = hold.copy(providerDirected = false)
        val quota = local.copy(quotaExhausted = true, untilMs = Long.MAX_VALUE)
        fun status(reason: String?, cooldown: MemberHealth.Cooling?, limited: Boolean = false) =
            usageStatus(false, null, reason, cooldown, 1000, failedRequest = limited, providerLimited = limited)
        assertNull(status(null, quota))
        assertEquals(UsageStatus.Pause.QUOTA, status(null, quota, limited = true))
        assertEquals(UsageStatus.Pause.QUOTA, status("rate_wait_5000", quota))
        assertEquals(UsageStatus.RateLimit("0:01:24", RateAction.AUTO), status("rate_wait_5000", hold))
        assertEquals(UsageStatus.RateLimit("0:01:24", RateAction.MANUAL), status("rate_manual_5000", hold))
        assertEquals(UsageStatus.RateLimit(null, RateAction.RETRY), status("rate_wait_invalid", local))
        assertEquals(UsageStatus.RateLimit(null, RateAction.RETRY), status(null, local, limited = true))
        assertEquals(UsageStatus.RateLimit(null, RateAction.MANUAL), status("rate_manual_1000", null))
        assertEquals(UsageStatus.RateLimit("0:00:01", RateAction.AUTO), status("rate_wait_1001", null))
    }

    @Test fun anotherChatsCooldownCannotTurnAnUnrelatedErrorIntoAProviderRefusal() {
        val network = ChatMessage("row", "assistant", "", error = "offline")
        val refused = network.copy(error = "quota", limitedRoute = "a")
        val hold = MemberHealth.Cooling(Long.MAX_VALUE, providerDirected = false, quotaExhausted = true)
        fun status(row: ChatMessage, route: String) = usageStatus(
            false, null, null, hold, 1000, failedRequest = row.error != null,
            resumable = true, providerLimited = row.hasProviderLimit(route),
        )
        assertNull(status(network, "a"))
        assertNull(status(refused, "b"))
        assertEquals(UsageStatus.Pause.QUOTA, status(refused, "a"))
        assertEquals(UsageStatus.Pause.INTERRUPTED, status(refused.copy(error = null), "a"))
    }
}
