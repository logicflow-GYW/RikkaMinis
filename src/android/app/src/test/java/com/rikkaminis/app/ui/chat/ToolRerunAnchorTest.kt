package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ToolRerunAnchorTest {
    private fun tool(key: String, id: String = "same") =
        AssistantBlock(id, "tool_use", toolName = "read", toolUiKey = key)

    private fun answer(id: String, vararg calls: AssistantBlock) =
        ChatMessage(id, "assistant", "", toolBlocks = calls.toList())

    private val use = """{"type":"toolUse","value":{"toolUseId":"same","name":"read"}}"""
    private fun row(id: String, parts: String = use) = MessageEntity(
        id, "session", "assistant", "[$parts]", createdAt = 0L, sortOrder = 0,
    )

    @Test fun uiKeyResolvesReusedCallButAmbiguousLegacyIdsAreRejected() {
        val rows = listOf(
            answer("old", tool("old:0")),
            answer("new", tool("new:0"), tool("new:1"), tool("new:2", "unique")),
        )
        assertEquals(ToolRerunTarget(1, 1), findToolRerunTarget(rows, "new:1"))
        assertEquals(ToolRerunTarget(1, 2), findToolRerunTarget(rows, "unique"))
        assertNull(findToolRerunTarget(rows, "same"))
        assertNull(findToolRerunTarget(rows, "not-found"))
    }

    @Test fun onlyTheSelectedBubbleOwnsTheCut() {
        val selected = row("selected")
        val rows = listOf(row("earlier"), selected, row("later"))
        val blocks = listOf(tool("selected:0"))
        assertEquals(ToolRerunCut(selected, 0), findToolRerunCut(rows, setOf("selected"), blocks, 0))
        assertNull(findToolRerunCut(rows, emptySet(), blocks, 0))
        assertNull(findToolRerunCut(rows, setOf("missing"), blocks, 0))
    }

    @Test fun aMergedBubbleResolvesRepeatedIdsByOccurrenceInTheOriginalParts() {
        val second = row("b", """$use,{"type":"hidden"},$use""")
        val rows = listOf(row("earlier"), row("a"), second)
        val blocks = listOf(tool("a:0"), tool("b:0"), AssistantBlock("x", "text"), tool("b:1"))
        val owners = setOf("a", "b")
        assertEquals(ToolRerunCut(second, 2), findToolRerunCut(rows, owners, blocks, 3))
        assertNull(findToolRerunCut(rows.drop(2), owners, blocks, 1))
        assertNull(findToolRerunCut(rows, owners, blocks.dropLast(1), 0))
        assertNull(findToolRerunCut(rows, owners, blocks, 2))
    }

    @Test fun shortcutNeverWalksPastAnAttachmentOnlyPromptQueuedInputOrAnotherAnswer() {
        // Only size matters to userRowHasVisibleContent. No platform Uri needed.
        val attachments = object : AbstractList<Nothing>() {
            override val size = 1
            override fun get(index: Int): Nothing = error("unexpected URI read")
        }
        val before = ChatMessage("old", "user", "earlier question")
        val prompt = ChatMessage("new", "user", "", attachmentUris = attachments)
        val answer = answer("a", tool("a:0"))
        assertSame(prompt, precedingToolRerunUser(listOf(before, prompt, answer), 2))
        assertNull(precedingToolRerunUser(listOf(before, prompt.copy(isQueued = true), answer), 2))
        assertNull(precedingToolRerunUser(listOf(before, answer, answer), 2))
    }
}
