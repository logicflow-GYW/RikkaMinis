package com.rikkaminis.app.workspace

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [parked-reason-1204] A parked batch must always say WHY, and since
 * [maint-visibility-1205] it must also say WHAT it is: waiting work.
 *
 * The shape seen on device as "上次运行失败（—）": source S is parked by a batch
 * that exhausted its route, a LATER successful publish clears `lastError` (it
 * only releases its own sources), and every following idle cycle wrote
 * STATUS_FAILED with an empty reason. 1204 restored the reason; 1205 stops the
 * idle cycle from inventing a failure at all — the batch is parked, nothing ran
 * and nothing failed on that cycle.
 *
 * These arms use the REAL runner/store/document over real temporary files; only
 * the provider is fake, so they pin the cycle that runs on every resume.
 */
class MemoryMaintenanceParkedReasonTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_788_393_600_000L
    private val name = "2026-09-01.md"
    private val reason = "generation moved from 4 to 5 while the batch ran"

    private fun log(mem: File) = File(mem, name).apply {
        writeText((1..25).joinToString("\n") {
            "<!-- 2026-09-01 10:00:00 -->\n## 完成$it\n用户确认：规则已落地，必须遵守。"
        })
    }

    private fun hash(mem: File) = MemoryMaintenanceModel.hashOf(File(mem, name).readBytes())

    private fun seed(state: File, hash: String, parked: Boolean, published: Boolean,
                     parkedReason: String = reason) {
        val source = MemoryMaintenanceModel.SourceState(
            name = name,
            publishedHash = if (published) hash else null,
            observedHash = hash,
            versionHash = hash,
            disposition = if (published) "published" else "pending",
        )
        val live = if (parked) mapOf(name to hash) else emptyMap()
        state.writeText(MemoryMaintenanceStore.encode(MemoryMaintenanceModel.State(
            aiEnabled = true, primaryEntryId = "p", sources = listOf(source), generation = 5,
            callsDay = "2026-09-03", lastStatus = "published", lastError = "",
            parkedHashes = live,
            parked = if (parked) listOf(MemoryMaintenanceModel.Parked(name, hash, parkedReason)) else emptyList(),
        )))
    }

    private fun runner(mem: File, state: File, calls: IntArray) = MemoryMaintenanceRunner(
        memoryDir = mem,
        stateFile = state,
        modelCall = { _, _, _ ->
            calls[0]++
            MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        },
        clock = { now },
        availableEntryIds = { setOf("p") },
    )

    /**
     * The reported defect: the parked batch survives a later successful
     * publish, whose afterPublish() clears lastError. The next idle cycle must
     * report the parked batch's OWN reason, not an empty string.
     */
    @Test fun parkedBatchAfterASuccessfulPublishStillReportsWhy() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem)
        val state = File(tmp.root, "state.json"); seed(state, hash(mem), parked = true, published = true)
        val calls = intArrayOf(0)
        val outcome = runner(mem, state, calls).runOnce()
        // [maint-visibility-1205] parked, NOT failed: nothing ran and nothing
        // failed on this cycle. The reason must still be the parked batch's own.
        assertEquals(MemoryMaintenanceModel.STATUS_PARKED, outcome.status)
        assertEquals(reason, outcome.detail)
        val persisted = runner(mem, state, calls).loadState()
        assertEquals(MemoryMaintenanceModel.STATUS_PARKED, persisted.lastStatus)
        assertEquals(reason, persisted.lastError)
        // A parked batch is a decision not to spend again — the display fix must
        // not have turned it into a retry.
        assertEquals(0, calls[0])
    }

    /** A parked entry with no recorded reason (older state file) still says something. */
    @Test fun aReasonlessParkedBatchStillSaysSomething() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem)
        val state = File(tmp.root, "state.json")
        seed(state, hash(mem), parked = true, published = true, parkedReason = "")
        val outcome = runner(mem, state, intArrayOf(0)).runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_PARKED, outcome.status)
        assertTrue("blank reason reintroduces 失败（—）", outcome.detail.isNotBlank())
        assertTrue(outcome.detail.contains("parked"))
    }

    /** Control: nothing parked, nothing pending — the status is "never", and
     *  the diagnostic text must not be written into lastError. */
    @Test fun noParkedBatchKeepsNeverAndDoesNotBorrowAReason() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem)
        val state = File(tmp.root, "state.json"); seed(state, hash(mem), parked = false, published = true)
        val calls = intArrayOf(0)
        val outcome = runner(mem, state, calls).runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_NEVER, outcome.status)
        assertEquals("no undistilled daily log", outcome.detail)
        assertEquals("", runner(mem, state, calls).loadState().lastError)
        assertEquals(0, calls[0])
    }

    /** Control: a parked entry whose bytes are already covered (stale parked
     *  snapshot) is not a failure — it must not resurrect "failed" forever. */
    @Test fun aStaleParkedEntryForCoveredBytesIsNotAFailure() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem)
        val state = File(tmp.root, "state.json")
        val covered = hash(mem)
        state.writeText(MemoryMaintenanceStore.encode(MemoryMaintenanceModel.State(
            aiEnabled = true, primaryEntryId = "p", generation = 5, callsDay = "2026-09-03",
            sources = listOf(MemoryMaintenanceModel.SourceState(
                name = name, publishedHash = covered, observedHash = covered,
                versionHash = covered, disposition = "published",
            )),
            lastStatus = "published", lastError = "",
            parkedHashes = mapOf(name to "0".repeat(64)),
            parked = listOf(MemoryMaintenanceModel.Parked(
                name, "0".repeat(64), "source edited after the paid answer")),
        )))
        val calls = intArrayOf(0)
        val outcome = runner(mem, state, calls).runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_NEVER, outcome.status)
        assertEquals("no undistilled daily log", outcome.detail)
        assertEquals("", runner(mem, state, calls).loadState().lastError)
        assertEquals(0, calls[0])
    }

    /** Control: editing the source releases the parked bytes, so the cycle
     *  must treat them as work (one paid call), not as a parked failure. */
    @Test fun anEditedSourceIsPendingWorkNotAParkedFailure() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem)
        val state = File(tmp.root, "state.json")
        // The parked hash belongs to the OLD bytes; the source was never published.
        seed(state, "0".repeat(64), parked = true, published = false)
        val calls = intArrayOf(0)
        val outcome = runner(mem, state, calls).runOnce()
        assertEquals(MemoryMaintenanceModel.DISPOSITION_CHECKED, outcome.status)
        assertEquals(1, calls[0])
        val persisted = runner(mem, state, calls).loadState()
        assertFalse(persisted.lastStatus == MemoryMaintenanceModel.STATUS_FAILED)
    }
}