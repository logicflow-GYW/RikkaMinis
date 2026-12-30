package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.*
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Real Engine, with an inert stream and explicit transcript receipt callbacks. */
@OptIn(ExperimentalCoroutinesApi::class)
class ContextCapacityPartialSaveTest {
    private val dispatcher = StandardTestDispatcher()
    private val provider = ScriptedProvider("fixture", LLMModel("fixture", "fixture", "fixture"))
    private val capacityError get() = LLMError.ProviderError("maximum context length is 1000 tokens")

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun teardown() { Dispatchers.resetMain() }

    private suspend fun run(
        h: FakeAgentLoopHost,
        saved: MutableList<List<AgentContentPart>>,
        rejectSave: Boolean = false,
    ): AgentLoopRunResult {
        val host = object : AgentLoopHost by h {
            override suspend fun persistAssistantTurn(
                parts: List<AgentContentPart>, usage: LLMUsage?, reasoningContent: String?,
                toolBlockMeta: Map<String, AssistantBlock>, modelId: String?, entryId: String?,
                stableId: String?, anthropicReplay: AnthropicReplay?,
            ): String? {
                if (rejectSave) error("partial save rejected")
                saved.add(parts.toList())
                return h.persistAssistantTurn(parts, usage, reasoningContent, toolBlockMeta,
                    modelId, entryId, stableId, anthropicReplay)
            }
        }
        val directory = Files.createTempDirectory("capacity-partial-").toFile()
        return try {
            val observer = ChatAgentTraceObserver(traceDirResolver = { directory },
                wallClockMs = { 0L }, monotonicClockMs = { 0L }, warn = { _, _ -> })
            AgentLoopEngine(host, observer).runAgentLoop(provider, null)
        } finally { directory.deleteRecursively() }
    }

    private fun host() = FakeAgentLoopHost().apply {
        contextManagementPolicy = ContextManagementPolicy(false, false, false)
    }

    @Test fun textThinkingAndUsageCommitBeforePauseWithoutExecutingCollectedTools() = runTest(dispatcher) {
        val h = host()
        val usage = LLMUsage(20, 5)
        h.scripts.add(TurnScript(listOf(
            LLMStreamChunk.ThinkingDelta("thinking "), LLMStreamChunk.ThinkingDelta("tail"),
            LLMStreamChunk.ReasoningContent("opaque reasoning"),
            LLMStreamChunk.Text("head "), LLMStreamChunk.Text("tail"),
            LLMStreamChunk.ToolUseStart("unexecuted", "fixture_echo"),
            LLMStreamChunk.ToolCallComplete("unexecuted", "fixture_echo", JSONObject()),
            LLMStreamChunk.Usage(usage),
        ), throwAfter = capacityError))
        val saved = mutableListOf<List<AgentContentPart>>()
        assertTrue(run(h, saved) is AgentLoopRunResult.ContextPaused)
        assertEquals("head tail", saved.single().filterIsInstance<AgentContentPart.Text>().joinToString("") { it.text })
        assertTrue(saved.single().none { it is AgentContentPart.ToolUse || it is AgentContentPart.ToolResult })
        assertEquals("opaque reasoning", h.persistedTurns.single().reasoningContent)
        assertEquals(usage, h.persistedTurns.single().usage)
        assertTrue(h.toolExecutions.isEmpty())
        assertTrue(h.persistedToolResults.isEmpty())
        assertEquals("head tail", h.agentHistory.last().content)
        assertNotNull(h.agentHistory.last().dbMessageId)
        assertEquals("head tail" to false, h.assistantSnapshots.last())
        assertEquals("head tail", h.contextPauses.single().continuationTail)
        assertTrue(h.calls.indexOfFirst { it.startsWith("persistAssistantTurn#") } < h.calls.indexOf("pauseForContext"))
        assertEquals(1, h.modelDispatches.size)
    }

    @Test fun failedPartialWriteCannotAdvertiseSafelySavedPause() = runTest(dispatcher) {
        val h = host()
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.Text("head"), LLMStreamChunk.Text(" tail")), throwAfter = capacityError))
        try {
            run(h, mutableListOf(), rejectSave = true)
            fail("must surface the save failure")
        } catch (failure: IllegalStateException) {
            assertEquals("partial save rejected", failure.message)
        }
        assertTrue(h.contextPauses.isEmpty())
        assertTrue(h.persistedTurns.isEmpty())
        assertEquals(1, h.modelDispatches.size)
    }

    @Test fun keptLengthContinuationAndFailedTailCommitOnceToOneHistoryEntry() = runTest(dispatcher) {
        val h = host()
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.Text("first segment "), LLMStreamChunk.Finished("length"))))
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.Text("second "), LLMStreamChunk.Text("segment")), throwAfter = capacityError))
        val saved = mutableListOf<List<AgentContentPart>>()
        assertTrue(run(h, saved) is AgentLoopRunResult.ContextPaused)
        val expected = "first segment second segment"
        assertEquals(expected, saved.single().filterIsInstance<AgentContentPart.Text>().joinToString("") { it.text })
        val assistants = h.agentHistory.filter { it.role == LLMMessage.Role.ASSISTANT }
        assertEquals(1, assistants.size)
        assertEquals(expected, assistants.single().content)
        assertNotNull(assistants.single().dbMessageId)
        assertEquals(expected to false, h.assistantSnapshots.last())
        assertEquals(expected, h.contextPauses.single().continuationTail)
    }

    @Test fun thinkingOnlyPartialReceivesDurableRowBeforePause() = runTest(dispatcher) {
        val h = host()
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.ThinkingDelta("first "), LLMStreamChunk.ThinkingDelta("last")), throwAfter = capacityError))
        assertTrue(run(h, mutableListOf()) is AgentLoopRunResult.ContextPaused)
        assertEquals("first last", h.persistedTurns.single().reasoningContent)
        assertEquals("first last", h.agentHistory.last().reasoningContent)
        assertNotNull(h.agentHistory.last().dbMessageId)
        assertEquals("", h.contextPauses.single().continuationTail)
    }
}
