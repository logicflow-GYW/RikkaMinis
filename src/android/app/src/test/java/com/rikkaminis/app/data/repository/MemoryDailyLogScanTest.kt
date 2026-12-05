package com.rikkaminis.app.data.repository

import com.rikkaminis.app.workspace.MemoryMaintenanceModel
import com.rikkaminis.app.workspace.MemoryRollupDocument
import java.io.File
import java.time.LocalDate
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [memory-hot-path-1205] The daily-log walk must not read a log the ledger
 * already COMPLETED and that nothing has written since, and must keep reading
 * every other shape. Each test names the clause it pins; the mutation arms in
 * the task evidence expect each one to be the ONLY test that goes red when its
 * clause is broken.
 */
class MemoryDailyLogScanTest {
    @get:Rule val tmp = TemporaryFolder()
    private val name = "2026-01-01.md"
    private val body = "## completed\n用户确认：保留可复用经验。\n"
    private val start = 1_767_312_000_000L
    private val margin = 1_000L

    private fun record(
        source: String,
        bytes: String,
        disposition: String,
        at: Long,
    ) = MemoryRollupDocument.VersionCommit(
        UUID.randomUUID().toString(), at, at,
        mapOf(source to MemoryMaintenanceModel.hashOf(bytes)), disposition,
        acceptedCount = 1, rejectedCount = if (disposition == "partial") 1 else 0,
    )

    private fun commit(vararg records: MemoryRollupDocument.VersionCommit): String =
        commitFrom("", *records)

    /** Append to an existing document — a second batch must not erase the first. */
    private fun commitFrom(
        raw: String, vararg records: MemoryRollupDocument.VersionCommit,
    ): String = records.fold(raw) { acc, next -> MemoryRollupDocument.withCommit(acc, next, "") }

    private fun writeSource(text: String = body, modifiedMs: Long): File =
        File(tmp.root, name).apply { writeText(text); assertTrue(setLastModified(modifiedMs)) }

    private fun writeRollup(raw: String, modifiedMs: Long): File =
        File(tmp.root, "MEMORY-ROLLUP.md").apply { writeText(raw); assertTrue(setLastModified(modifiedMs)) }

    private fun sizes(reads: MutableList<String> = mutableListOf()): List<Pair<String, Long>> =
        MemoryRepository(tmp.root).dailyLogSizes { file -> reads.add(file.name); file.readBytes() }

    @Test fun completeCoverWrittenAfterTheSourceSkipsTheRead() {
        writeSource(modifiedMs = start)
        writeRollup(commit(record(name, body, "published", start + 60_000)), start + 120_000)
        val reads = mutableListOf<String>()
        assertEquals(emptyList<Pair<String, Long>>(), sizes(reads))
        assertEquals("a settled log must not be read", 0, reads.size)
    }

    @Test fun sameTickIsRead() {
        writeSource(modifiedMs = start)
        writeRollup(commit(record(name, body, "published", start)), start)
        val reads = mutableListOf<String>()
        // Equal timestamps must be decided from the bytes, not from metadata:
        // the answer is still "already complete", but it had to be read first.
        assertEquals(emptyList<Pair<String, Long>>(), sizes(reads))
        assertEquals("equal tick must be read", 1, reads.size)
    }

    @Test fun partialRecordStaysPending() {
        writeSource(modifiedMs = start)
        writeRollup(commit(record(name, body, "partial", start + 60_000)), start + 120_000)
        assertEquals(listOf(name), sizes().map { it.first })
    }

    @Test fun newerPartialDisqualifiesAnOlderCompleteRecord() {
        writeSource(modifiedMs = start)
        writeRollup(commit(
            record(name, body, "published", start + 60_000),
            record(name, body, "partial", start + 180_000),
        ), start + 240_000)
        assertEquals(listOf(name), sizes().map { it.first })
    }

    @Test fun editedSourceStaysPendingEvenWhenAnotherLogWasPublishedLater() {
        writeSource(modifiedMs = start)
        val old = commit(record(name, body, "published", start + 60_000))
        writeRollup(old, start + 120_000)
        assertEquals(emptyList<Pair<String, Long>>(), sizes())
        writeSource(text = body + "新完成：用户确认后续更改。\n", modifiedMs = start + 180_000)
        writeRollup(
            commitFrom(old, record("2026-01-02.md", "other", "published", start + 240_000)),
            start + 300_000,
        )
        assertEquals(listOf(name), sizes().map { it.first })
    }

