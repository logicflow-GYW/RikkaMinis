package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.agent.runtime.AgentRunBudgetCeilings
import com.rikkaminis.app.agent.runtime.ChildDispatchPolicy
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AgentToolParam
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import com.rikkaminis.app.service.DispatchIndex
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChildRunEngineTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun teardown() { Dispatchers.resetMain() }
    private fun provider() = ScriptedProvider("child", LLMModel("m", "m", "scripted"))
    private fun engine(h: FakeAgentLoopHost, observer: ChatAgentTraceObserver = observer()) = AgentLoopEngine(h, observer)
    private fun observer() = ChatAgentTraceObserver({ null }, { 0L }, { 0L }, { _, _ -> })
    private fun envelope(ms: Long = 100, concurrent: Int = 2) = BackgroundDispatch(
        "dispatch", isChild = true,
        childCeiling = ChildDispatchPolicy.ceiling.copy(deadlineMs = ms, maxConcurrentTools = concurrent),
    ) {}
    private fun tool(name: String) = AgentToolDefinition(name, "test tool",
        mapOf("path" to AgentToolParam("string", "path")), listOf("path"))
    private fun answer() = TurnScript(listOf(LLMStreamChunk.Text("done"), LLMStreamChunk.Finished("stop")))
    private fun calls(name: String, count: Int = 1) = TurnScript(buildList {
        repeat(count) { index ->
            val args = JSONObject().put("path", "/tmp/test-$index")
            add(LLMStreamChunk.ToolUseStart("t$index", name))
            add(LLMStreamChunk.ToolInputDelta("t$index", args.toString()))
            add(LLMStreamChunk.ToolCallComplete("t$index", name, args))
        }
        add(LLMStreamChunk.Finished("tool_calls"))
    })

    @Test fun childEnvelopeCapsReachTheRealEngineBudgetConstructor() = runTest(dispatcher) {
        val h = FakeAgentLoopHost()
        val o = observer()
        var captured: AgentExecutionBudget? = null
        h.streamAction = { captured = o.activeRunBudget }
        h.scripts.add(answer())
        withContext(envelope(600_000)) { engine(h, o).runAgentLoop(provider(), null) }
        val b = checkNotNull(captured)
        assertEquals(32, b.maxTurns)
        assertEquals(minOf(32, AgentRuntimeLimitsPrefs.maxProviderAttempts()), b.maxProviderAttempts)
        assertEquals(minOf(48, AgentRuntimeLimitsPrefs.maxToolCalls()), b.maxToolCalls)
        assertEquals(minOf(24, AgentRuntimeLimitsPrefs.maxShellCommands()), b.maxShellCommands)
        assertEquals(minOf(4, AgentRuntimeLimitsPrefs.maxCompactionCalls()), b.maxCompactionCalls)
        assertEquals(minOf(2, AgentRuntimeLimitsPrefs.maxConcurrentTools()), b.maxConcurrentTools)
        assertEquals(600_000L, b.deadlineMonotonicMs - b.startedAtMonotonicMs)
        assertNull(b.maxEstimatedTokens)
    }

    private fun restoredChild(status: String, profileOnly: Boolean = false): BackgroundDispatch {
        val json = JSONObject().put("dispatch_id", "restored-$status-$profileOnly")
            .put("session_id", "restored-child").put("status", status).put("updated_at", 1L)
            .put("user_message_id", "restored-user").put("run_id", "exact-pause")
        if (profileOnly) json.put("child_profile", true)
        else json.put("parent_session_id", "restored-parent") // legacy: no child_profile
        val receipt = DispatchIndex.restored(JSONArray().put(json).toString()).single()
        return checkNotNull(receipt.resumed("restored-child", "exact-pause", 2L))
            .resumedBackgroundDispatch(onEnterRun = {}) {}
    }

    @Test fun restoredLegacyAndProfileOnlyChildrenApplyEveryCapToTheRealEngineBudget() = runTest(dispatcher) {
        for (status in listOf("Paused", "Unknown")) for (profileOnly in listOf(false, true)) {
            val dispatch = restoredChild(status, profileOnly)
            val h = FakeAgentLoopHost()
            val o = observer()
            var captured: AgentExecutionBudget? = null
            h.streamAction = { captured = o.activeRunBudget }
            h.scripts.add(answer())
            withContext(dispatch) { engine(h, o).runAgentLoop(provider(), null) }
            assertTrue(dispatch.isChild)
            assertTrue(dispatch.hasChildCeiling)
            val b = checkNotNull(captured)
            assertEquals(minOf(32, AgentRuntimeLimitsPrefs.maxTurns()), b.maxTurns)
            assertEquals(minOf(32, AgentRuntimeLimitsPrefs.maxProviderAttempts()), b.maxProviderAttempts)
            assertEquals(minOf(48, AgentRuntimeLimitsPrefs.maxToolCalls()), b.maxToolCalls)
            assertEquals(minOf(24, AgentRuntimeLimitsPrefs.maxShellCommands()), b.maxShellCommands)
            assertEquals(minOf(4, AgentRuntimeLimitsPrefs.maxCompactionCalls()), b.maxCompactionCalls)
            assertEquals(minOf(2, AgentRuntimeLimitsPrefs.maxConcurrentTools()), b.maxConcurrentTools)
            assertEquals(600_000L, b.deadlineMonotonicMs - b.startedAtMonotonicMs)
            assertNull(b.maxEstimatedTokens)
        }
    }

    @Test fun restoredLegacyAndProfileOnlyChildrenInterruptSlowProviderAtTheirDeadline() = runTest(dispatcher) {
        for (status in listOf("Paused", "Unknown")) for (profileOnly in listOf(false, true)) {
            val h = FakeAgentLoopHost().apply { budgetClock = { testScheduler.currentTime } }
            var providerCancelled = false
            h.scripts.add(TurnScript(afterChunks = {
                try { delay(700_000) } finally { providerCancelled = true }
            }))
            val start = testScheduler.currentTime
            val result = withContext(restoredChild(status, profileOnly)) {
                engine(h).runAgentLoop(provider(), null)
            }
            assertTrue(result is AgentLoopRunResult.ContextPaused)
            assertTrue(providerCancelled)
            assertEquals(600_000L, testScheduler.currentTime - start)
            assertEquals("run_budget_deadline_reached", h.contextPauses.single().reason)
            assertEquals(1, h.streamRequests.size)
            assertTrue(h.autoRetryCalls.isEmpty())
            assertTrue(h.fallbackTriggers.isEmpty())
        }
    }

    @Test fun largerEnvelopeNeverRaisesUserGlobalLimits() = runTest(dispatcher) {
        val h = FakeAgentLoopHost()
        val o = observer()
        var captured: AgentExecutionBudget? = null
        h.streamAction = { captured = o.activeRunBudget }
        h.scripts.add(answer())
        val high = AgentRunBudgetCeilings.Ceiling(Long.MAX_VALUE, Int.MAX_VALUE,
            maxProviderAttempts = Int.MAX_VALUE, maxToolCalls = Int.MAX_VALUE,
            maxShellCommands = Int.MAX_VALUE, maxCompactionCalls = Int.MAX_VALUE,
            maxConcurrentTools = Int.MAX_VALUE)
        withContext(BackgroundDispatch("d", isChild = true, childCeiling = high) {}) {
            engine(h, o).runAgentLoop(provider(), null)
        }
        val b = checkNotNull(captured)
        assertEquals(AgentRuntimeLimitsPrefs.maxTurns(), b.maxTurns)
        assertEquals(AgentRuntimeLimitsPrefs.maxProviderAttempts(), b.maxProviderAttempts)
        assertEquals(AgentRuntimeLimitsPrefs.maxToolCalls(), b.maxToolCalls)
        assertEquals(AgentRuntimeLimitsPrefs.maxShellCommands(), b.maxShellCommands)
        assertEquals(AgentRuntimeLimitsPrefs.maxCompactionCalls(), b.maxCompactionCalls)
        assertEquals(AgentRuntimeLimitsPrefs.maxConcurrentTools(), b.maxConcurrentTools)
    }

    @Test fun slowProviderPausesAtDeadlineWithoutRetryFallbackOrCancellationTerminal() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply { budgetClock = { testScheduler.currentTime } }
        var streamCancelled = false
        h.scripts.add(TurnScript(afterChunks = {
            try { delay(10_000) } finally { streamCancelled = true }
        }))
        val result = withContext(envelope()) { engine(h).runAgentLoop(provider(), null) }
        assertTrue(result is AgentLoopRunResult.ContextPaused)
        assertEquals(100L, testScheduler.currentTime)
        assertTrue(streamCancelled)
        assertEquals("run_budget_deadline_reached", h.contextPauses.single().reason)
        assertEquals(1, h.streamRequests.size)
        assertTrue(h.autoRetryCalls.isEmpty())
        assertTrue(h.fallbackTriggers.isEmpty())
    }

    @Test fun timedOutProviderSavesProseAndDropsUndispatchedToolCallsBeforePause() = runTest(dispatcher) {
        val h = FakeAgentLoopHost(agentTools = listOf(tool("file_write")))
            .apply { budgetClock = { testScheduler.currentTime } }
        val partial = listOf(LLMStreamChunk.Text("partial answer")) + calls("file_write").chunks.dropLast(1)
        h.scripts.add(TurnScript(partial, afterChunks = { delay(10_000) }))
        val result = withContext(envelope()) { engine(h).runAgentLoop(provider(), null) }
        assertTrue(result is AgentLoopRunResult.ContextPaused)
        assertTrue(h.toolExecutions.isEmpty())
        assertEquals(listOf("text"), h.persistedTurns.single().partKinds)
        assertTrue(h.agentHistory.any { it.content == "partial answer" && it.dbMessageId != null })
        assertTrue(h.calls.indexOfFirst { it.startsWith("persistAssistantTurn#") } < h.calls.indexOf("pauseForContext"))
    }

    @Test fun slowWriteToolIsCancelledOnceAndPersistedAsUnknownBeforeBudgetPause() = runTest(dispatcher) {
        val h = FakeAgentLoopHost(agentTools = listOf(tool("file_write")))
            .apply { budgetClock = { testScheduler.currentTime } }
        h.scripts.add(calls("file_write"))
        var stopped = false
        h.executeToolAction = { try { delay(10_000) } finally { stopped = true } }
        val result = withContext(envelope()) { engine(h).runAgentLoop(provider(), null) }
        assertTrue(result is AgentLoopRunResult.ContextPaused)
        assertTrue(stopped)
        assertEquals(1, h.toolExecutions.size)
        assertEquals(1, h.streamRequests.size)
        val toolResult = h.agentHistory.flatMap { it.contentParts }.filterIsInstance<AgentContentPart.ToolResult>().single()
        assertTrue(toolResult.isError)
        assertTrue(toolResult.content.contains("unknown"))
        assertEquals("run_budget_deadline_reached", h.contextPauses.single().reason)
    }

    @Test fun userCancellationStillPropagatesAndDoesNotCreateADeadlinePause() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply { budgetClock = { testScheduler.currentTime } }
        h.scripts.add(TurnScript(afterChunks = { delay(10_000) }))
        var cancelled = false
        val job = launch(envelope()) {
            try { engine(h).runAgentLoop(provider(), null) }
            catch (stop: CancellationException) { cancelled = true; throw stop }
        }
        advanceTimeBy(50)
        job.cancelAndJoin()
        assertTrue(cancelled)
        assertTrue(h.contextPauses.isEmpty())
        assertEquals(1, h.streamRequests.size)
    }

    @Test fun safeReadBatchesRespectOneAndTwoToolCapsWithoutDroppingCalls() = runTest(dispatcher) {
        for (limit in listOf(1, 2)) {
            val h = FakeAgentLoopHost(agentTools = listOf(tool("file_read")))
                .apply { budgetClock = { testScheduler.currentTime } }
            var active = 0
            var maximum = 0
            h.executeToolAction = {
                active++
                maximum = maxOf(maximum, active)
                try { delay(10) } finally { active-- }
            }
            repeat(5) { h.toolResults.add(ToolExecutionResult("read", true)) }
            h.scripts.add(calls("file_read", 5))
            h.scripts.add(answer())
            val result = withContext(envelope(500, limit)) { engine(h).runAgentLoop(provider(), null) }
            assertEquals(AgentLoopRunResult.Completed, result)
            assertEquals(limit, maximum)
            assertEquals(0, active)
            assertEquals(5, h.toolExecutions.size)
            assertEquals(2, h.streamRequests.size)
        }
    }
}
