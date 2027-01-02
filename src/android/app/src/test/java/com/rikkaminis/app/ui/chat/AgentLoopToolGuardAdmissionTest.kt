package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AgentToolParam
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.guard.GuardVerdict
import com.rikkaminis.app.guard.ToolLoopScope
import com.rikkaminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Keeps the existing guard decision in the real dispatch path, inside lease ownership. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentLoopToolGuardAdmissionTest {
    private val dispatcher = StandardTestDispatcher()
    private val session = "t1-guard-admission"
    private val clickArgs = """{"action":"click","selector":"#next"}"""

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        ToolLoopScope.onUserTurn(session)
    }

    @After fun tearDown() {
        ToolLoopScope.onUserTurn(session)
        Dispatchers.resetMain()
    }

    @Test fun `guard refusal never starts its leaf and releases capacity for the following read`() = runTest(dispatcher) {
        // Drive the public guard adapter to its existing repeat stop. The
        // selector has no outward keywords, so this never invokes pacing.
        repeat(11) {
            val verdict = ToolLoopScope.beforeCall(session, "browser_use", clickArgs)
            assertFalse(verdict is GuardVerdict.Refuse)
            ToolLoopScope.afterCall(session, "browser_use", clickArgs, ToolExecutionResult("ok", true), verdict)
        }
        assertTrue(ToolLoopScope.beforeCall(session, "browser_use", clickArgs) is GuardVerdict.Refuse)

        val fake = FakeAgentLoopHost(agentTools = listOf(
            AgentToolDefinition("browser_use", "controlled action", mapOf(
                "action" to AgentToolParam("string", "action"),
                "selector" to AgentToolParam("string", "selector"),
            )),
            AgentToolDefinition("file_read", "controlled read", mapOf(
                "path" to AgentToolParam("string", "path"),
            )),
        ))
        fake.scripts.add(TurnScript(chunks = buildList {
            add(LLMStreamChunk.Started)
            for ((id, name, args) in listOf(
                Triple("blocked-click", "browser_use", clickArgs),
                Triple("read-after-refusal", "file_read", """{"path":"/var/minis/workspace/input.txt"}"""),
            )) {
                add(LLMStreamChunk.ToolUseStart(id, name))
                add(LLMStreamChunk.ToolInputDelta(id, args))
                add(LLMStreamChunk.ToolCallComplete(id, name, JSONObject(args)))
            }
            add(LLMStreamChunk.Finished("tool_calls"))
        }))
        fake.scripts.add(TurnScript(chunks = listOf(
            LLMStreamChunk.Started,
            LLMStreamChunk.Text("Read complete; the action was refused."),
            LLMStreamChunk.Finished("stop"),
        )))
        val trace = ChatAgentTraceObserver(
            traceDirResolver = { _ -> null },
            wallClockMs = { 0L }, monotonicClockMs = { 0L }, warn = { _, _ -> },
        )
        val snapshots = mutableListOf<List<AssistantBlock>>()
        val entered = mutableListOf<String>()
        var capturedBudget: AgentExecutionBudget? = null
        val host = object : AgentLoopHost by fake {
            override val activeSessionId: String = session

            override fun updateAssistantMessage(
                assistantId: String, text: String, isStreaming: Boolean,
                blocks: List<AssistantBlock>, isAwaitingModelResponse: Boolean,
            ) {
                snapshots.add(blocks.toList())
                fake.updateAssistantMessage(assistantId, text, isStreaming, blocks, isAwaitingModelResponse)
            }

            override suspend fun executeTool(
                name: String, argsJson: String, toolId: String,
                toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
            ): ToolExecutionResult {
                entered.add(toolId)
                capturedBudget = trace.activeRunBudget!!
                assertEquals("only this read retains a slot after refusal", 1, capturedBudget!!.snapshot().concurrentToolsActive)
                return ToolExecutionResult("real read result", true)
            }
        }
        val provider = ScriptedProvider("p-main", LLMModel("m-main", "m-main", "scripted"))
        AgentLoopEngine(host, trace).runAgentLoop(provider, null)
        assertEquals(listOf("read-after-refusal"), entered)
        assertTrue("the refused action must never publish a start", snapshots.none { blocks ->
            blocks.any { it.id == "blocked-click" && it.toolStatus == ToolBlockStatus.RUNNING }
        })
        val results = fake.agentHistory.flatMap { it.contentParts }.filterIsInstance<AgentContentPart.ToolResult>()
        assertEquals(listOf("blocked-click", "read-after-refusal"), results.map { it.id })
        assertTrue(results[0].isError)
        assertTrue(results[0].content.startsWith("[loop_guard] browser_use was not run."))
        assertFalse(results[1].isError)
        assertEquals("real read result", results[1].content)
        assertEquals(0, capturedBudget!!.snapshot().concurrentToolsActive)
    }
}
