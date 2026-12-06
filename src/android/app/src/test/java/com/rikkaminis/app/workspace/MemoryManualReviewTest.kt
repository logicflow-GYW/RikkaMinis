package com.rikkaminis.app.workspace

import java.io.File
import java.util.Date
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** Regression witnesses for the optional local tool; conversational editing needs no runner. */
class MemoryManualReviewTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "manual-review-${UUID.randomUUID()}").apply { mkdirs() }
    private val rollup = File(dir, MemoryRollupEngine.ROLLUP_FILE)
    private val day = "2026-12-04"
    private val today = Date(1796519084000L)
    private fun source(text: String) = "<!-- $day 10:00:00 -->\n## 纪律\n$text\n"
    private val old = source("必须先查证再宣布完成")
    private val fresh = old + "\n<!-- $day 11:00:00 -->\n## 新的约定\n禁止回显任何凭据\n"
    private fun commit(date: String, text: String, state: String, at: Long = 1L) =
        MemoryRollupDocument.VersionCommit("seed-$date", at, at, mapOf("$date.md" to MemoryRuleIdentity.hashOf(text)), state)
    private fun run(date: String? = null) = MemoryRollupRunner(dir, clock = { today }).runOnce(date)
    private fun write(date: String, text: String) = File(dir, "$date.md").writeText(text)
    @After fun clean() { dir.deleteRecursively() }

    @Test fun `default tool must select incomplete source rather than largest completed source`() {
        val completedDay = "2026-12-01"
        val large = source("必须核实 " + "已有规则".repeat(400))
        write(completedDay, large)
        write(day, fresh)
        rollup.writeText(MemoryRollupDocument.render(listOf(completedDay), "## Rollup $completedDay\n- old\n",
            listOf(commit(completedDay, large, "published"), commit(day, fresh, "partial", 2))))
        val outcome = run()
        val result = MemoryRollupDocument.versionDecision(rollup.readText(), "$day.md", MemoryRuleIdentity.hashOf(fresh))
        assertEquals(MemoryRollupRunner.Outcome.ROLLED_UP, outcome)
        assertTrue("incomplete source was starved by a larger completed log", result.complete)
    }

    @Test fun `all known incomplete dispositions stay reachable by the default picker`() {
        for (state in listOf("pending", "partial", "invalid_output", "blocked", "outcome_unknown", "sharded")) {
            dir.listFiles().orEmpty().forEach { it.delete() }
            val large = source("必须核实 " + "已完成".repeat(400))
            write("2026-12-01", large)
            write(day, fresh)
            rollup.writeText(MemoryRollupDocument.render(listOf("2026-12-01"), "- preserved\n",
                listOf(commit("2026-12-01", large, "published"), commit(day, fresh,
                    if (state == "pending") "partial" else state, 2).let {
                    if (state == "pending") it.copy(sourceHashes = mapOf("$day.md" to "older-hash")) else it
                })))
            assertEquals("default picker left $state behind", MemoryRollupRunner.Outcome.ROLLED_UP, run())
            assertTrue(MemoryRollupDocument.versionDecision(rollup.readText(), "$day.md", MemoryRuleIdentity.hashOf(fresh)).complete)
        }
    }

    @Test fun `damaged ledger is refused even on the no-argument tool path`() {
        write(day, fresh)
        val damaged = "<!-- memory-rollup:versions-v1\n{broken}\n-->\n- preserved\n"
        rollup.writeText(damaged)
        assertEquals(MemoryRollupRunner.Outcome.LEDGER_DAMAGED, run())
        assertEquals(damaged, rollup.readText())
    }

    @Test fun `matching rules in another document group need no duplicate section`() {
        write(day, old)
        val section = MemoryRollupEngine.buildRollupText("2026-12-01", MemoryRollupEngine.extractEntries(old), "old")
        rollup.writeText(MemoryRollupDocument.render(emptyList(), section, listOf(commit(day, old, "partial"))))
        assertEquals(MemoryRollupRunner.Outcome.ROLLED_UP, run())
        assertEquals(1, rollup.readText().lines().count { it.contains("必须先查证再宣布完成") })
        assertFalse(rollup.readText().contains("## Rollup $day"))
        assertTrue(MemoryRollupDocument.versionDecision(rollup.readText(), "$day.md", MemoryRuleIdentity.hashOf(old)).complete)
    }

    @Test fun `finished or legacy covered sources are not reselected`() {
        write(day, old)
        val section = MemoryRollupEngine.buildRollupText(day, MemoryRollupEngine.extractEntries(old), "old")
        rollup.writeText(section)
        val before = rollup.readText()
        assertEquals(MemoryRollupRunner.Outcome.SKIPPED_ALREADY, run())
        assertEquals(before, rollup.readText())
        rollup.writeText(MemoryRollupDocument.render(listOf(day), section, listOf(commit(day, old, "checked_no_rules"))))
        val checked = rollup.readText()
        assertEquals(MemoryRollupRunner.Outcome.SKIPPED_ALREADY, run())
        assertEquals(checked, rollup.readText())
    }

    @Test fun `edited covered date must actually add the new rule before recording new hash complete`() {
        write(day, fresh)
        val existing = MemoryRollupEngine.buildRollupText(day, MemoryRollupEngine.extractEntries(old), "old")
        rollup.writeText(MemoryRollupDocument.render(listOf(day), existing, listOf(commit(day, old, "published"))))
        assertEquals(MemoryRollupRunner.Outcome.ROLLED_UP, run(day))
        val actual = rollup.readText()
        val decision = MemoryRollupDocument.versionDecision(actual, "$day.md", MemoryRuleIdentity.hashOf(fresh))
        assertTrue("new source bytes were marked complete without adding their new rule", actual.contains("禁止回显任何凭据"))
        assertTrue(decision.complete)
        assertEquals("existing rule is never duplicated", 1, actual.lines().count { it.contains("必须先查证再宣布完成") })
        assertEquals(MemoryRollupRunner.Outcome.SKIPPED_ALREADY, run(day))
        assertEquals(actual, rollup.readText())
    }
}
