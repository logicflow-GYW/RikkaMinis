package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.MessageEntity
import org.json.JSONArray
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

    @Test fun retainedResultsPreserveStoredOutputAndFlagsAndExcludeLaterCalls() {
        val assistant = row("assistant")
        val first = """{"type":"toolResult","value":{"toolUseId":"same","name":"read","output":"[REDACTED]","success":false,"extra":42}}"""
        val second = first.replace("[REDACTED]", "later")
        val unrelated = second.replace("same", "another")
        val mismatch = second.replace("read", "wrong")
        val result = row("result", "$unrelated,$mismatch,$first,$second").copy(role = "user")
        val kept = retainedToolResultsForRerun(listOf(assistant, result), assistant, JSONArray("[$use]"))!!
        assertEquals(result.id, kept.id)
        val parts = JSONArray(kept.partsJson)
        assertEquals(1, parts.length())
        val value = parts.getJSONObject(0).getJSONObject("value")
        assertEquals("[REDACTED]", value.getString("output"))
        assertEquals(false, value.getBoolean("success"))
        assertEquals(42, value.getInt("extra"))
    }

    @Test fun splitLegacyResultsCanCrossInterjectionsButStopAtTheNextAssistant() {
        val assistant = row("a")
        val first = """{"type":"toolResult","value":{"toolUseId":"same","output":"one"}}"""
        val carrier = row("r1", first).copy(role = "user")
        val second = row("r2", first.replace("one", "two")).copy(role = "user")
        val kept = JSONArray("[$use,$use]")
        fun results(vararg after: MessageEntity): JSONArray {
            val rows = listOf(assistant, carrier) + after
            return JSONArray(retainedToolResultsForRerun(rows, assistant, kept)!!.partsJson)
        }
        assertEquals(2, results(second).length())
        assertEquals(1, results(row("another"), second).length())
        val prompt = row("user", """{"type":"text","value":"next"}""").copy(role = "user")
        assertEquals(2, results(prompt, second).length())
        assertEquals(second.id, retainedToolResultsForRerun(listOf(assistant, prompt, second), assistant, kept)?.id)
        assertNull(retainedToolResultsForRerun(listOf(assistant, prompt, row("next"), second), assistant, kept))
        assertNull(retainedToolResultsForRerun(listOf(assistant, carrier), assistant, JSONArray()))
    }
}
