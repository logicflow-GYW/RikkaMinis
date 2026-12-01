package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The failure barrier is tested with durable-row callbacks, not UI block status. */
class CompletedToolTurnPersistenceTest {
    private fun use(id: String) = AgentContentPart.ToolUse(id, "shell_execute", JSONObject("{\"command\":\"$id\"}"))
    private fun result(id: String, error: Boolean = false) = AgentContentPart.ToolResult(
        id, "shell_execute", "raw:$id\n\u0000", error, byteArrayOf(1, 2), "image/png", "/tmp/$id.png",
    )

    private class Rows {
        var assistant: List<AgentContentPart> = emptyList()
        val results = mutableListOf<List<AgentContentPart.ToolResult>>()
        var assistantWrites = 0
        var rejectResults = false
        // [fix/tool-result-receipt-1201] The result write reports its ROW
        // RECEIPT. `nullReceipt` models a write that returned without one (no
        // row landed) -- the case the barrier must NOT call a success.
        var nullReceipt = false
        fun barrier(parts: List<AgentContentPart>, history: (List<AgentContentPart>, List<AgentContentPart.ToolResult>) -> Unit = { _, _ -> }, source: () -> List<AgentContentPart.ToolResult>) =
            CompletedToolTurnPersistence({ parts }, source, history,
                persistAssistant = { assistant = it; assistantWrites++; "row-$assistantWrites" },
                persistResults = {
                    if (rejectResults) error("disk unavailable")
                    if (nullReceipt) null else { results.add(it); "result-${results.size}" }
                },
            )
    }

    @Test fun `completed tool survives failure before the next model request`() = runBlocking {
        val rows = Rows()
        val output = result("a")
        val barrier = rows.barrier(listOf(use("a"))) { listOf(output) }
        val primary = IllegalStateException("FallbackExhaustedError")
        try { throw primary } catch (caught: Exception) { barrier.flush(); assertSame(primary, caught) }
        assertEquals(listOf("a"), rows.assistant.filterIsInstance<AgentContentPart.ToolUse>().map { it.id })
        assertEquals(listOf(output), rows.results.single())
    }

    @Test fun `unfinished tool without result is not persisted or fabricated`() = runBlocking {
        val rows = Rows()
        rows.barrier(listOf(use("running"))) { emptyList() }.flush()
        assertEquals(1, rows.assistantWrites)
        assertTrue(rows.assistant.isEmpty())
        assertTrue(rows.results.isEmpty())
    }

    @Test fun `completed sibling survives while incomplete tail is excluded`() = runBlocking {
        val rows = Rows()
        rows.barrier(listOf(AgentContentPart.Text("before"), use("a"), use("b"))) { listOf(result("a")) }.flush()
        assertEquals(listOf(AgentContentPart.Text("before"), use("a")).map { it.javaClass }, rows.assistant.map { it.javaClass })
        assertEquals(listOf("a"), rows.assistant.filterIsInstance<AgentContentPart.ToolUse>().map { it.id })
        assertEquals(listOf("a"), rows.results.single().map { it.id })
    }

    @Test fun `original order ids raw output errors and image fields survive`() = runBlocking {
        val rows = Rows()
        val a = result("a", true)
        val b = result("b")
        rows.barrier(listOf(use("a"), use("b"))) { listOf(b, a) }.flush()
        assertEquals(listOf(a, b), rows.results.single())
        assertSame(a, rows.results.single()[0])
        assertArrayEquals(byteArrayOf(1, 2), rows.results.single()[0].imageData)
    }

    @Test fun `normal path acknowledged as persisted does not write again`() = runBlocking {
        val rows = Rows()
        val barrier = rows.barrier(listOf(use("a"))) { listOf(result("a")) }
        barrier.markPersisted()
        barrier.flush()
        assertEquals(0, rows.assistantWrites)
        assertTrue(rows.results.isEmpty())
    }

    @Test fun `repeated failure flush is idempotent`() = runBlocking {
        val rows = Rows()
        val barrier = rows.barrier(listOf(use("a"))) { listOf(result("a")) }
        barrier.flush(); barrier.flush()
        assertEquals(1, rows.assistantWrites)
        assertEquals(1, rows.results.size)
    }

    @Test fun `orphan results are excluded and duplicate ids do not duplicate rows`() = runBlocking {
        val rows = Rows()
        val a = result("a")
        rows.barrier(listOf(use("a"))) { listOf(a, a, result("orphan")) }.flush()
        assertEquals(listOf(a), rows.results.single())
    }

    @Test fun `continuation history is rebuilt as complete pairs before disk write`() = runBlocking {
        val rows = Rows()
        var historyUses = listOf("a", "running")
        var historyResults = emptyList<String>()
        val barrier = rows.barrier(listOf(use("a"), use("running")), history = { parts, results ->
            historyUses = parts.filterIsInstance<AgentContentPart.ToolUse>().map { it.id }
            historyResults = results.map { it.id }
        }) { listOf(result("a")) }
        barrier.flush()
        assertEquals(listOf("a"), historyUses)
        assertEquals(historyUses, historyResults)
        assertEquals(rows.assistant.filterIsInstance<AgentContentPart.ToolUse>().map { it.id }, rows.results.single().map { it.id })
    }

    @Test fun `secondary persistence failure is not an acknowledged success`() = runBlocking {
        val rows = Rows().also { it.rejectResults = true }
        val barrier = rows.barrier(listOf(use("a"))) { listOf(result("a")) }
        val primary = IllegalStateException("stream failed")
        try { barrier.flush(); fail("must throw") } catch (secondary: IllegalStateException) { primary.addSuppressed(secondary) }
        assertEquals("stream failed", primary.message)
        assertEquals("disk unavailable", primary.suppressed.single().message)
        assertTrue(rows.results.isEmpty())
        rows.rejectResults = false
        barrier.flush()
        assertEquals(1, rows.results.size)
    }

    // ── [fix/tool-result-receipt-1201] the receipt checkpoints ──────────────

    @Test fun `result row without a receipt does not retire the slice`() = runBlocking {
        val rows = Rows().also { it.nullReceipt = true }
        val barrier = rows.barrier(listOf(use("a"))) { listOf(result("a")) }
        // No receipt == no durable result row. Returning a row id here would
        // let the caller advance its cursor past a tool_result the transcript
        // never recorded.
        assertNull(barrier.flush())
        assertTrue(rows.results.isEmpty())
    }

    @Test fun `a missing receipt can still be retried without a second assistant row`() = runBlocking {
        val rows = Rows().also { it.nullReceipt = true }
        val barrier = rows.barrier(listOf(use("a"))) { listOf(result("a")) }
        assertNull(barrier.flush())
        rows.nullReceipt = false
        assertNotNull(barrier.flush())
        assertEquals(1, rows.assistantWrites)
        assertEquals(1, rows.results.size)
    }

    @Test fun `throwing result write also reuses the assistant row on retry`() = runBlocking {
        val rows = Rows().also { it.rejectResults = true }
        val barrier = rows.barrier(listOf(use("a"))) { listOf(result("a")) }
        try { barrier.flush(); fail("must throw") } catch (e: IllegalStateException) {
            assertEquals("disk unavailable", e.message)
        }
        rows.rejectResults = false
        assertNotNull(barrier.flush())
        assertEquals(1, rows.assistantWrites)
        assertEquals(1, rows.results.size)
    }
}
