package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.MessageEntity
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToolTranscriptStatusTest {
    private fun assistant(id: String, toolId: String = "call_0") = MessageEntity(
        id = id, sessionId = "s", role = "assistant", sortOrder = 0, createdAt = 0,
        partsJson = """[{"type":"toolUse","value":{"toolUseId":"$toolId","name":"shell_execute","description":"$id"}}]""",
    )

    private fun result(id: String, ok: Boolean, output: String) = assistant(id).copy(
        role = "user",
        partsJson = """[{"type":"toolResult","value":{"toolUseId":"call_0","name":"shell_execute","output":"$output","success":$ok}}]""",
    )

    private val prompt = assistant("user").copy(role = "user", partsJson = """[{"type":"text","value":"next"}]""")

    private fun tools(vararg rows: MessageEntity) =
        buildChatMessagesTranscript(parseRows(rows.toList()), File(".")).flatMap { it.toolBlocks }

    internal fun calls() = tools(
        assistant("第一次调用"), result("r1", true, "error count: 0"), prompt,
        assistant("第二次调用"), result("r2", false, "exit code 1"),
    )

    @Test fun reusedProviderIdDoesNotRecolorEarlierSuccess() {
        val blocks = calls()
        assertEquals(2, blocks.map { it.uiKey }.distinct().size)
        assertEquals(listOf("call_0", "call_0"), blocks.map { it.id })
        assertEquals(listOf(ToolBlockStatus.SUCCESS, ToolBlockStatus.FAILED), blocks.map { it.toolStatus })
        assertEquals(listOf("error count: 0", "exit code 1"), blocks.map { it.content })
    }

    @Test fun consecutiveAssistantTurnsKeepBothResultsEvenWithTheSameId() {
        val blocks = tools(assistant("a"), result("r1", false, "bad"), assistant("b"), result("r2", true, "ok"))
        assertEquals(listOf(ToolBlockStatus.FAILED, ToolBlockStatus.SUCCESS), blocks.map { it.toolStatus })
        assertEquals(listOf("bad", "ok"), blocks.map { it.content })
    }

    @Test fun missingResultIsUnknownAndDoesNotBorrowALaterResult() {
        val blocks = tools(assistant("a"), prompt, assistant("b"), result("r", false, "bad"))
        assertNull(blocks.first().toolStatus)
        assertEquals("", blocks.first().content)
        assertEquals(ToolBlockStatus.FAILED, blocks.last().toolStatus)
    }

    @Test fun interjectionKeepsPendingResultsUntilTheNextAssistantRequest() {
        val rows = listOf(
            assistant("a"), prompt, result("r1", true, "ok"), result("duplicate", false, "ignore"),
            assistant("b"), prompt.copy(id = "interjection"), result("r2", false, "bad"),
        )
        val messages = buildChatMessagesTranscript(parseRows(rows), File("."))
        assertEquals(listOf("next", "next"), messages.filter { it.role == "user" }.map { it.content })
        val blocks = messages.flatMap { it.toolBlocks }
        assertEquals(listOf(ToolBlockStatus.SUCCESS, ToolBlockStatus.FAILED), blocks.map { it.toolStatus })
        assertEquals(listOf("ok", "bad"), blocks.map { it.content })
    }

    @Test fun timeoutKeepsItsClockAfterSaveAndReload() {
        val call = com.rikkaminis.app.data.model.AgentContentPart.ToolUse("call_0", "shell_execute", org.json.JSONObject())
        val block = AssistantBlock("call_0", "tool_use", toolStatus = ToolBlockStatus.TIMEOUT)
        val json = buildAssistantTurnPartsJson(listOf(call), mapOf(block.id to block))
        val rows = tools(assistant("a").copy(partsJson = json), result("r", false, "timeout"))
        assertEquals(ToolBlockStatus.TIMEOUT, rows.single().toolStatus)
    }

    @Test fun parallelResultsCanBeOutOfOrderAndOrdinaryOutputIsNotAStatus() {
        val first = assistant("first", "call_0")
        val second = assistant("second", "call_1")
        val both = first.copy(partsJson = first.partsJson.dropLast(1) + "," + second.partsJson.drop(1))
        val failed = result("r1", false, "failed")
        val ok = result("r2", true, "Deduplicated: 3 files")
        val results = ok.copy(partsJson = ok.partsJson.dropLast(1).replace("call_0", "call_1") + "," + failed.partsJson.drop(1))
        val blocks = tools(both, results)
        assertEquals(listOf(ToolBlockStatus.FAILED, ToolBlockStatus.SUCCESS), blocks.map { it.toolStatus })
        assertEquals(listOf("failed", "Deduplicated: 3 files"), blocks.map { it.content })
    }
}
