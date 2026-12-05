package com.rikkaminis.app.workspace

import org.junit.Assert.*
import org.junit.Test

class MemoryRuleProjectionTest {
    @Test fun multilineNestedAndCodeStayWhole() {
        val raw = "## Rollup 2026-01-01\n- alpha\n  continuation\n  - child\n  ```kt\n- not another rule\n## Rollup hidden\n<!-- code comment -->\n  ```\n- omega\n"
        val entries = MemoryRuleProjection.parse(raw)
        assertEquals(2, entries.size)
        // The two-space prefix is the WRITER's continuation indent, not rule
        // content: B renders every logical newline as "\n  ". Deeper
        // indentation inside the rule keeps its relative depth.
        assertEquals("alpha\ncontinuation\n- child\n```kt\n- not another rule\n## Rollup hidden\n<!-- code comment -->\n```", entries[0].text)
        assertEquals("omega", entries[1].text)
    }

    @Test fun exactTextDedupMergesOnlyDocumentGroups() {
        val raw = "## Rollup 2026-01-01\n- Same  rule.\n## Rollup 2026-01-02\n- Same  rule.\n- same  rule.\n- Same rule.\n- Same  rule!\n"
        val entries = MemoryRuleProjection.parse(raw)
        assertEquals(4, entries.size)
        assertEquals(listOf("Rollup 2026-01-01", "Rollup 2026-01-02"), entries.first().sources.map { it.documentGroup })
        assertTrue(entries.all { it.sources.all { s -> s.provenanceUnknown } })
        assertEquals(MemoryRuleIdentity.idFor("Same  rule."), entries.first().id)
    }

    @Test fun codeSpacingIsNotNormalised() {
        val raw = "- run\n  ```\n  a  b\n  ```\n- run\n  ```\n  a b\n  ```"
        assertEquals(2, MemoryRuleProjection.parse(raw).size)
    }

    @Test fun legacyParagraphIsOneBlockNotSentences() {
        val raw = "### old\nprose first\n\nsecond paragraph\n    nested code\n- normal"
        val entries = MemoryRuleProjection.parse(raw)
        assertEquals(2, entries.size)
        assertTrue(entries[0].legacyBlock)
        assertEquals("prose first\n\nsecond paragraph\n    nested code", entries[0].text)
    }

    @Test fun metadataNeverBecomesRulesOrSourceLabels() {
        val raw = "<!-- memory-rollup:ledger\n2026-01-01\n-->\n<!-- receipt secret quote hash -->\n## Rollup batch-secret-attempt\n### quote-secret\n- safe\n<!-- malformed\n- hidden\n"
        val entries = MemoryRuleProjection.parse(raw)
        assertEquals(listOf("safe"), entries.map { it.text })
        val fragment = MemoryRuleProjection.project(raw, 12 * 1024).fragment!!
        assertFalse(fragment.contains("secret"))
        assertFalse(entries.single().sources.single().documentGroup.contains("secret"))
    }

    @Test fun crlfAndCrProduceSameView() {
        val raw = "## Rollup 2026-01-01\n- 中文 emoji 😀\n  continuation\n- next\n"
        assertEquals(MemoryRuleProjection.project(raw, 900), MemoryRuleProjection.project(raw.replace("\n", "\r\n"), 900))
        assertEquals(MemoryRuleProjection.project(raw, 900), MemoryRuleProjection.project(raw.replace("\n", "\r"), 900))
    }

    @Test fun finalBudgetIncludesHeaderAndSeparators() {
        val raw = (1..50).joinToString("\n") { "- 规则 $it " + "房".repeat(23) }
        val view = MemoryRuleProjection.project(raw, 700)
        assertTrue(view.entries.isNotEmpty())
        assertEquals(50, view.totalCount)
        assertEquals(50 - view.entries.size, view.omittedCount)
        assertTrue(view.utf8Bytes <= 700)
        assertEquals(view.fragment!!.toByteArray(Charsets.UTF_8).size, view.utf8Bytes)
        assertTrue(view.fragment.startsWith("\n\nMemory rollup"))
        assertTrue(view.fragment.contains("${view.entries.size}/50"))
        assertTrue(view.fragment.contains("not new authorization"))
        assertTrue(view.entries.all { view.fragment.contains(it.rendered()) })
        assertFalse(view.fragment.contains('\uFFFD'))
    }

    @Test fun oversizedEntryIsSkippedWithoutASuffix() {
        val view = MemoryRuleProjection.project("- START " + "x".repeat(2000) + " END\n- tiny", 500)
        assertEquals(listOf("tiny"), view.entries.map { it.text })
        assertEquals(1, view.oversizedCount)
        assertFalse(view.fragment!!.contains("START"))
        assertFalse(view.fragment.contains("END"))
        assertEquals(1, view.omittedCount)
    }

    @Test fun zeroTinyAndEmptyAreHonest() {
        for (cap in listOf(-1, 0, 1, 25)) {
            val view = MemoryRuleProjection.project("- a", cap)
            assertNull(view.fragment)
            assertEquals(0, view.entries.size)
            assertEquals(1, view.omittedCount)
            assertEquals(0, view.utf8Bytes)
        }
        val empty = MemoryRuleProjection.project("<!-- rules -->\n### heading", 12000)
        assertEquals(0, empty.totalCount)
        assertNull(empty.fragment)
        val tooBig = MemoryRuleProjection.project("- " + "x".repeat(5000), 500)
        assertTrue(tooBig.fragment!!.contains("0/1"))
        assertEquals(1, tooBig.omittedCount)
    }

    /**
     * [maint-inject-1205] The window must be shared, and the NEWEST section must
     * be the one that survives a cut — the document is append-only, so "first
     * group first" spent the whole window on the oldest material.
     */
    @Test fun rotationSharesTheWindowAndFavoursTheNewestSection() {
        val raw = "## Rollup 2026-01-01\n- old 1\n- old 2\n- old 3\n## Rollup 2026-02-01\n" +
            (1..30).joinToString("\n") { "- new $it" }
        val order = MemoryRuleProjection.roundRobin(MemoryRuleProjection.parse(raw))
        // Both sections contribute before either contributes a second entry.
        assertEquals(setOf("old 1", "new 1"), order.take(2).map { it.text }.toSet())
        val view = MemoryRuleProjection.project(raw, 440)
        assertTrue("the newest section must be represented", view.entries.any { it.text == "new 1" })
        assertTrue("old rules still get a turn", view.entries.any { it.text == "old 1" })
        // The discriminating case: a cap that fits exactly ONE rule. Fair rotation
        // alone cannot decide it — the leftover group does, and that is where the
        // newest section must win.
        val tiny = MemoryRuleProjection.project(raw, 280)
        assertEquals("the one surviving rule must be the newest", listOf("new 1"),
            tiny.entries.map { it.text })
    }

    @Test fun repeatInputIsByteIdentical() {
        val raw = "## Rollup 2026-01-01\n- rule 1\n- rule 2\n## Rollup 2026-02-01\n- rule 1\n- rule 3"
        assertEquals(MemoryRuleProjection.project(raw, 600), MemoryRuleProjection.project(raw, 600))
    }

    @Test fun unclosedFenceIsKeptAsOneConservativeBlock() {
        val entries = MemoryRuleProjection.parse("- rule\n```\n- hidden bullet\n## Rollup 2026-01-01\n### hidden heading")
        assertEquals(1, entries.size)
        assertTrue(entries.single().text.endsWith("### hidden heading"))
    }
}
