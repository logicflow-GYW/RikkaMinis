package com.rikkaminis.app.workspace

import org.junit.Assert.*
import org.junit.Test

class MemoryRollupVersionTest {
    private val legacy = "## Rollup 2026-12-01\n\n- Keep old rule.\n"
    private fun record(disposition: String) = MemoryRollupDocument.VersionCommit(
        "attempt-1", 1, 123L, mapOf("2026-12-01.md" to "hash-a"), disposition,
        acceptedCount = 1, rejectedCount = if (disposition == "partial") 1 else 0,
        provenance = "[{\"quote\":\"secret source quote\"}]",
    )

    @Test fun `partial overrides legacy heading and ledger`() {
        val raw = MemoryRollupDocument.withCommit(
            MemoryRollupDocument.withCoverage(legacy, "2026-12-01"), record("partial"), "- New rule.\n",
        )
        val d = MemoryRollupDocument.versionDecision(raw, "2026-12-01.md", "hash-a")
        assertEquals("partial", d.disposition)
        assertFalse(d.complete)
        assertFalse(d.maySendAutomatically)
    }
    @Test fun `edited version never falls back to legacy completion`() {
        val raw = MemoryRollupDocument.withCommit(legacy, record("published"), "- New rule.\n")
        assertEquals("pending", MemoryRollupDocument.versionDecision(raw, "2026-12-01.md", "hash-b").disposition)
    }
    @Test fun `legacy has no fabricated exact hash`() {
        val d = MemoryRollupDocument.versionDecision(legacy, "2026-12-01.md", "hash-a")
        assertEquals("legacy_covered", d.disposition)
        assertNull(d.exactHash)
        assertFalse(d.complete)
    }
    @Test fun `empty checked record is exact and metadata never injected`() {
        val raw = MemoryRollupDocument.withCommit(legacy, record("checked_no_rules"), "")
        assertTrue(MemoryRollupDocument.versionDecision(raw, "2026-12-01.md", "hash-a").complete)
        assertEquals("- Keep old rule.", MemoryRollupDocument.injectableBody(raw))
        assertFalse(MemoryRollupDocument.injectableBody(raw)!!.contains("secret source quote"))
        assertEquals(raw, MemoryRollupDocument.withCommit(raw, record("checked_no_rules"), "- duplicate"))
    }
    @Test fun `legacy helper retains new version metadata`() {
        val raw = MemoryRollupDocument.withCommit(legacy, record("partial"), "- New rule.\n")
        val next = MemoryRollupDocument.withCoverage(raw, "2026-12-02")
        assertEquals("partial", MemoryRollupDocument.versionDecision(next, "2026-12-01.md", "hash-a").disposition)
    }
    @Test fun `malformed version ledger is reported not thrown`() {
        // parse() also runs on the prompt path; throwing there would break a
        // chat turn because a ledger got damaged.
        val truncated = MemoryRollupDocument.parse("<!-- memory-rollup:versions-v1\n[]")
        assertFalse(truncated.versionsHealthy)
        val broken = MemoryRollupDocument.parse("<!-- memory-rollup:versions-v1\n{not json}\n-->")
        assertFalse(broken.versionsHealthy)
        assertEquals("unknown", MemoryRollupDocument.versionDecision("<!-- memory-rollup:versions-v1\n{not json}\n-->", "2026-12-01.md", "h").disposition)
        assertTrue(MemoryRollupDocument.parse(legacy).versionsHealthy)
    }

    // ── Upgrade compatibility with documents written by the retired loop ──

    /** A shard commit as the installed 12-06 build wrote it. */
    private val shardedJson = """
        [{"attemptId":"9f1c","generation":15,"committedAtMs":1796519070888,
          "sourceHashes":{"2026-12-04.md":"hash-a"},"disposition":"sharded",
          "acceptedCount":22,"rejectedCount":1,"reasons":[],
          "provenance":[],"shardSource":"2026-12-04.md","shardFrom":16,"shardTo":24,"shardTotal":31}]
    """.trimIndent()

    @Test fun `a sharded ledger from the retired loop stays readable`() {
        val raw = "${MemoryRollupDocument.VERSIONS_OPEN}\n$shardedJson\n${MemoryRollupDocument.COMMENT_CLOSE}\n\n${MemoryRollupDocument.RULES_MARKER}\n\n- keep me\n"
        val parsed = MemoryRollupDocument.parse(raw)
        assertTrue("sharded must not read as damaged", parsed.versionsHealthy)
        assertEquals(1, parsed.commits.size)
        assertEquals("sharded", parsed.commits[0].disposition)
        assertEquals("2026-12-04.md", parsed.commits[0].shardSource)
        assertEquals(16, parsed.commits[0].shardFrom)
        assertEquals(31, parsed.commits[0].shardTotal)
        assertEquals("- keep me", MemoryRollupDocument.injectableBody(raw))
    }

    @Test fun `an unfinished shard is pending while a finished one keeps its disposition`() {
        val raw = "${MemoryRollupDocument.VERSIONS_OPEN}\n$shardedJson\n${MemoryRollupDocument.COMMENT_CLOSE}\n"
        assertEquals("pending", MemoryRollupDocument.versionDecision(raw, "2026-12-04.md", "hash-a").disposition)

        val lastShard = shardedJson.replace("\"shardFrom\":16,\"shardTo\":24", "\"shardFrom\":24,\"shardTo\":31")
        val done = "${MemoryRollupDocument.VERSIONS_OPEN}\n$lastShard\n${MemoryRollupDocument.COMMENT_CLOSE}\n"
        assertEquals("sharded", MemoryRollupDocument.versionDecision(done, "2026-12-04.md", "hash-a").disposition)
    }

    @Test fun `reading and rewriting a sharded document preserves its shard fields`() {
        val raw = "${MemoryRollupDocument.VERSIONS_OPEN}\n$shardedJson\n${MemoryRollupDocument.COMMENT_CLOSE}\n\n${MemoryRollupDocument.RULES_MARKER}\n\n- keep me\n"
        val rewritten = MemoryRollupDocument.withCoverage(raw, "2026-12-04")
        val again = MemoryRollupDocument.parse(rewritten)
        assertTrue(again.versionsHealthy)
        assertEquals("sharded", again.commits[0].disposition)
        assertEquals(24, again.commits[0].shardTo)
        assertEquals(31, again.commits[0].shardTotal)
        assertEquals("- keep me", MemoryRollupDocument.injectableBody(rewritten))
    }
}
