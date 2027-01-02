package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AnthropicReplay
import com.rikkaminis.app.data.model.AnthropicReplayCodec
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.guard.ToolLoopScope
import com.rikkaminis.app.tools.AgentTraceRecorder
import com.rikkaminis.app.tools.FileReadTool
import com.rikkaminis.app.tools.FileEditTool
import com.rikkaminis.app.provider.LLMProvider
import com.rikkaminis.app.sandbox.offload.TranscriptCommitHandle
import com.rikkaminis.app.tools.ToolExecutionResult
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Exercises actual Engine admission and the JSON delivered at its leaf boundary. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentLoopToolDecodeTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private data class Call(val id: String, val name: String, val args: JSONObject)
    private data class Received(val id: String, val name: String, val args: JSONObject)
    private data class Run(
        val fake: FakeAgentLoopHost,
        val received: List<Received>,
        val snapshots: List<List<AssistantBlock>>,
        val events: List<JSONObject>,
        val sentTools: List<List<AgentToolDefinition>>,
    )

    private fun read(id: String, offset: Any) = Call(id, "file_read", JSONObject().apply {
        put("path", "/var/minis/workspace/decode-fixture.txt")
        put("offset", offset)
    })

    private fun replay(call: Call): AnthropicReplay = AnthropicReplayCodec.complete(
        AnthropicReplay.Source.fromActualRequest(
            "https://api.anthropic.com/v1/messages", "claude-haiku-4-5", "decode-fixture",
        )!!,
        Json.parseToJsonElement(
            """[{"type":"tool_use","id":"${call.id}","name":"${call.name}","input":${call.args}}]""",
        ) as JsonArray,
    ).also { assertEquals(AnthropicReplay.State.COMPLETE, it.state) }

    private suspend fun exercise(
        calls: List<Call>,
        capsule: AnthropicReplay? = null,
        tools: List<AgentToolDefinition> = listOf(FileReadTool.definition()),
        toolsAfterStreamStarts: List<AgentToolDefinition>? = null,
    ): Run {
        val fake = FakeAgentLoopHost(agentTools = tools)
        fake.scripts.add(TurnScript(buildList {
            add(LLMStreamChunk.Started)
            calls.forEach { call ->
                add(LLMStreamChunk.ToolUseStart(call.id, call.name))
                add(LLMStreamChunk.ToolInputDelta(call.id, call.args.toString()))
                add(LLMStreamChunk.ToolCallComplete(call.id, call.name, call.args))
            }
            add(LLMStreamChunk.Finished("tool_use", anthropicReplay = capsule))
        }))
        fake.scripts.add(TurnScript(listOf(
            LLMStreamChunk.Started,
            LLMStreamChunk.Text("Done."),
            LLMStreamChunk.Finished("end_turn"),
        )))
        val received = mutableListOf<Received>()
        val snapshots = mutableListOf<List<AssistantBlock>>()
        val sentTools = mutableListOf<List<AgentToolDefinition>>()
        var currentTools = tools
        val sessionId = "t3-decode-${UUID.randomUUID()}"
        val host = object : AgentLoopHost by fake {
            override val activeSessionId: String = sessionId
            override val agentTools: List<AgentToolDefinition> get() = currentTools

            override fun streamChatTurnOffloaded(
                provider: LLMProvider, messages: List<LLMMessage>, systemPrompt: String?,
                maxTokens: Int, temperature: Double?, imageParts: List<LLMMessage.ImagePart>,
                tools: List<AgentToolDefinition>, thinkingLevel: ThinkingLevel,
                turnId: String?, transcriptCommit: TranscriptCommitHandle?,
            ): Flow<LLMStreamChunk> {
                sentTools.add(tools.toList())
                return fake.streamChatTurnOffloaded(
                    provider, messages, systemPrompt, maxTokens, temperature, imageParts,
                    tools, thinkingLevel, turnId, transcriptCommit,
                ).onStart {
                    toolsAfterStreamStarts?.let { currentTools = it }
                }
            }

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
                received.add(Received(toolId, name, JSONObject(argsJson)))
                return ToolExecutionResult("result-$toolId", true)
            }
        }
        val traceDir = Files.createTempDirectory("t3-decode-trace").toFile()
        val observer = ChatAgentTraceObserver(
            traceDirResolver = { traceDir },
            wallClockMs = { 0L }, monotonicClockMs = { 0L }, warn = { _, _ -> },
        )
        try {
            // Awaiting the real Engine crosses its actual transcript IO boundary;
            // runCurrent alone would not establish completion of that work.
            AgentLoopEngine(host, observer).runAgentLoop(
                ScriptedProvider(model = LLMModel("claude-haiku-4-5", "fixture", "Anthropic")), null,
            )
            val events = traceDir.listFiles().orEmpty().filter { it.extension == "jsonl" }
                .flatMap { file -> file.readLines().filter(String::isNotBlank).map(::JSONObject) }
            return Run(fake, received.toList(), snapshots.toList(), events, sentTools.toList())
        } finally {
            ToolLoopScope.onUserTurn(sessionId)
            traceDir.deleteRecursively()
        }
    }

    private fun Run.results() = fake.agentHistory.flatMap { it.contentParts }
        .filterIsInstance<AgentContentPart.ToolResult>()

    private fun Run.uses() = fake.agentHistory.flatMap { it.contentParts }
        .filterIsInstance<AgentContentPart.ToolUse>()

    private fun Run.assertNoDispatch(id: String) {
        assertTrue("invalid input must not reach a leaf", received.isEmpty())
        assertTrue(snapshots.none { blocks ->
            blocks.any { it.id == id && it.toolStatus == ToolBlockStatus.RUNNING }
        })
        assertTrue("invalid input must not acquire a tool slot", events.none {
            it.optString("type") == AgentTraceRecorder.TYPE_RESOURCE_ACQUIRE &&
                it.optString("resource_type") == AgentTraceRecorder.RESOURCE_TOOL_SLOT
        })
        assertTrue(results().single { it.id == id }.isError)
    }

    @Test fun `invalid offset never reaches a leaf running state or tool lease`() = runTest(dispatcher) {
        val run = exercise(listOf(read("bad-offset", "oops")))

        assertTrue("an invalid scalar must be refused before dispatch", run.received.isEmpty())
        assertTrue(run.snapshots.none { blocks ->
            blocks.any { it.id == "bad-offset" && it.toolStatus == ToolBlockStatus.RUNNING }
        })
        assertTrue("invalid input must not acquire a tool slot", run.events.none {
            it.optString("type") == AgentTraceRecorder.TYPE_RESOURCE_ACQUIRE &&
                it.optString("resource_type") == AgentTraceRecorder.RESOURCE_TOOL_SLOT
        })
        val result = run.results().single { it.id == "bad-offset" }
        assertTrue(result.isError)
        assertTrue(result.content.contains("offset"))
    }

    @Test fun `integer string is normalized at dispatch without mutating provider input`() = runTest(dispatcher) {
        val call = read("string-offset", "30")
        val before = call.args.toString()
        val run = exercise(listOf(call))

        assertEquals(1, run.received.size)
        assertEquals("the leaf must receive an Int rather than optInt coercion input", 30,
            run.received.single().args.get("offset"))
        assertEquals("the model supplied JSONObject is an immutable source", before, call.args.toString())
        assertEquals("30", call.args.get("offset"))
        assertEquals("the historical ToolUse retains the original provider spelling", "30",
            run.uses().single { it.id == call.id }.input.get("offset"))
        assertFalse(run.results().single().isError)
    }

    @Test fun `normalization deduplicates equivalent calls while preserving both result ids`() = runTest(dispatcher) {
        for ((index, offsets) in listOf(listOf<Any>(30, "30"), listOf<Any>("30", 30)).withIndex()) {
            val first = read("first-$index", offsets[0])
            val second = read("second-$index", offsets[1])
            val run = exercise(listOf(first, second))

            assertEquals("numeric and string spellings identify one action", listOf(first.id), run.received.map { it.id })
            assertEquals(30, run.received.single().args.get("offset"))
            val results = run.results()
            assertEquals(2, results.size)
            assertEquals(setOf(first.id, second.id), results.map { it.id }.toSet())
            val skipped = results.single { it.id == second.id }
            assertFalse("existing neutral dedupe result remains neutral", skipped.isError)
            assertTrue(skipped.content.contains("Deduplicated"))
            assertTrue(run.snapshots.none { blocks ->
                blocks.any { it.id == second.id && it.toolStatus == ToolBlockStatus.RUNNING }
            })
        }
    }

    @Test fun `scalar normalization invalidates native replay of the original input`() = runTest(dispatcher) {
        val call = read("normalized-replay", "30")
        val capsule = replay(call)
        val run = exercise(listOf(call), capsule)

        assertEquals(1, run.received.size)
        assertTrue("a changed executed payload cannot retain the native capsule",
            run.fake.updatedReplays.all { it.second == null })
        assertTrue(run.fake.agentHistory.all { it.anthropicReplay == null })
        assertTrue(run.fake.streamMessageSnapshots.flatten().all { it.anthropicReplay == null })
        assertEquals("30", call.args.get("offset"))
    }

    @Test fun `already typed integer keeps unchanged native replay as a control`() = runTest(dispatcher) {
        val call = read("unchanged-replay", 30)
        val capsule = replay(call)
        val run = exercise(listOf(call), capsule)

        assertEquals(1, run.received.size)
        assertEquals(30, run.received.single().args.get("offset"))
        assertNull(run.fake.persistedReplays.first().second)
        assertSame(capsule, run.fake.updatedReplays.single().second)
        assertTrue(run.fake.streamMessageSnapshots[1].any { it.anthropicReplay === capsule })
    }

    @Test fun `canonical request remains strict after live tools switch to a custom definition`() = runTest(dispatcher) {
        val canonical = FileReadTool.definition()
        // Only the description differs: a name or parameter-only match is insufficient.
        val custom = canonical.copy(description = canonical.description + " Custom definition.")
        val call = read("canonical-before-switch", "oops")
        val run = exercise(listOf(call), tools = listOf(canonical), toolsAfterStreamStarts = listOf(custom))

        assertEquals(listOf(canonical), run.sentTools.first())
        run.assertNoDispatch(call.id)
        assertTrue(run.results().single().content.contains("offset"))
    }

    @Test fun `custom request keeps legacy scalar behavior after live tools switch to canonical`() = runTest(dispatcher) {
        val canonical = FileReadTool.definition()
        val custom = canonical.copy(description = canonical.description + " Custom definition.")
        val call = read("custom-before-switch", "oops")
        val run = exercise(listOf(call), tools = listOf(custom), toolsAfterStreamStarts = listOf(canonical))

        assertEquals(listOf(custom), run.sentTools.first())
        assertEquals(listOf(call.id), run.received.map { it.id })
        assertEquals("unfrozen custom scalar behavior is preserved", "oops",
            run.received.single().args.get("offset"))
        assertFalse(run.results().single().isError)
    }

    @Test fun `illegal boolean is rejected before running or acquiring a lease`() = runTest(dispatcher) {
        val call = Call("invalid-boolean", "file_edit", JSONObject().apply {
            put("path", "/var/minis/workspace/decode-fixture.txt")
            put("old_string", "old")
            put("new_string", "new")
            put("replace_all", 0)
        })
        val run = exercise(listOf(call), tools = listOf(FileEditTool.definition()))

        run.assertNoDispatch(call.id)
        assertTrue(run.results().single().content.contains("replace_all"))
        assertEquals(0, call.args.get("replace_all"))
    }

    @Test fun `case insensitive boolean is normalized without rewriting its historical source`() = runTest(dispatcher) {
        val call = Call("uppercase-boolean", "file_edit", JSONObject().apply {
            put("path", "/var/minis/workspace/decode-fixture.txt")
            put("old_string", "old")
            put("new_string", "new")
            put("replace_all", "TRUE")
        })
        val run = exercise(listOf(call), replay(call), tools = listOf(FileEditTool.definition()))

        assertEquals(true, run.received.single().args.get("replace_all"))
        assertEquals("TRUE", call.args.get("replace_all"))
        assertEquals("TRUE", run.uses().single { it.id == call.id }.input.get("replace_all"))
        assertFalse(run.results().single().isError)
        assertTrue(run.fake.updatedReplays.all { it.second == null })
        assertTrue(run.fake.agentHistory.all { it.anthropicReplay == null })
        assertTrue(run.fake.streamMessageSnapshots.flatten().all { it.anthropicReplay == null })
    }

    @Test fun `fuzzy required scalar repair preserves source and invalidates native replay`() = runTest(dispatcher) {
        val call = Call("fuzzy-required", "file_read", JSONObject().apply {
            put("pth", 30)
            put("offset", 1)
        })
        val before = call.args.toString()
        val run = exercise(listOf(call), replay(call))

        assertEquals("30", run.received.single().args.get("path"))
        assertFalse(run.received.single().args.has("pth"))
        assertEquals(before, call.args.toString())
        val original = run.uses().single { it.id == call.id }.input
        assertEquals(30, original.get("pth"))
        assertFalse(original.has("path"))
        assertFalse(run.results().single().isError)
        assertTrue(run.fake.updatedReplays.all { it.second == null })
        assertTrue(run.fake.agentHistory.all { it.anthropicReplay == null })
        assertTrue(run.fake.streamMessageSnapshots.flatten().all { it.anthropicReplay == null })
    }

}
