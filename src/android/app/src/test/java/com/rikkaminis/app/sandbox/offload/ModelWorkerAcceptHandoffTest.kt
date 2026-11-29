package com.rikkaminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Real production arbitration (ModelExecutionHandoff / ModelServiceAcceptBudget),
 * compiled from the repository sources — no hand-copied decisions.
 *
 * Covers ADDENDUM-1/2: duplicate delivery of one run must never execute twice,
 * a kill decision must see a published-but-unaccepted run, and the client
 * budget is one bounded window per logical request.
 */
class ModelWorkerAcceptHandoffTest {

    private fun root(): File = Files.createTempDirectory("handoff").toFile()

    private fun runDir(root: File, id: String = "abc", published: Boolean = true): File {
        val d = File(root, "run-$id")
        d.mkdirs()
        File(d, ModelExecutionMailbox.FILE_REQUEST).writeText("{}")
        if (published) ModelExecutionHandoff.publishLease(d, 30_000L)
        return d
    }

    private fun claim(dir: File): Boolean = ModelExecutionHandoff.tryClaim(dir) { 1_000L }

    @Test
    fun `a late delivery without a cancel tombstone cannot create an owner`() {
        val d = runDir(root())
        assertFalse(ModelExecutionHandoff.tryClaim(d) { 30_000L })
        assertFalse(File(d, ModelExecutionHandoff.CLAIM).exists())
    }

    @Test
    fun `a delivery that expires during claim cannot proceed to provider`() {
        val d = runDir(root())
        val ticks = listOf(29_999L, 30_000L).iterator()
        assertFalse(ModelExecutionHandoff.tryClaim(d) { ticks.next() })
        assertFalse(ModelExecutionHandoff.canAccept(d, 30_000L))
        assertFalse("no takeover after an ambiguous claim", claim(d))
    }

    @Test
    fun `second publication cannot renew the deadline`() {
        val d = runDir(root())
        ModelExecutionHandoff.publishLease(d, 30_000L)
        assertTrue(runCatching { ModelExecutionHandoff.publishLease(d, 40_000L) }.isFailure)
        assertFalse(ModelExecutionHandoff.canAccept(d, 30_000L))
    }

    // ── one owner per run ────────────────────────────────────────────────

    @Test
    fun `the same run delivered twice only claims once`() {
        val d = runDir(root())
        assertTrue(claim(d))
        assertFalse("a second intent for the same run must not execute", claim(d))
    }

    @Test
    fun `a dead owner's claim is never taken over`() {
        val d = runDir(root())
        // Simulate an owner that died before its first beat: claim on disk, no beat.
        File(d, ModelExecutionHandoff.CLAIM).createNewFile()
        assertFalse(claim(d))
        assertFalse("claim alone is not acceptance", ModelExecutionHandoff.accepted(d))
    }

    @Test
    fun `cancel before a late delivery kills the claim`() {
        val d = runDir(root())
        ModelExecutionMailbox.writeCancel(d)
        assertFalse(claim(d))
    }

    @Test
    fun `cancel after claim stops it before provider work`() {
        val d = runDir(root())
        assertTrue(claim(d))
        ModelExecutionMailbox.writeCancel(d)
        assertTrue(ModelExecutionHandoff.stopped(d))
    }

    @Test
    fun `a terminal run never claims again`() {
        val d = runDir(root())
        assertTrue(ModelExecutionRunDir.writeTerminal(d))
        assertFalse(claim(d))
    }

    // ── acceptance needs identity + claim + fresh beat ───────────────────

    @Test
    fun `acceptance needs the run-bound pid ref and a fresh beat`() {
        val d = runDir(root(), "xyz")
        assertTrue(claim(d))
        assertFalse("claim only", ModelExecutionHandoff.accepted(d))

        assertTrue(ModelExecutionRunDir.writeWorkerPid(d, ModelExecutionRunDir.WorkerProcessRef(
            pid = 4242, runId = "xyz", nonce = "n", processName = "", startedAtMs = 1L, procStartTicks = 1L,
        )))
        assertFalse("pid ref but no beat", ModelExecutionHandoff.accepted(d))

        assertTrue(ModelExecutionRunDir.touchLivenessBeat(d))
        assertTrue("claim + matching ref + fresh beat", ModelExecutionHandoff.accepted(d))
    }

