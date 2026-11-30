package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AgentToolParam
import com.rikkaminis.app.data.model.AnthropicReplay
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.LLMUsage
import com.rikkaminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * [fix/persist-failed-tools-1130] Drives the REAL loop through
 * [FakeAgentLoopHost]. Only the persistence/tool verbs are observed; no retry,
 * fallback or UI behaviour is replaced.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FailedToolTurnEngineTest {

    private val mainDispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(mainDispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun provider() = ScriptedProvider("p-main", LLMModel(id = "m-main", displayName = "m-main", provider = "scripted"))

    private fun engine(host: AgentLoopHost) = AgentLoopEngine(
        host,
        ChatAgentTraceObserver(
            traceDirResolver = { _ -> null },
            wallClockMs = { 0L },
            monotonicClockMs = { 0L },
            warn = { _, _ -> },
        ),
    )

    private fun fake() = FakeAgentLoopHost(
        agentTools = listOf(
            AgentToolDefinition(
                name = "shell_execute",
                description = "harness shell",
                parameters = mapOf("command" to AgentToolParam("string", "command")),
            ),
        ),
    )

    /** Two calls in one turn: the first returns, the second throws. */
    private fun twoCallTurn() = TurnScript(
        chunks = listOf(
            LLMStreamChunk.Started,
            LLMStreamChunk.Usage(LLMUsage(inputTokens = 10, outputTokens = 2)),
            LLMStreamChunk.ToolUseStart("finished", "shell_execute"),
            LLMStreamChunk.ToolInputDelta("finished", "{\"command\":\"printf finished\"}"),
            LLMStreamChunk.ToolCallComplete("finished", "shell_execute", JSONObject("{\"command\":\"printf finished\"}")),
            LLMStreamChunk.ToolUseStart("unfinished", "shell_execute"),
            LLMStreamChunk.ToolInputDelta("unfinished", "{\"command\":\"printf unfinished\"}"),
            LLMStreamChunk.ToolCallComplete("unfinished", "shell_execute", JSONObject("{\"command\":\"printf unfinished\"}")),
            LLMStreamChunk.Finished("tool_calls"),
        ),
    )

    @Test
    fun `sibling tool exception preserves exactly the completed pair`() = runTest(mainDispatcher) {
        val fake = fake().also { it.scripts.add(twoCallTurn()) }
        var calls = 0
        var assistant: List<AgentContentPart> = emptyList()
        val resultRows = mutableListOf<List<AgentContentPart>>()
        val host = object : AgentLoopHost by fake {
            override suspend fun executeTool(
                name: String,
                argsJson: String,
                toolId: String,
                toolBlocks: MutableList<AssistantBlock>,
                assistantId: String,
                currentText: String,
            ): ToolExecutionResult {
                calls++
                if (calls == 2) error("second tool threw")
                return ToolExecutionResult(
                    output = "finished raw output",
                    success = true,
                    imageData = byteArrayOf(8),
                    imageMimeType = "image/png",
                    imageLinuxPath = "/tmp/image.png",
                )
            }

            override suspend fun persistAssistantTurn(
                parts: List<AgentContentPart>,
                usage: LLMUsage?,
                reasoningContent: String?,
                toolBlockMeta: Map<String, AssistantBlock>,
                modelId: String?,
                entryId: String?,
                stableId: String?,
                anthropicReplay: AnthropicReplay?,
            ): String? {
                assistant = parts
                return "assistant-row"
            }

            override suspend fun updatePersistedAssistantTurn(
                dbId: String,
                parts: List<AgentContentPart>,
                toolBlockMeta: Map<String, AssistantBlock>,
                anthropicReplay: AnthropicReplay?,
            ) { assistant = parts }

            override suspend fun persistToolResultMessage(
                parts: List<AgentContentPart>,
                transcriptRedactions: Map<String, String>,
            ): String? {
                resultRows.add(parts.toList())
                return "result-row"
            }
        }

        try {
            engine(host).runAgentLoop(provider(), systemPrompt = null)
            fail("the primary tool failure must propagate")
        } catch (e: IllegalStateException) {
            assertEquals("second tool threw", e.message)
        }

        assertEquals("both calls were dispatched", 2, calls)
        assertEquals(
            "only the completed call is in the durable assistant row",
            listOf("finished"),
            assistant.filterIsInstance<AgentContentPart.ToolUse>().map { it.id },
        )
        val stored = resultRows.single().filterIsInstance<AgentContentPart.ToolResult>().single()
        assertEquals("finished", stored.id)
        assertEquals("finished raw output", stored.content)
        assertFalse(stored.isError)
        assertArrayEquals(byteArrayOf(8), stored.imageData)
        assertEquals("/tmp/image.png", stored.imageLinuxPath)

        val historyParts = fake.agentHistory.flatMap { it.contentParts }
        assertEquals(
            "the in-memory continuation keeps the same pair",
            listOf("finished"),
            historyParts.filterIsInstance<AgentContentPart.ToolUse>().map { it.id },
        )
        assertEquals(
            "no orphan tool_result",
            listOf("finished"),
            historyParts.filterIsInstance<AgentContentPart.ToolResult>().map { it.id },
        )

        assertTrue(
            "the unfinished call is not left as a fake pill",
            fake.lastBlocks.none { it.id == "unfinished" },
        )
        assertEquals(
            "the completed pill shows its real outcome",
            ToolBlockStatus.SUCCESS,
            fake.lastBlocks.first { it.id == "finished" }.toolStatus,
        )
    }

    @Test
    fun `failure after a normally persisted tool turn does not duplicate rows`() = runTest(mainDispatcher) {
        val primary = IllegalStateException("FallbackExhaustedError")
        val fake = fake().also {
            it.scripts.add(twoCallTurn())
            it.scripts.add(TurnScript(throwBefore = primary))
        }
        var resultRows = 0
        val host = object : AgentLoopHost by fake {
            override suspend fun persistToolResultMessage(
                parts: List<AgentContentPart>,
                transcriptRedactions: Map<String, String>,
            ): String? {
                resultRows++
                return "results"
            }
        }

        try {
            engine(host).runAgentLoop(provider(), systemPrompt = null)
            fail("expected the request-level failure")
        } catch (e: IllegalStateException) {
            assertSame("the original failure is kept, not replaced", primary, e)
        }

        assertEquals("the normal path wrote the pair exactly once", 1, resultRows)
        assertEquals(2, fake.toolExecutions.size)
    }
}
