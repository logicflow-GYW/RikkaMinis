package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.model.AgentContentPart
import java.io.File
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class ChatRestoreAllocationTest {
    private val dir = File(".")

    private fun row(role: String, vararg parts: ParsedPart): ParsedRow {
        val entity = MessageEntity(role, "session", role, "[]", 0L, sortOrder = 0)
        return ParsedRow(entity, parts.toList(), entity.partsJson.length, malformed = false)
    }

    @Test fun plainTextIsSharedAcrossBothRepresentations() {
        val text = "长消息".repeat(4000)
        val parsed = listOf(row("user", ParsedPart.Text(text)))
        val ui = buildChatMessagesTranscript(parsed, dir).single()
        val llm = buildLlmMessagesFromParsed(parsed, dir) { _, _ -> null }.single()
        assertSame(text, ui.content)
        assertSame(text, llm.content)
    }

    @Test fun multipartTextKeepsDisplayOffsetsAndModelOnlyParts() {
        val inventory = "<user-attached-files>file</user-attached-files>"
        val parsed = listOf(row("user",
            ParsedPart.Text("前😀"), ParsedPart.Text(inventory),
            ParsedPart.Text("问：粘贴", pasteStart = 2), ParsedPart.Text("内容"),
        ))
        val ui = buildChatMessagesTranscript(parsed, dir).single()
        val llm = buildLlmMessagesFromParsed(parsed, dir) { _, _ -> null }.single()
        assertEquals("前😀问：粘贴内容", ui.content)
        assertEquals("前😀问：".length, ui.pasteStartIndex)
        assertEquals(ui.content, llm.content)
        assertEquals(AgentContentPart.Text(inventory), llm.contentParts[1])
    }

    @Test fun toolPreviewMatchesLast80LinesAndModelKeepsFullOutput() {
        val random = Random(108)
        val separators = listOf("\n", "\r", "\r\n")
        val call = row("assistant", ParsedPart.ToolUse("id", "shell", "{}", "", null, null))
        for (n in listOf(0, 1, 78, 79, 80, 81, 160, 16000)) {
            for (separator in separators + "mixed") {
                val output = buildString {
                    repeat(n) { i ->
                        if (i % 3 != 0) append("行$i")
                        append(if (separator == "mixed") separators.random(random) else separator)
                    }
                    if (n % 2 == 0) append("末行😀")
                }
                val parsed = listOf(call, row("user", ParsedPart.ToolResult("id", "shell", output, true)))
                val ui = buildChatMessagesTranscript(parsed, dir).single()
                val llm = buildLlmMessagesFromParsed(parsed, dir) { _, _ -> null }.last()
                assertEquals(output.lines().takeLast(80).joinToString("\n"), ui.toolBlocks.single().content)
                assertSame(output, (llm.contentParts.single() as AgentContentPart.ToolResult).content)
            }
        }
    }
}
