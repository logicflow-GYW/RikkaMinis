package com.rikkaminis.app.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [memory-maintenance-batch-1203] Batch trigger contract.
 *
 * The product rule has three racing conditions; each one must fire ON ITS OWN
 * and none of them may fire below its threshold. The reverse arms matter as
 * much as the forward ones: a trigger that fires "whenever something changed"
 * would send a model request per memory_write.
 */
class MemoryMaintenancePolicyTest {

    private fun decide(
        entries: Int = 0,
        bytes: Long = 0,
        waitedMs: Long = 0,
        enabled: Boolean = true,
        inFlight: Boolean = false,
        nextAttemptAtMs: Long = 0,
        callsToday: Int = 0,
    ) = MemoryMaintenancePolicy.decide(
        enabled = enabled,
        pendingEntries = entries,
        pendingBytes = bytes,
        pendingSinceMs = 1_000_000L - waitedMs,
        nowMs = 1_000_000L,
        inFlight = inFlight,
        nextAttemptAtMs = nextAttemptAtMs,
        callsToday = callsToday,
    )

    // ── forward: each threshold fires alone ──────────────────────────────

    @Test
    fun entryThreshold_alone_fires() {
        assertEquals(
            MemoryMaintenancePolicy.Trigger.DUE,
            decide(entries = MemoryMaintenancePolicy.TRIGGER_ENTRIES),
        )
    }

    @Test
    fun byteThreshold_alone_fires() {
        assertEquals(
            MemoryMaintenancePolicy.Trigger.DUE,
            decide(bytes = MemoryMaintenancePolicy.TRIGGER_BYTES.toLong()),
        )
    }

    @Test
    fun maxWait_alone_fires() {
        assertEquals(
            MemoryMaintenancePolicy.Trigger.DUE,
            decide(entries = 1, bytes = 100, waitedMs = MemoryMaintenancePolicy.MAX_WAIT_MS),
        )
    }

    // ── reverse: below every threshold nothing fires ─────────────────────

    @Test
    fun belowEveryThreshold_accumulates() {
        assertEquals(
            MemoryMaintenancePolicy.Trigger.ACCUMULATING,
            decide(
                entries = MemoryMaintenancePolicy.TRIGGER_ENTRIES - 1,
                bytes = MemoryMaintenancePolicy.TRIGGER_BYTES - 1L,
                waitedMs = MemoryMaintenancePolicy.MAX_WAIT_MS - 1,
            ),
        )
    }

    @Test
    fun nothingPending_isNotDue() {
        assertEquals(MemoryMaintenancePolicy.Trigger.NOTHING_PENDING, decide())
    }

    @Test
    fun disabled_neverFires_evenWhenDue() {
        assertEquals(
            MemoryMaintenancePolicy.Trigger.DISABLED,
            decide(entries = 999, bytes = 999_999, enabled = false),
        )
    }

    // ── concurrency / budget / backoff ───────────────────────────────────

    @Test
    fun inFlight_secondTriggerIsBusy() {
        assertEquals(
            MemoryMaintenancePolicy.Trigger.BUSY,
            decide(entries = 999, inFlight = true),
        )
    }

    @Test
    fun backoffWindow_blocksUntilElapsed() {
        assertEquals(
            MemoryMaintenancePolicy.Trigger.BACKOFF,
            decide(entries = 999, nextAttemptAtMs = 1_000_001L),
        )
        assertEquals(
            MemoryMaintenancePolicy.Trigger.DUE,
            decide(entries = 999, nextAttemptAtMs = 1_000_000L),
        )
    }

    @Test
    fun dailyBudget_capsCalls() {
        assertEquals(
            MemoryMaintenancePolicy.Trigger.BUDGET_EXHAUSTED,
            decide(entries = 999, callsToday = MemoryMaintenancePolicy.MAX_CALLS_PER_DAY),
        )
        assertEquals(
            MemoryMaintenancePolicy.Trigger.DUE,
            decide(entries = 999, callsToday = MemoryMaintenancePolicy.MAX_CALLS_PER_DAY - 1),
        )
    }

    // ── batch splitting ──────────────────────────────────────────────────

    @Test
    fun takeBatch_boundsSources() {
        val many = (1..20).map { MemoryMaintenancePolicy.SourceSize("2026-09-%02d.md".format(it), 1024, 5) }
        val batch = MemoryMaintenancePolicy.takeBatch(many)
        assertEquals(MemoryMaintenancePolicy.BATCH_MAX_SOURCES, batch.size)
    }

    @Test
    fun takeBatch_stopsAtByteBudget() {
        val big = listOf(
            MemoryMaintenancePolicy.SourceSize("2026-09-01.md", 90_000, 10),
            MemoryMaintenancePolicy.SourceSize("2026-09-02.md", 90_000, 10),
        )
        assertEquals(1, MemoryMaintenancePolicy.takeBatch(big).size)
    }

    @Test
    fun takeBatch_oversizedSingleSource_isRefused() {
        // [premerge-1203] This used to assert the opposite ("a single log
        // bigger than the cap is still taken"). That behaviour was the bug: a
        // 140 KB CJK log became a 422 KB prompt — 3.3× the declared cap, on a
        // phone, on the user's bill. The cap is a promise, so an oversized
        // source yields an EMPTY batch and the caller parks it as un-sendable
        // (fail closed) instead of silently overshooting.
        val huge = listOf(MemoryMaintenancePolicy.SourceSize("2026-09-01.md", 5_000_000, 400))
        assertTrue(MemoryMaintenancePolicy.takeBatch(huge).isEmpty())
        assertFalse(MemoryMaintenancePolicy.fitsOneBatch(huge.single()))
    }

    @Test
    fun takeBatch_sourceExactlyAtTheCap_isTaken() {
        // The boundary must stay inclusive, or a log that fits is refused.
        val atCap = listOf(
            MemoryMaintenancePolicy.SourceSize(
                "2026-09-01.md", MemoryMaintenancePolicy.BATCH_MAX_BYTES.toLong(), 5,
            ),
        )
        assertEquals(1, MemoryMaintenancePolicy.takeBatch(atCap).size)
        assertTrue(MemoryMaintenancePolicy.fitsOneBatch(atCap.single()))
    }

    @Test
    fun takeBatch_entryCapAloneAlsoRefuses() {
        // Bytes are not the only cap: an entry-dense log must fail closed too.
        val dense = listOf(
            MemoryMaintenancePolicy.SourceSize(
                "2026-09-01.md", 1024, MemoryMaintenancePolicy.BATCH_MAX_ENTRIES + 1,
            ),
        )
        assertTrue(MemoryMaintenancePolicy.takeBatch(dense).isEmpty())
    }

    @Test
    fun takeBatch_empty_isEmpty() {
        assertTrue(MemoryMaintenancePolicy.takeBatch(emptyList()).isEmpty())
    }

    // ── backoff shape ────────────────────────────────────────────────────

    @Test
    fun backoff_isBoundedAndMonotonic() {
        val d0 = MemoryMaintenancePolicy.backoffMs(0)
        val d1 = MemoryMaintenancePolicy.backoffMs(1)
        val d2 = MemoryMaintenancePolicy.backoffMs(2)
        val d9 = MemoryMaintenancePolicy.backoffMs(9)
        assertTrue(d0 < d1 && d1 < d2)
        assertEquals(d2, d9)
        assertEquals(d0, MemoryMaintenancePolicy.backoffMs(-3))
    }
}
