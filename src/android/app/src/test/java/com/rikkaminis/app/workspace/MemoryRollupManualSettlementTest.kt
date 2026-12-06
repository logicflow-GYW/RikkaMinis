package com.rikkaminis.app.workspace

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Date
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The manual path replaced an automatic loop, so these cases pin the three
 * things the loop used to guarantee and the old manual writer did not:
 *
 *  1. a leftover `partial`/`sharded` record is settled, not silently skipped,
 *     and never produces a second copy of the same section;
 *  2. a damaged version ledger is never rewritten;
 *  3. two concurrent runs append one section, not two.
 *
 * Every case drives the REAL [MemoryRollupRunner] against a temp directory.
 */
class MemoryRollupManualSettlementTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "mrm-${UUID.randomUUID().toString().take(8)}")
    private val rollup = File(dir, MemoryRollupEngine.ROLLUP_FILE)
    private val date = "2026-12-05"
    private val logText = "<!-- 2026-12-05 10:00:00 -->\n## 纪律\n必须使用分支\n"
    private val now: Date = Date(1796519084000L)

    private fun runner() = MemoryRollupRunner(dir, clock = { now })

    private fun seed(log: String = logText, doc: String? = null) {
        dir.mkdirs()
        File(dir, "$date.md").writeText(log)
        if (doc != null) rollup.writeText(doc)
    }

    private fun hash(log: String = logText) = MemoryRuleIdentity.hashOf(log)

    private fun partialDoc(section: Boolean): String {
        val base = if (section) "## Rollup $date\n\n### 约定与纪律\n- **纪律**：必须使用分支\n" else ""
        val commit = MemoryRollupDocument.VersionCommit(
            "old-attempt", 14, 1L, mapOf("$date.md" to hash()),
            "partial", acceptedCount = 20, rejectedCount = 2,
        )
        return MemoryRollupDocument.render(emptyList(), base, listOf(commit))
    }

    @After
    fun tearDown() { dir.deleteRecursively() }

    // ── 1. settle a leftover partial record ────────────────────────────

    @Test fun `manual settles a partial record without duplicating its section`() {
        seed(doc = partialDoc(section = true))
        val before = rollup.readText()
        assertEquals(MemoryRollupRunner.Outcome.ROLLED_UP, runner().runOnce(date))

        val after = rollup.readText()
        assertEquals("exactly one section heading", 1, Regex("^## Rollup $date$", RegexOption.MULTILINE).findAll(after).count())
        // The rules body is not rewritten wholesale; only the metadata moves.
        assertTrue(after.contains("- **纪律**：必须使用分支"))
        assertFalse("no duplicate rule line", after.lines().count { it.contains("**纪律**：必须使用分支") } > 1)
        assertTrue("old attempt is retained, not erased", after.contains("old-attempt"))
        assertTrue(before != after)

        val decision = MemoryRollupDocument.versionDecision(after, "$date.md", hash())
        assertEquals("published", decision.disposition)
        assertTrue(decision.complete)
        assertTrue("manual completion advances the ledger", MemoryRollupDocument.covers(after, date))
    }

    @Test fun `a settled date is skipped on the next run and the file is untouched`() {
        seed(doc = partialDoc(section = true))
        assertEquals(MemoryRollupRunner.Outcome.ROLLED_UP, runner().runOnce(date))
        val settled = rollup.readText()
        assertEquals(MemoryRollupRunner.Outcome.SKIPPED_ALREADY, runner().runOnce(date))
        assertEquals(settled, rollup.readText())
    }

    @Test fun `manual appends one section when the old record never wrote one`() {
        seed(doc = partialDoc(section = false))
        assertEquals(MemoryRollupRunner.Outcome.ROLLED_UP, runner().runOnce(date))
        val after = rollup.readText()
        assertEquals(1, Regex("^## Rollup $date$", RegexOption.MULTILINE).findAll(after).count())
        assertTrue(after.contains("- **纪律**：必须使用分支"))
        assertTrue(MemoryRollupDocument.versionDecision(after, "$date.md", hash()).complete)
    }

    // ── 2. damaged ledger is refused, untouched ───────────────────────

    @Test fun `a damaged version ledger is refused and left byte-identical`() {
        val damaged = "<!-- memory-rollup:versions-v1\n{not json}\n-->\n\n## Rollup 2026-11-01\n\n- old\n"
        seed(doc = damaged)
        assertEquals(MemoryRollupRunner.Outcome.LEDGER_DAMAGED, runner().runOnce(date))
        assertEquals(damaged, rollup.readText())
    }

    // ── 3. concurrency + write hygiene ────────────────────────────────

    @Test fun `two concurrent runs append exactly one section`() {
        seed(doc = partialDoc(section = false))
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val futures = (1..2).map {
            pool.submit<MemoryRollupRunner.Outcome> {
                start.await()
                runner().runOnce(date)
            }
        }
        start.countDown()
        val outcomes = futures.map { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals("one writer wins, the other sees the settled record",
            listOf(MemoryRollupRunner.Outcome.ROLLED_UP, MemoryRollupRunner.Outcome.SKIPPED_ALREADY).sorted(),
            outcomes.sorted())
        val after = rollup.readText()
        assertEquals(1, Regex("^## Rollup $date$", RegexOption.MULTILINE).findAll(after).count())
        assertEquals(1, after.lines().count { it.contains("**纪律**：必须使用分支") })
    }

    @Test fun `the read-decide-write region is exclusive`() {
        // Deterministic witness for the lock: the clock is called INSIDE the
        // transaction, so two overlapping runs must never be inside it at once.
        seed(doc = partialDoc(section = false))
        val inside = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val slowClock: () -> Date = {
            val now = inside.incrementAndGet()
            peak.updateAndGet { max -> if (now > max) now else max }
            Thread.sleep(60)
            inside.decrementAndGet()
            this.now
        }
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val futures = (1..2).map {
            pool.submit<MemoryRollupRunner.Outcome> {
                start.await()
                MemoryRollupRunner(dir, clock = slowClock).runOnce(date)
            }
        }
        start.countDown()
        futures.forEach { it.get(30, TimeUnit.SECONDS) }
        pool.shutdown()
        assertEquals("two runs entered the critical section together", 1, peak.get())
    }

    @Test fun `the replacement leaves no temp files behind`() {
        seed(doc = partialDoc(section = false))
        assertEquals(MemoryRollupRunner.Outcome.ROLLED_UP, runner().runOnce(date))
        val leftovers = dir.listFiles().orEmpty().filter { it.name.contains(".tmp-") }
        assertTrue("no sibling temp survived: ${leftovers.map { it.name }}", leftovers.isEmpty())
    }
}
