package com.rikkaminis.app.data.repository

import com.rikkaminis.app.workspace.MemoryRuleProjection
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.UUID

class MemoryRuleViewRepositoryTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "rule-view-${UUID.randomUUID()}").apply { mkdirs() }
    @After fun cleanup() { dir.deleteRecursively() }
    private fun rollup(raw: String) { File(dir, "MEMORY-ROLLUP.md").writeText(raw) }

    @Test fun allKeywordsReadUninjectedCompleteRule() {
        val huge = "- unavailable-key " + "房".repeat(5000) + " end-key"
        rollup("## Rollup 2026-01-01\n$huge\n- small")
        val repo = MemoryRepository(dir)
        assertFalse(repo.loadRollupFragment()!!.contains("unavailable-key"))
        val result = repo.getMemory("unavailable-key end-key", "all")
        assertTrue(result.contains(huge))
        assertTrue(result.contains("MEMORY-ROLLUP.md"))
        assertTrue(result.contains("provenance=unknown"))
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 30720)
    }

    @Test fun dailyAndEmptyAllDoNotExpandToHistory() {
        rollup("- rollup-only-key")
        File(dir, "2026-01-01.md").writeText("daily-only-key")
        val repo = MemoryRepository(dir)
        assertFalse(repo.getMemory("rollup-only-key", "daily").contains("- rollup-only-key"))
        assertFalse(repo.getMemory("", "all").contains("rollup-only-key"))
        assertTrue(repo.getMemory("", "all").contains("daily-only-key"))
    }

    @Test fun projectionIsReadOnlyAndMatchesPublicSnapshot() {
        val raw = "## Rollup 2026-01-01\n- first\n## Rollup 2026-01-02\n- first\n- second"
        rollup(raw)
        val before = dir.listFiles()!!.associate { it.name to it.readBytes().toList() }
        val repo = MemoryRepository(dir)
        val view = repo.loadRollupView()!!
        assertEquals(2, view.totalCount)
        assertEquals(view.fragment, repo.loadRollupFragment())
        assertEquals(MemoryRuleProjection.bytes(view.fragment!!), view.utf8Bytes)
        assertTrue(view.utf8Bytes <= view.maxBytes)
        repo.getMemory("first", "all")
        assertEquals(before, dir.listFiles()!!.associate { it.name to it.readBytes().toList() })
    }

    @Test fun metadataAndPersonaAreNotSearchResults() {
        rollup("<!-- receipt\nsecret-quote\n-->\n- safe rule")
        File(dir, "SOUL.md").writeText("persona-secret")
        File(dir, "GLOBAL.md").writeText("global-control")
        val repo = MemoryRepository(dir)
        assertFalse(repo.getMemory("secret", "all").contains("secret-quote"))
        assertFalse(repo.getMemory("persona-secret", "all").contains("[SOUL.md"))
        assertTrue(repo.getMemory("global-control", "all").contains("global-control"))
        assertFalse(repo.deleteFile("GLOBAL.md"))
        assertFalse(repo.deleteFile("SOUL.md"))
        assertFalse(repo.deleteFile("MEMORY-ROLLUP.md"))
    }

    @Test fun oversizeSearchRuleSkippedNotTruncatedAndNextFits() {
        rollup("- key HUGE " + "房".repeat(15000) + " END\n- key tiny")
        val result = MemoryRepository(dir).getMemory("key", "all")
        assertTrue(result.contains("- key tiny"))
        assertFalse(result.contains("HUGE"))
        assertFalse(result.contains("END"))
        assertTrue(result.contains("omitted 1"))
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 30720)
    }

    @Test fun combinedSearchHonoursFinalLineAndByteCaps() {
        File(dir, "GLOBAL.md").writeText("key global control")
        File(dir, "2026-01-01.md").writeText((1..120).joinToString("\n") { "key daily $it" })
        rollup((1..40).joinToString("\n") { "- key rule $it\n  continuation" })
        val result = MemoryRepository(dir).getMemory("key", "all")
        assertTrue(result.contains("global control"))
        assertTrue(result.contains("- key rule 1\n  continuation"))
        assertTrue(result.lines().size <= 60)
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 30720)
    }

    @Test fun editedFileImmediatelyChangesViewWithoutCache() {
        rollup("- old rule")
        val repo = MemoryRepository(dir)
        val first = repo.loadRollupView()!!
        rollup("- new rule")
        val second = repo.loadRollupView()!!
        assertFalse(first.entries == second.entries)
        assertTrue(second.fragment!!.contains("new rule"))
    }
}
