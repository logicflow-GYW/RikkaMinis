package com.rikkaminis.app.service

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.agent.runtime.ChildDispatchPolicy
import com.rikkaminis.app.agent.runtime.ParentRunDispatches
import com.rikkaminis.app.debug.PromptDispatchMode
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The same mode, admission transaction and envelope factories used by chat.prompt. */
class ExistingSessionChildDispatchTest {
    private fun budget() = AgentExecutionBudget(0L, 600_000L, 100, 100, 100, 100, 100, 10, null) { 0L }
    private fun task(id: String, parent: String?, target: String, mode: PromptDispatchMode) =
        DispatchTask(id, parent, target, "Running", 1L, childProfile = mode.childDispatch)

    private fun reserve(rows: MutableList<DispatchTask>, row: DispatchTask, run: String?,
        verify: (() -> Boolean)? = { true }): String? =
        DispatchAdmission.reserve({ rows.toList() }, row, 100, run, verify) { sync ->
            assertEquals(row.childProfile, sync)
            rows.add(row)
        }

    private fun assertEnvelope(mode: PromptDispatchMode, id: String, child: Boolean) {
        val envelope = mode.background(id, onEnterRun = {}) {}
        assertEquals(child, envelope.isChild)
        assertEquals(child, envelope.hasChildCeiling)
        envelope.enterRun("actual-$id")
        assertEquals(if (child) ChildDispatchPolicy.ceiling else null, envelope.ceilingFor("actual-$id"))
        assertNull(envelope.ceilingFor("foreign-run"))
    }

    @Test fun parentRunExistingSessionUsesChildModeAndCannotDispatchAgainEvenAfterCompletion() {
        val mode = PromptDispatchMode("existing", "existing-parent")
        assertFalse(mode.createSession)
        assertTrue(mode.childDispatch)
        val b = budget()
        ParentRunDispatches.register("existing-parent", "run", b)
        val rows = mutableListOf<DispatchTask>()
        try {
            assertNull(reserve(rows, task("first", "existing-parent", "existing", mode), "run"))
            assertTrue(rows.single().childProfile)
            assertEnvelope(mode, "first", true)
            rows[0] = rows[0].settle("Completed", 2L)
            assertEquals("parent_run_child_capacity",
                reserve(rows, task("second", "existing-parent", "other-existing", mode), "run"))
            assertEquals(1, rows.size)
            assertEquals(1, b.snapshot().providerAttemptsUsed)
        } finally { ParentRunDispatches.unregister("existing-parent", "run") }
    }

    @Test fun completedPriorChildMayBeContinuedByANewParentRunWithChildLimits() {
        val parent = "continuation-parent"
        val mode = PromptDispatchMode("existing-child", parent)
        val rows = mutableListOf(task("old", parent, "existing-child", mode).settle("Completed", 2L))
        val b = budget()
        ParentRunDispatches.register(parent, "new-run", b)
        try {
            assertNull(reserve(rows, task("continuation", parent, "existing-child", mode), "new-run"))
            assertEquals(2, rows.size)
            assertTrue(rows.last().childProfile)
            assertEquals(1, b.snapshot().providerAttemptsUsed)
            assertEnvelope(mode, "continuation", true)
        } finally { ParentRunDispatches.unregister(parent, "new-run") }
    }

    @Test fun ordinaryUnparentedExistingContinuationKeepsOrdinaryBudgetAndNoParentLineage() {
        val childMode = PromptDispatchMode("unresolved-child", "ordinary-parent")
        val rows = mutableListOf(task("other", "ordinary-parent", "unresolved-child", childMode))
        val ordinary = PromptDispatchMode("ordinary-existing", null)
        assertFalse(ordinary.createSession)
        assertFalse(ordinary.childDispatch)
        assertNull(reserve(rows, task("ordinary", null, "ordinary-existing", ordinary), null, null))
        assertNull(rows.last().parentId)
        assertFalse(rows.last().childProfile)
        assertEnvelope(ordinary, "ordinary", false)
    }

