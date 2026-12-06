package com.rikkaminis.app.data.repository

import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** A user-directed file edit is a complete maintenance path, with no rollup job. */
class MemoryConversationMaintenanceTest {
    private val dir = File(System.getProperty("java.io.tmpdir"), "memory-conversation-${UUID.randomUUID()}")
        .apply { mkdirs() }
    private val repo = MemoryRepository(dir)
    @After fun clean() { dir.deleteRecursively() }

    @Test fun `a conversational file edit is read by search and next prompt without running any rollup`() {
        val file = File(dir, "MEMORY-ROLLUP.md")
        file.writeText("- 旧的临时安排\n")
        assertTrue(repo.loadRollupFragment()!!.contains("旧的临时安排"))

        // Same filesystem path used by normal file tools, after the user asks
        // the agent to consolidate it. No completion ledger or scheduler needed.
        file.writeText("### 用户确认的约定\n\n- 独特维护约定：先核实证据再下结论\n")
        val expected = file.readText()
        val fragment = repo.loadRollupFragment()!!
        val search = repo.getMemory("独特维护约定", "all")
        assertTrue(fragment.contains("先核实证据再下结论"))
        assertFalse(fragment.contains("旧的临时安排"))
        assertTrue(search.contains("先核实证据再下结论"))
        assertEquals("reads must never normalize or rewrite edited memory", expected, file.readText())
        assertEquals(listOf("MEMORY-ROLLUP.md"), dir.listFiles()!!.map { it.name })
    }
}
