package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class AttemptToolIdsTest {
    @Test fun retryDropsPartialInputsButNotEarlierTurns() {
        val rings = mutableMapOf("old" to mutableListOf("saved"))
        val failed = AttemptToolIds(emptyList(), rings)
        for (raw in listOf("old", "c", "c")) {
            val id = failed.start(raw)
            assertEquals(id, failed.input(raw))
            rings[id] = mutableListOf("partial")
        }
        failed.rollback()
        assertEquals(mapOf("old" to listOf("saved")), rings)
        val retry = AttemptToolIds(emptyList(), rings)
        assertEquals("c", retry.start("c"))
        assertEquals("c", retry.input("c"))
        assertEquals("c", retry.complete("c"))
    }

    @Test fun batchedCompletionsMatchStartsEvenWithLiteralSuffixes() {
        val ids = AttemptToolIds(listOf("c-3"), mutableMapOf())
        val raw = listOf("c", "c", "c-2", "c", "c-2")
        val started = raw.map { ids.start(it).also { id -> assertEquals(id, ids.input(it)) } }
        assertEquals(raw.size, started.toSet().size)
        assertEquals(false, "c-3" in started)
        assertEquals(started, raw.map(ids::complete))
        assertEquals(false, ids.complete("c") in started)
        assertEquals(ids.input("x"), ids.complete("x"))
    }
}
