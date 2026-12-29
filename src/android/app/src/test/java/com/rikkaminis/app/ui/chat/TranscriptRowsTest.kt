package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class TranscriptRowsTest {
    private fun row(id: String, text: String = "", vararg ids: String) = ChatMessage(
        id = id, role = "assistant", content = text, sourceDbIds = listOf(id),
        toolBlocks = ids.map { AssistantBlock(it, "tool_use", id) },
    )

    @Test fun lastBlockPositionAndValueSurviveAlongWithSourceIdsAndLastError() {
        val first = row("a", " A ", "x", "y", "z").copy(error = "old", attachmentNames = listOf("a.txt"))
        val middle = row("b", "  ", "x", "w", "x").copy(error = "recent")
        val last = row("c", "C", "y")
        val result = mergeTranscriptRows(listOf(first, middle, last)).single()
        assertEquals(first.copy(
            id = "c", content = " A \n\nC", sourceDbIds = listOf("a", "b", "c"), error = "recent",
            toolBlocks = listOf(first.toolBlocks[2], middle.toolBlocks[1], middle.toolBlocks[2], last.toolBlocks[0]),
        ), result)
    }

    @Test fun allBlankUsesLastBodyAndUserSeparatesRuns() {
        val user = ChatMessage("u", "user", "prompt")
        val single = row("c", "answer", "t", "t")
        val out = mergeTranscriptRows(listOf(row("a", " "), row("b", "\t"), user, single))
        assertEquals(3, out.size)
        assertEquals("\t", out.first().content)
        assertSame(user, out[1])
        assertSame(single, out[2])
        assertEquals(emptyList<ChatMessage>(), mergeTranscriptRows(emptyList()))
    }

    @Test fun longToolChainRetainsEverySourceInOrder() {
        val rows = List(5000) { row("$it", "chunk", "block$it") }
        val result = mergeTranscriptRows(rows).single()
        assertEquals(rows.map { it.id }, result.sourceDbIds)
        assertEquals(rows.flatMap { it.toolBlocks }, result.toolBlocks)
        assertEquals(rows.joinToString("\n\n") { it.content }, result.content)
    }
}