    @Test
    fun `a stale beat is not acceptance`() {
        val d = runDir(root(), "old")
        assertTrue(claim(d))
        ModelExecutionRunDir.writeWorkerPid(d, ModelExecutionRunDir.WorkerProcessRef(
            pid = 4243, runId = "old", nonce = "n", processName = "", startedAtMs = 1L, procStartTicks = 1L,
        ))
        val beat = File(d, ModelExecutionRunDir.FILE_LIVENESS_BEAT)
        beat.writeText("{\"at\":1}")
        beat.setLastModified(System.currentTimeMillis() - ModelExecutionRunDir.LIVENESS_STALE_MS - 5_000)
        assertFalse(ModelExecutionHandoff.accepted(d))
    }

    // ── the kill gate sees published work ───────────────────────────────

    @Test
    fun `a published-unaccepted run defers the reap within its deadline`() {
        val r = root()
        val d = runDir(r, published = false)
        assertFalse("no lease yet: not a published run", ModelExecutionHandoff.hasUnacceptedRun(r, 1_000L))
        ModelExecutionHandoff.publishLease(d, 30_000L)
        assertTrue("published, unaccepted, in budget", ModelExecutionHandoff.hasUnacceptedRun(r, 1_000L))
        assertFalse("budget over: late intent can no longer be saved", ModelExecutionHandoff.hasUnacceptedRun(r, 30_001L))
    }

    @Test
    fun `an accepted run does not block the reap`() {
        val r = root()
        val d = runDir(r, "live")
        assertTrue(claim(d))
        ModelExecutionRunDir.writeWorkerPid(d, ModelExecutionRunDir.WorkerProcessRef(
            pid = 4244, runId = "live", nonce = "n", processName = "", startedAtMs = 1L, procStartTicks = 1L,
        ))
        ModelExecutionRunDir.touchLivenessBeat(d)
        ModelExecutionHandoff.publishLease(d, 30_000L)
        assertFalse(ModelExecutionHandoff.hasUnacceptedRun(r, 1_000L))
    }

    @Test
    fun `a cancelled published run does not block the reap`() {
        val r = root()
        val d = runDir(r)
        ModelExecutionHandoff.publishLease(d, 30_000L)
        ModelExecutionMailbox.writeCancel(d)
        assertFalse(ModelExecutionHandoff.hasUnacceptedRun(r, 1_000L))
    }

    @Test
    fun `an unreadable lease is treated as live, not as permission to kill`() {
        val r = root()
        val d = runDir(r)
        File(d, ModelExecutionHandoff.LEASE).writeText("not-a-number")
        assertTrue(ModelExecutionHandoff.hasUnacceptedRun(r, 1_000L))
    }

    // ── publication lock is exclusive (the TOCTOU window) ───────────────

    @Test
    fun `one publisher holds the handoff lock at a time`() {
        val r = root()
        val first = ModelExecutionHandoff.tryLock(r)
        assertNotNull(first)
        assertNull("a concurrent publisher/kill must not run inside the window", ModelExecutionHandoff.tryLock(r))
        first!!.close()
        val second = ModelExecutionHandoff.tryLock(r)
        assertNotNull("lock is re-acquirable after release", second)
        second!!.close()
    }

