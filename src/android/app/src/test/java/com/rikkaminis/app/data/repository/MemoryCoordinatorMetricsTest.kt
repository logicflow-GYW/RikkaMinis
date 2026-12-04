package com.rikkaminis.app.data.repository

import com.rikkaminis.app.workspace.MemoryMaintenanceModel
import com.rikkaminis.app.workspace.MemoryRollupDocument
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Repository read hints must never promote legacy dates over exact source versions. */
class MemoryCoordinatorMetricsTest {
    @get:Rule val tmp = TemporaryFolder()
    private val name = "2026-01-01.md"
    private fun source(): File = File(tmp.root, name).apply {
        writeText("## completed\n用户确认：保留可复用经验。\n")
    }
    private fun commit(file: File, disposition: String) {
        val hash = MemoryMaintenanceModel.hashOf(file.readBytes())
        val c = MemoryRollupDocument.VersionCommit("attempt-1", 1, 1,
            mapOf(name to hash), disposition, if (disposition == "checked_no_rules") 0 else 1,
            if (disposition == "partial") 1 else 0)
        File(tmp.root, "MEMORY-ROLLUP.md").writeText(MemoryRollupDocument.withCommit(
            "## Rollup 2026-01-01\n- retained rule\n", c, ""))
    }
    @Test fun exactPartialStaysIncompleteDespiteLegacyTitle() {
        val file = source(); commit(file, "partial")
        val metrics = MemoryRepository(tmp.root).dailyLogRollupMetrics()
        assertEquals(file.length(), metrics.largestBytes)
        assertTrue(metrics.summary!!.contains(name))
    }
    @Test fun checkedEmptyIsCompleteUntilTheSourceBytesChange() {
        val file = source(); commit(file, "checked_no_rules")
        assertNull(MemoryRepository(tmp.root).dailyLogRollupMetrics().summary)
        file.appendText("新完成：用户确认后续更改。\n")
        assertEquals(file.length(), MemoryRepository(tmp.root).dailyLogRollupMetrics().largestBytes)
    }
    @Test fun malformedVersionBlockIsNotReportedAsComplete() {
        val file = source()
        File(tmp.root, "MEMORY-ROLLUP.md").writeText("## Rollup 2026-01-01\n<!-- memory-rollup:versions-v1\nnot_json\n-->\n")
        // B parser returns unknown, not a recovered legacy date.
        assertEquals(file.length(), MemoryRepository(tmp.root).dailyLogRollupMetrics().largestBytes)
    }
    @Test fun repeatedStatisticsAndProjectionReadsCannotWriteMemoryOrLedger() {
        val file = source(); commit(file, "partial")
        val before = tmp.root.listFiles()!!.associate { it.name to it.readBytes().toList() }
        val repo = MemoryRepository(tmp.root)
        repeat(4) { repo.dailyLogRollupMetrics(); repo.loadRollupView() }
        assertEquals(before, tmp.root.listFiles()!!.associate { it.name to it.readBytes().toList() })
    }
}
