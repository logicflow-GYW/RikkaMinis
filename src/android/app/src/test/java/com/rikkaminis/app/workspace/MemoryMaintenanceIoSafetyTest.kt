package com.rikkaminis.app.workspace

import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Real runner / real files; only fault-injecting file I/O and provider are faked. */
class MemoryMaintenanceIoSafetyTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_788_393_600_000L
    private val answer = MemoryMaintenanceRunner.ModelOutcome.Answer(
        """{"rules":[{"text":"规则已落地","sources":["2026-09-01.md"],"quote":"已落地"}]}""",
    )

    private fun log(dir: File) {
        File(dir, "2026-09-01.md").writeText((1..25).joinToString("\n\n") {
            "<!-- 2026-09-01 10:00:00 -->\n## 条目$it\n用户确认：规则已落地"
        })
    }
    private fun state(file: File) {
        file.writeText(MemoryMaintenanceStore.encode(MemoryMaintenanceModel.State(
            aiEnabled = true, primaryEntryId = "primary", callsDay = "2026-09-03",
        )))
    }
    private fun runner(
        dir: File,
        state: File,
        calls: IntArray,
        writer: (File, String) -> Unit = MemoryMaintenanceFileOps::replace,
        reader: (File) -> String = File::readText,
    ) = MemoryMaintenanceRunner(
        dir, state, { _, _, _ -> calls[0]++; answer }, { now }, { setOf("primary") },
        {}, writer, reader,
    )

    @Test fun debitWriteFailure_blocksProvider() = runBlocking {
        val dir = tmp.newFolder("memory"); log(dir)
        val state = File(tmp.root, "state.json"); state(state)
        val calls = intArrayOf(0)
        var debitAttempt = false
        val r = runner(dir, state, calls, writer = { f, content ->
            if (f == state && MemoryMaintenanceStore.decode(content).state.callsToday > 0) {
                debitAttempt = true; throw IOException("disk full")
            }
            MemoryMaintenanceFileOps.replace(f, content)
        })
        assertThrows(IOException::class.java) { runBlocking { r.runOnce() } }
        assertTrue(debitAttempt)
        assertEquals("no provider call without a persisted budget debit", 0, calls[0])
        assertFalse("no rules published without durable accounting", File(dir, "MEMORY-ROLLUP.md").exists())
    }

    @Test fun corruptedState_neverResetsConsentOrBudget() {
        val dir = tmp.newFolder("memory"); log(dir)
        val state = File(tmp.root, "state.json"); state(state)
        val before = state.readText(); state.writeText("{truncated")
        val calls = intArrayOf(0)
        val r = runner(dir, state, calls)
        assertThrows(org.json.JSONException::class.java) { r.loadState() }
        assertThrows(org.json.JSONException::class.java) { runBlocking { r.runOnce() } }
        assertEquals(0, calls[0])
        assertEquals("{truncated", state.readText())
        assertFalse(File(dir, "MEMORY-ROLLUP.md").exists())
        assertFalse(before.isEmpty())
    }

    @Test fun unreadableRollup_preservesExistingRulesAndBlocksCall() = runBlocking {
        val dir = tmp.newFolder("memory"); log(dir)
        val state = File(tmp.root, "state.json"); state(state)
        val rollup = File(dir, "MEMORY-ROLLUP.md"); rollup.writeText("## Rollup 2026-08-01\n旧规则\n")
        val calls = intArrayOf(0)
        val r = runner(dir, state, calls, reader = { file ->
            if (file == rollup) throw IOException("read denied") else file.readText()
        })
        assertThrows(IOException::class.java) { runBlocking { r.runOnce() } }
        assertEquals(0, calls[0])
        assertTrue(rollup.readText().contains("旧规则"))
    }

    @Test fun failedAtomicPublish_keepsPreviousRules() = runBlocking {
        val dir = tmp.newFolder("memory"); log(dir)
        val state = File(tmp.root, "state.json"); state(state)
        val rollup = File(dir, "MEMORY-ROLLUP.md"); rollup.writeText("## Rollup 2026-08-01\n旧规则\n")
        val calls = intArrayOf(0)
        val r = runner(dir, state, calls, writer = { f, content ->
            if (f == rollup) throw IOException("cannot atomically rename")
            MemoryMaintenanceFileOps.replace(f, content)
        })
        val result = r.runOnce()
        assertEquals(1, calls[0])
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, result.status)
        assertEquals("## Rollup 2026-08-01\n旧规则\n", rollup.readText())
        assertEquals("failed publish does not advance the ledger", 0, r.loadState().generation)
    }

    @Test fun defaultFileReplacement_roundTripsRealFiles() {
        val dir = tmp.newFolder("atomic")
        val f = File(dir, "ledger")
        MemoryMaintenanceFileOps.replace(f, "old")
        MemoryMaintenanceFileOps.replace(f, "新内容")
        assertEquals("新内容", f.readText())
    }
}