    @Test fun timeoutUnknownAndPausedStillBlockExistingSessionChildDispatchOnANewParentRun() {
        val parent = "unresolved-parent"
        for (status in listOf("Timeout", "Unknown", "Paused")) {
            val mode = PromptDispatchMode("next-existing", parent)
            // Legacy linked receipts must also hold the gate without the new field.
            val rows = mutableListOf(DispatchTask("prior", parent, "prior-existing", status, 1L))
            val b = budget()
            ParentRunDispatches.register(parent, "next-run", b)
            try {
                assertEquals("parent_child_capacity", reserve(rows, task("next", parent, "next-existing", mode), "next-run"))
                assertEquals(1, rows.size)
                assertEquals(0, b.snapshot().providerAttemptsUsed)
            } finally { ParentRunDispatches.unregister(parent, "next-run") }
        }
    }

    @Test fun concurrentExistingSessionDispatchesPublishOnlyOneChildAndOneParentCharge() {
        val parent = "concurrent-parent"
        val b = budget()
        val rows = mutableListOf<DispatchTask>()
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        ParentRunDispatches.register(parent, "run", b)
        try {
            val calls = (1..2).map { n -> pool.submit<String?> {
                ready.countDown()
                check(start.await(5, TimeUnit.SECONDS))
                reserve(rows, task("d$n", parent, "existing-$n", PromptDispatchMode("existing-$n", parent)), "run")
            } }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            val results = calls.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it == null })
            assertEquals(1, results.count { it == "parent_child_capacity" })
            assertEquals(1, rows.size)
            assertEquals(1, b.snapshot().providerAttemptsUsed)
        } finally {
            start.countDown()
            pool.shutdownNow()
            ParentRunDispatches.unregister(parent, "run")
        }
    }

    @Test fun missingOrChangedCallerCannotPublishAParentLinkedReceiptOrSpendQuota() {
        val parent = "owner-parent"
        val mode = PromptDispatchMode("existing", parent)
        val b = budget()
        val rows = mutableListOf<DispatchTask>()
        ParentRunDispatches.register(parent, "run", b)
        try {
            for (verify in listOf<(() -> Boolean)?>(null, { false })) {
                assertEquals("dispatch_owner_changed", reserve(rows, task("bad-owner", parent, "existing", mode), "run", verify))
                assertTrue(rows.isEmpty())
                assertEquals(0, b.snapshot().providerAttemptsUsed)
            }
            assertEquals("parent_run_unavailable", reserve(rows, task("missing-run", parent, "existing", mode), null))
            assertEquals("parent_run_unavailable", reserve(rows, task("stale-run", parent, "existing", mode), "old-run"))
            assertTrue(rows.isEmpty())
            var verifications = 0
            assertEquals("dispatch_owner_changed", reserve(rows, task("changed", parent, "existing", mode), "run") {
                ++verifications == 1
            })
            assertEquals(2, verifications)
            assertTrue(rows.isEmpty())
            assertEquals(0, b.snapshot().providerAttemptsUsed)
            val downgraded = task("downgraded", parent, "existing", mode).copy(childProfile = false)
            assertEquals("dispatch_child_required", reserve(rows, downgraded, "run"))
            assertTrue(rows.isEmpty())
            assertEquals(0, b.snapshot().providerAttemptsUsed)
        } finally { ParentRunDispatches.unregister(parent, "run") }
    }

    @Test fun newlyCreatedChildAndReusedChildUseTheSameAdmissionAndCeilingPolicy() {
        for (existing in listOf<String?>(null, "existing")) {
            val parent = "mode-parent-$existing"
            val mode = PromptDispatchMode(existing, parent)
            assertEquals(existing == null, mode.createSession)
            assertTrue(mode.childDispatch)
            val b = budget()
            val rows = mutableListOf<DispatchTask>()
            ParentRunDispatches.register(parent, "run", b)
            try {
                assertNull(reserve(rows, task("mode-child", parent, existing ?: "created", mode), "run"))
                assertTrue(rows.single().childProfile)
                assertEquals(1, b.snapshot().providerAttemptsUsed)
                assertEnvelope(mode, "mode-child", true)
            } finally { ParentRunDispatches.unregister(parent, "run") }
        }
    }
}
