package com.rikkaminis.app.agent.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ChildDispatchPolicyTest {
    private fun budget(attempts: Int = 40, clock: () -> Long = { 0L }) = AgentExecutionBudget(
        0L, 600_000L, 32, attempts, 48, 24, 4, 2, null, clock,
    )

    @Test fun twoConcurrentCallsCanCommitOnlyOneChildAndOneProviderCharge() {
        val session = "race"
        val b = budget()
        ParentRunDispatches.register(session, "run", b)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val commits = AtomicInteger()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val calls = (1..2).map { pool.submit<String?> {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                ParentRunDispatches.admit(session, "run") { commits.incrementAndGet(); Unit }
            } }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val reasons = calls.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, reasons.count { it == null })
            assertEquals(1, reasons.count { it == "parent_run_child_capacity" })
            assertEquals(1, commits.get())
            assertEquals(1, b.snapshot().providerAttemptsUsed)
        } finally {
            pool.shutdownNow()
            ParentRunDispatches.unregister(session, "run")
        }
    }

    @Test fun failedReceiptCommitOrRefusedOwnerSpendsNoChildOrProviderQuota() {
        val b = budget()
        ParentRunDispatches.register("commit", "r", b)
        try {
            assertEquals("dispatch_owner_changed", ParentRunDispatches.admit("commit", "r", { false }) {
                fail("changed owner must not publish")
            })
            try {
                ParentRunDispatches.admit("commit", "r") { throw IllegalStateException("disk full") }
                fail("disk failure must propagate")
            } catch (_: IllegalStateException) { }
            assertEquals(0, b.snapshot().providerAttemptsUsed)
            assertNull(ParentRunDispatches.admit("commit", "r") {})
            assertEquals(1, b.snapshot().providerAttemptsUsed)
        } finally { ParentRunDispatches.unregister("commit", "r") }
    }

    @Test fun staleRunAndLateCleanupCannotBorrowOrRemoveTheReplacementRun() {
        val old = budget()
        val fresh = budget()
        ParentRunDispatches.register("replacement", "old", old)
        ParentRunDispatches.register("replacement", "new", fresh)
        ParentRunDispatches.unregister("replacement", "old")
        try {
            assertEquals("parent_run_unavailable", ParentRunDispatches.admit("replacement", "old") { fail() })
            assertNull(ParentRunDispatches.admit("replacement", "new") {})
            assertEquals(0, old.snapshot().providerAttemptsUsed)
            assertEquals(1, fresh.snapshot().providerAttemptsUsed)
        } finally { ParentRunDispatches.unregister("replacement", "new") }
    }

    @Test fun deadlineExhaustedProviderAndChildEnvelopeAllRefuseWithoutPublication() {
        val conditions = listOf(
            Triple(budget(clock = { 600_000 }), false, "parent_deadline_reached"),
            Triple(budget(attempts = 0), false, "parent_provider_attempt_limit"),
            Triple(budget(), true, "dispatch_nested"),
        )
        for ((index, condition) in conditions.withIndex()) {
            val (b, child, reason) = condition
            val sid = "condition-$index"
            ParentRunDispatches.register(sid, "r", b, child)
            try {
                assertEquals(reason, ParentRunDispatches.admit(sid, "r") { fail("must not publish") })
                assertEquals(0, b.snapshot().providerAttemptsUsed)
            } finally { ParentRunDispatches.unregister(sid, "r") }
        }
    }

    @Test fun childPolicyCapsUseExistingCountersAndLeaveTokenAccountingUnknown() {
        val c = ChildDispatchPolicy.ceiling
        assertEquals(600_000L, c.deadlineMs)
        assertEquals(32, c.maxTurns)
        assertEquals(32, c.maxProviderAttempts)
        assertEquals(48, c.maxToolCalls)
        assertEquals(24, c.maxShellCommands)
        assertEquals(4, c.maxCompactionCalls)
        assertEquals(2, c.maxConcurrentTools)
        assertNull(c.maxEstimatedTokens)
        assertEquals(1, ChildDispatchPolicy.cap(1, c.maxConcurrentTools))
        val b = budget(attempts = c.maxProviderAttempts!!)
        repeat(32) { assertEquals(BudgetDecision.Allowed, b.consumeProviderAttempt()) }
        assertEquals(BudgetDecision.Denied(BudgetExhaustedReason.PROVIDER_ATTEMPT_LIMIT), b.consumeProviderAttempt())
        repeat(48) { assertEquals(BudgetDecision.Allowed, b.consumeToolCall()) }
        assertEquals(BudgetDecision.Denied(BudgetExhaustedReason.TOOL_CALL_LIMIT), b.consumeToolCall())
        repeat(24) { assertEquals(BudgetDecision.Allowed, b.consumeShellCommand()) }
        assertEquals(BudgetDecision.Denied(BudgetExhaustedReason.SHELL_COMMAND_LIMIT), b.consumeShellCommand())
        repeat(4) { assertEquals(BudgetDecision.Allowed, b.consumeCompaction()) }
        assertEquals(BudgetDecision.Denied(BudgetExhaustedReason.COMPACTION_CALL_LIMIT), b.consumeCompaction())
        repeat(2) { assertEquals(BudgetDecision.Allowed, b.tryAcquireToolSlot()) }
        assertEquals(BudgetDecision.Denied(BudgetExhaustedReason.CONCURRENT_TOOLS_LIMIT), b.tryAcquireToolSlot())
        b.releaseToolSlot()
        assertEquals(BudgetDecision.Allowed, b.tryAcquireToolSlot())
        assertNull(b.snapshot().estimatedTokensUsed)
    }
}