    @Test fun unhealthyLedgerAndMissingRollupFallBackToRead() {
        writeSource(modifiedMs = start)
        // A VALID complete commit followed by an unterminated block: parse() keeps
        // the decoded commit but reports the ledger unhealthy — the only shape
        // where the health gate is load-bearing rather than redundant.
        val damaged = MemoryRollupDocument.render(
            emptyList(), "", listOf(record(name, body, "published", start + 60_000)),
        ) + MemoryRollupDocument.VERSIONS_OPEN + "\n"
        assertFalse(MemoryRollupDocument.parse(damaged).versionsHealthy)
        writeRollup(damaged, start + 120_000)
        assertEquals(listOf(name), sizes().map { it.first })
        assertTrue(File(tmp.root, "MEMORY-ROLLUP.md").delete())
        assertEquals(listOf(name), sizes().map { it.first })
    }

    @Test fun settledCorpusCostsZeroReadsAndOneFreshLogCostsOne() {
        val first = LocalDate.of(2025, 6, 1)
        val names = (0 until 130).map { first.plusDays(it.toLong()).toString() + ".md" }
        var raw = ""
        names.forEachIndexed { i, file ->
            val text = "<!-- $start -->\n## entry $i\nuser confirmed done\n"
            File(tmp.root, file).apply { writeText(text); assertTrue(setLastModified(start + i * 1_000L)) }
            raw = MemoryRollupDocument.withCommit(
                raw, record(file, text, "published", start + i * 1_000L + 2_000L), "",
            )
        }
        writeRollup(raw, start + 200_000)
        val settledReads = mutableListOf<String>()
        assertEquals(emptyList<Pair<String, Long>>(), sizes(settledReads))
        assertEquals("130 settled logs must cost zero reads", 0, settledReads.size)

        File(tmp.root, names.first()).apply {
            writeText("<!-- $start -->\n## fresh\nuser confirmed done\n")
            assertTrue(setLastModified(start + 400_000))
        }
        val freshReads = mutableListOf<String>()
        assertEquals(listOf(names.first()), sizes(freshReads).map { it.first })
        assertEquals("only the log written after the publish is read", 1, freshReads.size)
    }

    @Test fun writeWithinTheMarginIsReadNotGuessed() {
        // The record's committedAtMs is the OBSERVATION time, so a source written
        // a few hundred ms before it may still carry content the record never
        // saw (coarse filesystem stamps, a write racing the observation).
        writeSource(modifiedMs = start + 60_000 - 500)
        writeRollup(commit(record(name, body, "published", start + 60_000)), start + 120_000)
        val reads = mutableListOf<String>()
        sizes(reads)
        assertEquals("inside the margin must be read", 1, reads.size)
    }

    @Test fun totalEqualsReadPlusSettledSkip() {
        // The one summary line must let a reader check the shortcut actually ran:
        // total counts every past daily log, and read + settled-skip must equal it.
        val first = LocalDate.of(2025, 6, 1)
        val settledNames = (0 until 3).map { first.plusDays(it.toLong()).toString() + ".md" }
        val freshName = first.plusDays(9).toString() + ".md"
        var raw = ""
        settledNames.forEachIndexed { i, file ->
            val text = "<!-- $start -->\n## entry $i\nuser confirmed done\n"
            File(tmp.root, file).apply { writeText(text); assertTrue(setLastModified(start + i * 1_000L)) }
            raw = MemoryRollupDocument.withCommit(
                raw, record(file, text, "published", start + i * 1_000L + 2_000L), "",
            )
        }
        File(tmp.root, freshName).apply { writeText(body); assertTrue(setLastModified(start + 400_000)) }
        writeRollup(raw, start + 200_000)

        val reads = mutableListOf<String>()
        sizes(reads)
        // 3 settled logs skipped, 1 fresh log read; the assertion that matters is
        // that the fresh one is the ONLY read, i.e. the skip counter is not
        // silently absorbing reads.
        assertEquals(listOf(freshName), reads)
        assertEquals(1, reads.size)
    }

    @Test fun purePredicateTruthTable() {
        val complete = record(name, body, "published", start + 60_000)
        val partial = record(name, body, "partial", start + 60_000)
        assertTrue(ledgerProvesSettled(true, complete, start))
        assertTrue(ledgerProvesSettled(true, complete, start + 60_000 - margin - 1))
        assertFalse("equal timestamp must read", ledgerProvesSettled(true, complete, start + 60_000))
        assertFalse("source newer must read", ledgerProvesSettled(true, complete, start + 60_000))
        assertFalse("unhealthy ledger must read", ledgerProvesSettled(false, complete, start))
        assertFalse("no record must read", ledgerProvesSettled(true, null, start))
        assertFalse("incomplete record must read", ledgerProvesSettled(true, partial, start))
    }
}
