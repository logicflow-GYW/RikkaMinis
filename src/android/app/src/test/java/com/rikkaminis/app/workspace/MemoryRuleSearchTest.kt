package com.rikkaminis.app.workspace

import org.junit.Assert.*
import org.junit.Test

class MemoryRuleSearchTest {
    @Test fun keywordsMatchWholeMultilineEntry() {
        val raw = "- alpha start\n  beta continuation\n  ```\n  value  1\n  ```\n- other"
        val result = MemoryRuleSearch.search(raw, "ALPHA beta", 60, 30000)
        assertEquals(1, result.matchedCount)
        assertEquals(1, result.entries.size)
        // The writer's one-level continuation indent is not rule content; the
        // rule's own double space inside the code line is.
        assertTrue(result.text.contains("value  1\n```"))
        assertTrue(result.text.contains("provenance=unknown"))
    }
    @Test fun keywordsCannotMatchAcrossTwoRules() {
        val out = MemoryRuleSearch.search("- alpha\n- beta", "alpha beta", 60, 30000)
        assertEquals(0, out.matchedCount)
        assertEquals("", out.text)
    }
    @Test fun unselectedRuleCanBeRetrieved() {
        val raw = "- HUGE " + "x".repeat(800) + " end-marker\n- small"
        val view = MemoryRuleProjection.project(raw, 500)
        assertFalse(view.entries.any { it.text.startsWith("HUGE") })
        val found = MemoryRuleSearch.search(raw, "HUGE end-marker", 60, 2000)
        assertEquals(1, found.entries.size)
        assertTrue(found.text.contains("end-marker"))
    }
    @Test fun noKeywordsDoesNotDumpHistory() {
        val out = MemoryRuleSearch.search("- secret rule", "  \n", 60, 30000)
        assertEquals(0, out.matchedCount)
        assertEquals("", out.text)
    }
    @Test fun lineAndByteCapsNeverSplitRules() {
        val raw = "- key long\n" + "  line\n".repeat(70) + "- key small"
        val out = MemoryRuleSearch.search(raw, "key", 20, 300)
        assertEquals(2, out.matchedCount)
        assertEquals(listOf("key small"), out.entries.map { it.text })
        assertEquals(1, out.omittedCount)
        assertTrue(out.lineCount <= 20)
        assertTrue(out.utf8Bytes <= 300)
        assertFalse(out.text.contains("long"))
        assertEquals(out.text.toByteArray(Charsets.UTF_8).size, out.utf8Bytes)
    }
    @Test fun metadataIsNotSearchable() {
        val raw = "<!-- receipt\nquote-secret hash-secret\n-->\n- real rule"
        assertEquals(0, MemoryRuleSearch.search(raw, "secret", 60, 30000).matchedCount)
        assertEquals(1, MemoryRuleSearch.search(raw, "real", 60, 30000).matchedCount)
    }
    @Test fun duplicateResultsRetainMultipleGroupsOnce() {
        val raw = "## Rollup 2026-01-01\n- value\n## Rollup 2026-01-02\n- value"
        val out = MemoryRuleSearch.search(raw, "value", 60, 30000)
        assertEquals(1, out.matchedCount)
        assertEquals(2, out.entries.single().sources.size)
        assertTrue(out.text.contains("2026-01-01"))
        assertTrue(out.text.contains("2026-01-02"))
    }
}
