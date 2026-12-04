package com.rikkaminis.app.data.repository

import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for final bounded MemoryRepository output. The files are
 * private temporary fixtures; the production repository and byte-budget path
 * are executed unchanged by JVM/CI.
 */
class MemoryRepositoryPremergeBoundsTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "r2-memory-${UUID.randomUUID()}").apply { mkdirs() }
    @After fun cleanup() { dir.deleteRecursively() }

    @Test fun dumpMustRetainNewestLineAfterFinalEnvelopeBudget() {
        File(dir, "2026-01-01.md").writeText((0 until 600).joinToString("\n") { "row-%03d".format(it) + "-" + "x".repeat(100) })
        val out = MemoryRepository(dir).getMemory("", "daily")
        assertTrue("latest row must survive; current generic head clipping drops rows 595..599", out.contains("row-599"))
    }

    @Test fun keywordSearchMustRetainNewestMatchingLineAfterFinalEnvelopeBudget() {
        File(dir, "2026-01-01.md").writeText((0 until 100).joinToString("\n") { "key-hit-%03d".format(it) })
        val out = MemoryRepository(dir).getMemory("key", "daily")
        assertTrue("newest selected match must survive final line clipping", out.contains("key-hit-099"))
    }

    @Test fun matchingLegacyRuleMustNotBeReportedAsNoMatchesWhenStatusCrossesByteReserve() {
        // A legacy/user-written whole entry fits the inner 30 KiB minus 256-byte
        // budget, then its status suffix crosses the outer identical budget.
        val text = "key " + "x".repeat(30380)
        File(dir, "MEMORY-ROLLUP.md").writeText("- $text")
        val out = MemoryRepository(dir).getMemory("key", "all")
        assertTrue("must return complete rule or an honest omitted-match status, not No matches", out.contains(text) || out.contains("omitted"))
    }

    @Test fun shortInputsRemainPositiveControls() {
        File(dir, "2026-01-01.md").writeText("key newest")
        File(dir, "MEMORY-ROLLUP.md").writeText("- rollup-key newest")
        assertTrue(MemoryRepository(dir).getMemory("key", "daily").contains("key newest"))
        assertTrue(MemoryRepository(dir).getMemory("rollup-key", "all").contains("- rollup-key newest"))
    }
}
