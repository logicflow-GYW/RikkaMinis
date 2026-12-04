package com.rikkaminis.app.workspace

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [gpt62-memory-1204 / M-04] The one-shot "a daily log was written" signal.
 *
 * The defect: the host kept the timestamp of the FIRST write forever. A
 * successful publish clears `pendingSinceMs` in the state file, so the next
 * small edit inherited that ancient timestamp, the 24-hour max-wait already
 * looked satisfied, and the batch was sent immediately instead of
 * accumulating — "wait until it is worth a call" became "send on the first
 * small edit after any publish".
 *
 * Two halves are pinned here:
 *  - the pure consume/restore contract ([MemoryMaintenanceModel.PendingSignal],
 *    [MemoryMaintenanceModel.adoptPendingSignal]), including the concurrency
 *    case where a new write arrives while the old value is being consumed;
 *  - the end-to-end consequence through the REAL runner: after a publish, a
 *    small change must be ACCUMULATING, not DUE.
 */
class MemoryMaintenanceSignalTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val t1 = 1_788_393_600_000L
    private val hour = 60L * 60L * 1000L

    // ── pure signal contract ─────────────────────────────────────────────

    @Test
    fun take_consumesOnce() {
        val signal = MemoryMaintenanceModel.PendingSignal { t1 }
        signal.note()
        assertEquals(t1, signal.take())
        assertEquals("a consumed signal must not be handed out twice", 0L, signal.take())
        assertEquals(0L, signal.peek())
    }

    @Test
    fun note_keepsTheEarliestTimestampOfABurst() {
        // The batch window starts at the FIRST write, not the latest one.
        var now = t1
        val signal = MemoryMaintenanceModel.PendingSignal { now }
        signal.note()
        now = t1 + hour
        signal.note()
        assertEquals(t1, signal.take())
    }

    @Test
    fun aWriteArrivingAfterConsumption_isNotErased() {
        // The race the old code could not express: the consumer takes the value
        // while a fresh write is landing. Consuming must never swallow it.
        var now = t1
        val signal = MemoryMaintenanceModel.PendingSignal { now }
        signal.note()
        assertEquals(t1, signal.take())
        now = t1 + 2 * hour
        signal.note()
        assertEquals(
            "the write that landed after the consumption must start its own clock",
            t1 + 2 * hour,
            signal.take(),
        )
    }

    @Test
    fun restore_putsBackAFailedPersistence() {
        val signal = MemoryMaintenanceModel.PendingSignal { t1 }
        signal.note()
        val taken = signal.take()
        signal.restore(taken)
        assertEquals(t1, signal.take())
    }

    @Test
    fun restore_neverOverwritesANewerSignal() {
        var now = t1
        val signal = MemoryMaintenanceModel.PendingSignal { now }
        val stale = t1
        now = t1 + 3 * hour
        signal.note()
        signal.restore(stale)
        assertEquals(
            "a failed write must not move the batch clock backwards past a newer write",
            t1 + 3 * hour,
            signal.take(),
        )
    }

    @Test
    fun adoptPendingSignal_onlyStartsAClockThatIsNotRunning() {
        val fresh = MemoryMaintenanceModel.State(pendingSinceMs = 0L)
        assertEquals(t1, MemoryMaintenanceModel.adoptPendingSignal(fresh, t1).pendingSinceMs)
        assertEquals(
            "a running clock owns its start time; a late signal must not restamp it",
            t1 - 5 * hour,
            MemoryMaintenanceModel.adoptPendingSignal(
                MemoryMaintenanceModel.State(pendingSinceMs = t1 - 5 * hour), t1,
            ).pendingSinceMs,
        )
        assertEquals(
            "no signal means no change",
            0L,
            MemoryMaintenanceModel.adoptPendingSignal(fresh, 0L).pendingSinceMs,
        )
    }

    // ── end-to-end: the consequence the user felt ────────────────────────

    private fun log(dir: File, entries: Int, tag: String = "甲") {
        File(dir, "2026-09-01.md").writeText(
            (1..entries).joinToString("\n\n") {
                "<!-- 2026-09-01 10:00:00 -->\n## $tag 条目$it\n用户确认：规则已落地，必须遵守"
            },
        )
    }

    private fun stateFileOf(dir: File) =
        File(tmp.root, "state-${dir.name}.json")

    private fun seed(state: File, pendingSinceMs: Long) {
        state.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = true,
                    primaryEntryId = "primary",
                    callsDay = "2026-09-03",
                    pendingSinceMs = pendingSinceMs,
                ),
            ),
        )
    }

    @Test
    fun afterAPublish_aSmallChangeStartsItsOwnWaitWindow() = runBlocking {
        val dir = tmp.newFolder("memory")
        // Two entries only: far below both thresholds (20 entries / 16 KiB).
        log(dir, 2)
        val state = stateFileOf(dir)
        // Cycle 1 is armed past the 24h wait, i.e. the state a first real write
        // leaves when the app was closed for a while.
        seed(state, pendingSinceMs = t1 - 25 * hour)

        var now = t1
        val answer = MemoryMaintenanceRunner.ModelOutcome.Answer(
            """{"rules":[{"text":"规则已落地","sources":["2026-09-01.md"],"quote":"已落地"}]}""",
        )

        fun buildRunner(calls: IntArray? = null) = MemoryMaintenanceRunner(
            dir, state,
            { _, _, _ -> calls?.let { it[0]++ }; answer },
            { now }, { setOf("primary") },
        )

        val first = buildRunner()
        first.runOnce()
        assertEquals(
            "the first batch must publish",
            MemoryMaintenanceModel.STATUS_PUBLISHED,
            first.loadState().lastStatus,
        )
        assertEquals(
            "a successful publish clears the batch clock",
            0L,
            first.loadState().pendingSinceMs,
        )

        // Ten hours later the user writes ONE more line. The host's syncConfig
        // is the production path that adopts and CONSUMES the signal; it is
        // mirrored here because the Android prefs read it also does is not
        // available on the JVM (the probe pins that Host really calls take()).
        now = t1 + 10 * hour
        File(dir, "2026-09-01.md").appendText(
            "\n\n<!-- 2026-09-01 20:00:00 -->\n## 甲 补记\n用户确认：又落地一条\n",
        )
        val signal = MemoryMaintenanceModel.PendingSignal { now }
        signal.note()
        val calls = intArrayOf(0)
        val second = buildRunner(calls)
        second.saveState(
            MemoryMaintenanceModel.adoptPendingSignal(second.loadState(), signal.take()),
        )
        assertEquals("syncConfig consumed the signal", 0L, signal.peek())

        // The next cycle must NOT send: three entries is still accumulation, and
        // the clock starts NOW, not at t1.
        val outcome = second.runOnce()
        assertEquals(
            "a small change right after a publish must accumulate, not fire — the old code " +
                "restamped it with the FIRST write's timestamp and the 24h wait looked expired",
            0,
            calls[0],
        )
        assertEquals(MemoryMaintenanceModel.STATUS_ACCUMULATING, outcome.status)
        assertEquals(
            "the new batch clock starts at the new write",
            now,
            second.loadState().pendingSinceMs,
        )
    }

    @Test
    fun theOldBugShape_isActuallyCaught() {
        // The same inputs as above but with the OLD behaviour (a never-consumed
        // timestamp restamped onto the cleared clock). The stamp is from the
        // FIRST write of the install, so by now it is well past the 24-hour
        // max-wait: the policy says DUE and the small change is sent
        // immediately. This is what makes the test above a real regression arm
        // rather than a tautology — it pins the decision the fix changes.
        val trigger = MemoryMaintenancePolicy.decide(
            enabled = true,
            pendingEntries = 2,
            pendingBytes = 200L,
            pendingSinceMs = t1,              // the ancient, never-consumed stamp
            nowMs = t1 + 30 * hour,
            inFlight = false,
            nextAttemptAtMs = 0L,
            callsToday = 0,
        )
        assertEquals(
            "with the stale stamp the 24h wait looks long expired — that is the bug",
            MemoryMaintenancePolicy.Trigger.DUE,
            trigger,
        )
        val fixed = MemoryMaintenancePolicy.decide(
            enabled = true,
            pendingEntries = 2,
            pendingBytes = 200L,
            pendingSinceMs = t1 + 30 * hour,  // the fresh write's own time
            nowMs = t1 + 30 * hour,
            inFlight = false,
            nextAttemptAtMs = 0L,
            callsToday = 0,
        )
        assertEquals(
            MemoryMaintenancePolicy.Trigger.ACCUMULATING,
            fixed,
        )
    }

    @Test
    fun aSignalIsNotAdoptedWhenTheClockIsAlreadyRunning() {
        // The state file may already carry a clock started by the runner's own
        // scan; a late host signal must not move it.
        val state = MemoryMaintenanceModel.State(pendingSinceMs = t1 + 2 * hour)
        val adopted = MemoryMaintenanceModel.adoptPendingSignal(state, t1)
        assertEquals(t1 + 2 * hour, adopted.pendingSinceMs)
        assertFalse("adopting must be a no-op here", adopted != state)
        assertNull(state.claim)
    }
}