    @Test
    fun `fifty rounds in each dispatch window block a concurrent reap then claim once`() {
        for (spacing in listOf(listOf(0L, 10L, 25L, 50L), listOf(50L, 75L, 120L, 200L))) {
            val r = root()
            var finishedAt = 0L
            repeat(50) { i ->
                val now = finishedAt + spacing[i % spacing.size]
                val d = runDir(r, "r$i", published = false)
                ModelExecutionHandoff.tryLock(r)!!.use {
                    ModelExecutionHandoff.publishLease(d, now + 30_000L)
                    assertNull("reaper overlaps publication in round $i", ModelExecutionHandoff.tryLock(r))
                }
                ModelExecutionHandoff.tryLock(r)!!.use {
                    assertTrue("reaper in the same tick missed round $i", ModelExecutionHandoff.hasUnacceptedRun(r, now))
                }
                assertTrue("round $i claim", ModelExecutionHandoff.tryClaim(d) { now })
                assertFalse("round $i duplicate", ModelExecutionHandoff.tryClaim(d) { now })
                assertTrue(ModelExecutionRunDir.writeTerminal(d))
                finishedAt = now + 1L
            }
        }
    }

    // ── one bounded budget per logical request ──────────────────────────

    @Test
    fun `budget shape halves the window and redispatches once`() {
        var now = 0L
        val b = ModelServiceAcceptBudget(30_000L) { now }
        assertEquals(ModelServiceAcceptBudget.Action.WAIT, b.decide("run-a", false, false, false))
        now = 14_999L
        assertEquals(ModelServiceAcceptBudget.Action.WAIT, b.decide("run-a", false, false, false))
        now = 15_000L
        assertEquals(ModelServiceAcceptBudget.Action.REDISPATCH, b.decide("run-a", false, false, false))
        now = 20_000L
        assertEquals("recovery is capped at one", ModelServiceAcceptBudget.Action.WAIT, b.decide("run-a", false, false, false))
        now = 30_000L
        assertEquals(ModelServiceAcceptBudget.Action.EXPIRED, b.decide("run-a", false, false, false))
        assertEquals(1, b.redispatches())
    }

    @Test
    fun `acceptance sticks past the deadline and survives recovery`() {
        var now = 0L
        val b = ModelServiceAcceptBudget(5_000L) { now }
        now = 1_000L
        assertEquals(ModelServiceAcceptBudget.Action.ACCEPTED, b.decide("run-a", false, true, false))
        now = 99_000L
        assertEquals("healthy long queue must not be killed", ModelServiceAcceptBudget.Action.ACCEPTED, b.decide("run-a", false, false, false))
    }

    @Test
    fun `output counts as acceptance and a finished run wins over expiry`() {
        var now = 0L
        val b = ModelServiceAcceptBudget(5_000L) { now }
        assertEquals(ModelServiceAcceptBudget.Action.ACCEPTED, b.decide("run-a", false, false, true))
        now = 10_000L
        assertEquals(ModelServiceAcceptBudget.Action.FINISHED, b.decide("run-b", true, false, false))
    }

    @Test
    fun `legitimate new run starts a deadline but preserves the spent recovery allowance`() {
        var now = 0L
        val b = ModelServiceAcceptBudget(30_000L) { now }
        now = 15_000L
        assertEquals(ModelServiceAcceptBudget.Action.REDISPATCH, b.decide("first", false, false, false))
        now = 15_100L
        assertEquals(ModelServiceAcceptBudget.Action.ACCEPTED, b.decide("first", false, true, false))
        now = 50_000L
        b.beginNewRun()
        assertEquals(80_000L, b.deadlineMs)
        assertEquals(1, b.redispatches())
        assertTrue(b.needsAcceptance("first"))
        now = 65_000L
        assertEquals(ModelServiceAcceptBudget.Action.WAIT, b.decide("next", false, false, false))
        now = 80_000L
        assertEquals(ModelServiceAcceptBudget.Action.EXPIRED, b.decide("next", false, false, false))
    }

    @Test
    fun `the two ends of the range behave as bounded windows`() {
        for (sec in listOf(5L, 60L)) {
            var now = 0L
            val b = ModelServiceAcceptBudget(sec * 1000L) { now }
            now = sec * 1000L - 1
            assertTrue("must not expire one ms early at ${sec}s", b.decide("r", false, false, false) != ModelServiceAcceptBudget.Action.EXPIRED)
            now = sec * 1000L
            assertEquals(ModelServiceAcceptBudget.Action.EXPIRED, b.decide("r", false, false, false))
        }
    }
}
