package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentRunBudgetCeilings
import com.rikkaminis.app.conversation.ContextEstimator
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AgentToolParam
import com.rikkaminis.app.data.model.LLMError
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.LLMUsage
import com.rikkaminis.app.data.model.ModelEntry
import com.rikkaminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.CancellationException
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
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Behavior baseline for [AgentLoopEngine.runAgentLoop] driven through a full
 * [AgentLoopHost] fake — the first tests in this repo that execute the real loop
 * body on the JVM.
 *
 * Contract: assertions describe required behavior (what the loop must do), never
 * "whatever the code currently does". Two families are load-bearing history:
 *  - turn-tail persistence (a turn must be persisted exactly once, with the parts
 *    of that turn only — F-T01-01 / turnStartBlockIndex slicing);
 *  - abort paths (cancellation, empty turn) must not persist a half turn.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentLoopBaselineScenariosTest {

    /** Shared with runTest so Main and the test body agree on one scheduler
     *  (coroutines-test raises on mismatched schedulers). */
    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    // ── builders ──

    private fun engine(host: FakeAgentLoopHost): AgentLoopEngine = AgentLoopEngine(
        host,
        ChatAgentTraceObserver(
            traceDirResolver = { _ -> null },
            wallClockMs = { 0L },
            monotonicClockMs = { 0L },
            warn = { _, _ -> },
        ),
    )

    private fun model(id: String) = LLMModel(id = id, displayName = id, provider = "scripted")

    private fun provider(name: String = "p-main", modelId: String = "m-main"): ScriptedProvider =
        ScriptedProvider(name = name, model = model(modelId))

    private fun usage(input: Int = 100, output: Int = 10) =
        LLMStreamChunk.Usage(LLMUsage(inputTokens = input, outputTokens = output))

    private fun toolDef(name: String) = AgentToolDefinition(
        name = name,
        description = "harness tool $name",
        parameters = mapOf("cmd" to AgentToolParam(type = "string", description = "command")),
        required = listOf("cmd"),
    )

    private fun host(vararg tools: AgentToolDefinition) = FakeAgentLoopHost(agentTools = tools.toList())

    /**
     * Mirrors the production stream wrapper (callbackFlow): a model error reaches
     * the collector as a CancellationException whose cause is the LLMError, while
     * a genuine user stop is a CancellationException with no cause. The loop
     * distinguishes the two by `cause == null`.
     */
    private fun llmFailure(error: LLMError): CancellationException =
        CancellationException(error.message ?: "llm error").apply { initCause(error) }

    // ── t01: single turn text ──

    @Test
    fun t01_singleTurnText_streamsAndPersistsOnce() = runTest(mainDispatcher) {
        val h = host()
        val p = provider()
        h.scripts.add(
            TurnScript(
                listOf(
                    LLMStreamChunk.Started,
                    usage(),
                    LLMStreamChunk.Text("Hello"),
                    LLMStreamChunk.Text(" world"),
                    LLMStreamChunk.Finished("stop"),
                )
            )
        )

        engine(h).runAgentLoop(p, systemPrompt = null)

        assertEquals("exactly one provider attempt", 1, h.streamRequests.size)
        assertEquals("streamed text is complete", "Hello world", h.finalAssistantText)
        assertEquals("turn persisted exactly once", 1, h.persistedTurns.size)
        assertEquals("persisted parts = the turn text", listOf("text"), h.persistedTurns[0].partKinds)
        assertTrue("no inline error on a clean run", h.inlineErrors.isEmpty())
        assertFalse(
            "clean run must not hit a budget finalizer",
            h.contextPauses.isNotEmpty(),
        )
        assertTrue(
            "assistant text lands in history",
            h.agentHistory.any { it.role == LLMMessage.Role.ASSISTANT && it.content == "Hello world" },
        )
    }

    // ── t02: one tool round, then the follow-up answer ──

    @Test
    fun t02_toolRound_executesOnceThenAnswers() = runTest(mainDispatcher) {
        val h = host(toolDef("shell"))
        val p = provider()
        val args = JSONObject("{\"cmd\":\"ls\"}")
        h.scripts.add(
            TurnScript(
                listOf(
                    LLMStreamChunk.Started,
                    usage(),
                    LLMStreamChunk.ToolUseStart("t1", "shell"),
                    LLMStreamChunk.ToolInputDelta("t1", "{\"cmd\":\"ls\"}"),
                    LLMStreamChunk.ToolCallComplete("t1", "shell", args),
                    LLMStreamChunk.Finished("tool_calls"),
                )
            )
        )
        h.scripts.add(
            TurnScript(listOf(LLMStreamChunk.Started, usage(), LLMStreamChunk.Text("done"), LLMStreamChunk.Finished("stop")))
        )
        h.toolResults.add(ToolExecutionResult(output = "files listed", success = true, toolTitle = "Shell"))

        engine(h).runAgentLoop(p, systemPrompt = null)

        assertEquals("two provider attempts (tool round + answer)", 2, h.streamRequests.size)
        assertEquals("tool executed exactly once", 1, h.toolExecutions.size)
        assertEquals("shell", h.toolExecutions[0].name)
        assertTrue("tool result handed back to the model", h.persistedToolResults.isNotEmpty())
        assertEquals("both turns persisted", 2, h.persistedTurns.size)
        assertEquals("final answer text", "done", h.finalAssistantText)
        assertTrue("no inline error", h.inlineErrors.isEmpty())
    }

    // ── t03: empty turn must recover without persisting the empty shell ──

    @Test
    fun t03_emptyTurn_recoversWithoutPersistingEmptyShell() = runTest(mainDispatcher) {
        val h = host()
        val p = provider()
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.Started, usage(), LLMStreamChunk.Finished(null))))
        h.scripts.add(
            TurnScript(listOf(LLMStreamChunk.Started, usage(), LLMStreamChunk.Text("recovered"), LLMStreamChunk.Finished("stop")))
        )

        engine(h).runAgentLoop(p, systemPrompt = null)

        assertEquals("empty turn retried on the same provider", 2, h.streamRequests.size)
        assertEquals("only the recovered turn is persisted", 1, h.persistedTurns.size)
        assertEquals(listOf("text"), h.persistedTurns[0].partKinds)
        assertEquals("recovered", h.finalAssistantText)
    }

    // ── t04: transient network error → auto retry on the same provider ──

    @Test
    fun t04_networkError_retriesSameProvider() = runTest(mainDispatcher) {
        val h = host()
        val p = provider()
        h.scripts.add(TurnScript(throwBefore = llmFailure(LLMError.NetworkError(RuntimeException("reset")))))
        h.scripts.add(
            TurnScript(listOf(LLMStreamChunk.Started, usage(), LLMStreamChunk.Text("after retry"), LLMStreamChunk.Finished("stop")))
        )

        engine(h).runAgentLoop(p, systemPrompt = null)

        assertEquals("retried exactly once", 2, h.streamRequests.size)
        assertTrue("retry surfaced to the UI", h.autoRetryCalls.isNotEmpty())
        assertEquals("after retry", h.finalAssistantText)
        assertEquals("only the successful turn persisted", 1, h.persistedTurns.size)
        assertTrue("no fallback trigger for a retryable error", h.fallbackTriggers.isEmpty())
    }

    // ── t05: rate limit → fallback to the next group member ──

    @Test
    fun t05_rateLimited_fallsBackToNextProvider() = runTest(mainDispatcher) {
        val h = host()
        val primary = provider("p-primary", "m-primary")
        val secondary = provider("p-secondary", "m-secondary")
        h.configEntries = listOf(
            ModelEntry(providerInstanceId = "inst-secondary", baseModel = model("m-secondary")),
        )
        h.scripts.add(TurnScript(throwBefore = llmFailure(LLMError.RateLimited())))
        h.scripts.add(
            TurnScript(listOf(LLMStreamChunk.Started, usage(), LLMStreamChunk.Text("from secondary"), LLMStreamChunk.Finished("stop")))
        )

        engine(h).runAgentLoop(
            primary,
            systemPrompt = null,
            fallbackProviders = listOf(FallbackCandidate(secondary, "entry-secondary")),
        )

        assertEquals("two attempts across providers", 2, h.streamRequests.size)
        assertEquals("p-primary", h.streamRequests[0].providerName)
        assertEquals("p-secondary", h.streamRequests[1].providerName)
        assertTrue("fallback counter bumped", h.fallbackTriggers.isNotEmpty())
        assertTrue("provider switched in UI state", h.providerSwitches.contains("p-secondary"))
        assertEquals("from secondary", h.finalAssistantText)
        assertEquals("one persisted turn", 1, h.persistedTurns.size)
    }

    // ── t06: unknown tool is rejected before execution ──

    @Test
    fun t06_unknownTool_neverExecuted() = runTest(mainDispatcher) {
        val h = host(toolDef("shell"))
        val p = provider()
        h.scripts.add(
            TurnScript(
                listOf(
                    LLMStreamChunk.Started,
                    usage(),
                    LLMStreamChunk.ToolCallComplete("t1", "no_such_tool", JSONObject("{}")),
                    LLMStreamChunk.Finished("tool_calls"),
                )
            )
        )
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.Started, usage(), LLMStreamChunk.Text("ok"), LLMStreamChunk.Finished("stop"))))

        engine(h).runAgentLoop(p, systemPrompt = null)

        assertTrue("unknown tool must not reach the executor", h.toolExecutions.isEmpty())
        assertEquals("loop still completes", 2, h.streamRequests.size)
        assertEquals("ok", h.finalAssistantText)
    }

    // ── t07: real cancellation propagates and persists nothing ──

    @Test
    fun t07_cancellation_propagatesAndPersistsNothing() = runTest(mainDispatcher) {
        val h = host()
        val p = provider()
        h.scripts.add(
            TurnScript(
                chunks = listOf(LLMStreamChunk.Started, LLMStreamChunk.Text("half a sentence")),
                throwAfter = CancellationException("user stopped"),
            )
        )

        try {
            engine(h).runAgentLoop(p, systemPrompt = null)
            fail("cancellation must propagate out of runAgentLoop")
        } catch (e: CancellationException) {
            // expected: user stop is not a model error
        }

        assertTrue("half a turn must not be persisted", h.persistedTurns.isEmpty())
        assertFalse(
            "cancellation is not a budget stop",
            h.contextPauses.isNotEmpty(),
        )
    }

    // ── t08: two tool rounds — persistence slices stay per-turn ──

    @Test
    fun t08_twoToolRounds_persistSlicesArePerTurn() = runTest(mainDispatcher) {
        val h = host(toolDef("shell"))
        val p = provider()
        h.scripts.add(
            TurnScript(
                listOf(
                    LLMStreamChunk.Started,
                    usage(),
                    LLMStreamChunk.ToolUseStart("t1", "shell"),
                    LLMStreamChunk.ToolInputDelta("t1", "{\"cmd\":\"ls\"}"),
                    LLMStreamChunk.ToolCallComplete("t1", "shell", JSONObject("{\"cmd\":\"ls\"}")),
                    LLMStreamChunk.Finished("tool_calls"),
                )
            )
        )
        h.scripts.add(
            TurnScript(
                listOf(
                    LLMStreamChunk.Started,
                    usage(),
                    LLMStreamChunk.ToolUseStart("t2", "shell"),
                    LLMStreamChunk.ToolInputDelta("t2", "{\"cmd\":\"pwd\"}"),
                    LLMStreamChunk.ToolCallComplete("t2", "shell", JSONObject("{\"cmd\":\"pwd\"}")),
                    LLMStreamChunk.Finished("tool_calls"),
                )
            )
        )
        h.scripts.add(
            TurnScript(listOf(LLMStreamChunk.Started, usage(), LLMStreamChunk.Text("all done"), LLMStreamChunk.Finished("stop")))
        )
        h.toolResults.add(ToolExecutionResult(output = "ls out", success = true, toolTitle = "Shell"))
        h.toolResults.add(ToolExecutionResult(output = "pwd out", success = true, toolTitle = "Shell"))

        engine(h).runAgentLoop(p, systemPrompt = null)

        assertEquals("three attempts", 3, h.streamRequests.size)
        assertEquals("both tool calls executed", 2, h.toolExecutions.size)
        assertEquals("every turn persisted", 3, h.persistedTurns.size)
        assertTrue(
            "each persisted turn carries at least one part",
            h.persistedTurns.all { it.partKinds.isNotEmpty() },
        )
        assertTrue(
            "tool calls are persisted as tool_use parts",
            h.persistedTurns.any { turn -> turn.partKinds.any { it.startsWith("tool_use:shell") } },
        )
        assertTrue(
            "slice start never exceeds the block list it slices",
            h.buildTurnPartsCalls.all { (start, size) -> start <= size },
        )
        assertEquals("all done", h.finalAssistantText)
    }

    // ── t09 / t10: 压缩触发 ────────────────────────────────────────────────────

    /** Every recovery action must use the new request projection rather than
     * a numeric return left over from the previous request/offload estimate. A
     * real fold that makes the request fit preserves its anchor by skipping
     * trim; the control arm below keeps the same projection oversized. */
    @Test
    fun t09_autoCompactFolded_remeasuresAfterOffloadAndSkipsUnneededTrim() = runTest(mainDispatcher) {
        val h = host()
        val p = provider()
        h.contextWindow = 16_000
        h.agentHistory.clear()
        h.agentHistory.add(LLMMessage(LLMMessage.Role.USER, "中".repeat(30_000)))
        val offloaded = LLMMessage(LLMMessage.Role.USER, "中".repeat(20_000))
        h.offloadAction = { h.agentHistory.clear(); h.agentHistory.add(offloaded) }
        h.offloadResultTokens = 117_470 // deliberately stale: never an admission verdict
        h.autoCompactVerdict = true
        h.compactAction = {
            h.agentHistory.clear()
            h.agentHistory.add(LLMMessage(LLMMessage.Role.USER, "compacted-current"))
        }
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.Started, usage(),
            LLMStreamChunk.Text("folded"), LLMStreamChunk.Finished("stop"))))

        assertEquals(AgentLoopRunResult.Completed, engine(h).runAgentLoop(p, systemPrompt = null))

        assertEquals("one actual dispatch after recovery", 1, h.streamRequests.size)
        assertEquals(1, h.offloadCalls.size)
        assertEquals(1, h.compactCalls.size)
        assertEquals("compact receives the actual post-offload projection",
            ContextEstimator.estimateRequestTokens(listOf(offloaded), null, h.agentTools).toInt(),
            h.compactCalls.single().second)
        assertTrue("the now-fitting summary must not lose its anchor to trim", h.trimCalls.isEmpty())
        assertEquals("the checked compacted projection is the one sent", "compacted-current",
            h.streamMessageSnapshots.single().single().content)
        assertEquals("folded", h.finalAssistantText)
    }

    /** A declined compact does not authorize sending the still-oversized
     * projection. The real trim action must run once and the engine must
     * rebuild the outgoing history from its result. */
    @Test
    fun t10_compactDeclined_trimsOnlyTheStillOversizedProjection() = runTest(mainDispatcher) {
        val h = host()
        val p = provider()
        h.contextWindow = 16_000
        h.agentHistory.clear()
        h.agentHistory.add(LLMMessage(LLMMessage.Role.USER, "中".repeat(30_000)))
        val offloaded = LLMMessage(LLMMessage.Role.USER, "中".repeat(20_000))
        h.offloadAction = { h.agentHistory.clear(); h.agentHistory.add(offloaded) }
        h.offloadResultTokens = 1 // a misleading numeric success cannot bypass final capacity
        h.autoCompactVerdict = false
        h.trimAction = {
            h.agentHistory.clear()
            h.agentHistory.add(LLMMessage(LLMMessage.Role.USER, "trimmed-current"))
        }
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.Started, usage(),
            LLMStreamChunk.Text("trimmed"), LLMStreamChunk.Finished("stop"))))

        assertEquals(AgentLoopRunResult.Completed, engine(h).runAgentLoop(p, systemPrompt = null))

        val pressure = ContextEstimator.estimateRequestTokens(listOf(offloaded), null, h.agentTools).toInt()
        assertTrue("the control projection really requires recovery", pressure > h.contextWindow)
        assertEquals("compact was asked once and declined", 1, h.compactCalls.size)
        assertEquals("still over capacity means one final trim", 1, h.trimCalls.size)
        assertEquals(pressure, h.compactCalls.single().second)
        assertEquals(pressure, h.trimCalls.single().second)
        assertEquals(1, h.streamRequests.size)
        assertEquals("trimmed-current", h.streamMessageSnapshots.single().single().content)
        assertEquals("trimmed", h.finalAssistantText)
    }

    // ── t11: turn 上限 ─────────────────────────────────────────────────────────

    /**
     * The run's turn ceiling (user runtime limits clamped by the session's
     * [AgentRunBudgetCeilings] entry) bounds the turn loop. Note the shape that
     * makes this the ONLY live turn-limit path: `consumeTurn` checks
     * `turnsUsed >= maxTurns` before incrementing, and the loop range is the
     * same number, so the in-loop turn_limit break is unreachable by
     * construction — the range exhausts first and the run finalizes as a
     * resumable pause. Queued input must not replace the interrupted turn.
     */
    @Test
    fun t11_turnCeiling_savesProgressAndFreezesQueue() = runTest(mainDispatcher) {
        val h = host(toolDef("shell"))
        val p = provider()
        AgentRunBudgetCeilings.register(
            h.activeSessionId,
            AgentRunBudgetCeilings.Ceiling(
                deadlineMs = 10L * 60 * 1000,
                maxTurns = 2,
                maxEstimatedTokens = Long.MAX_VALUE,
            ),
        )
        try {
            // Three tool rounds queued; the ceiling is 2, so the third must never fire.
            for (i in 0 until 3) {
                h.scripts.add(
                    TurnScript(
                        listOf(
                            LLMStreamChunk.Started,
                            usage(),
                            LLMStreamChunk.ToolUseStart("t$i", "shell"),
                            LLMStreamChunk.ToolInputDelta("t$i", "{\"cmd\":\"round-$i\"}"),
                            LLMStreamChunk.ToolCallComplete("t$i", "shell", JSONObject("{\"cmd\":\"round-$i\"}")),
                            LLMStreamChunk.Finished("tool_calls"),
                        )
                    )
                )
            }
            h.toolResults.add(ToolExecutionResult(output = "out 0", success = true, toolTitle = "Shell"))
            h.toolResults.add(ToolExecutionResult(output = "out 1", success = true, toolTitle = "Shell"))

            h.beforeExecuteTool = { if (h.toolExecutions.size == 2) h.promptQueueDepth = 1 }
            h.pendingProviderWindow = p.contextWindowScope() to 16_384
            val result = engine(h).runAgentLoop(p, systemPrompt = null)

            assertEquals("loop stopped AT the ceiling — no request past it", 2, h.streamRequests.size)
            assertEquals("both in-ceiling tool rounds executed", 2, h.toolExecutions.size)
            assertEquals("work already done before the stop is kept", 2, h.persistedTurns.size)
            val pause = h.contextPauses.single()
            assertEquals(AgentLoopRunResult.ContextPaused(pause), result)
            assertEquals("run_budget_turn_limit", pause.reason)
            assertEquals(p.contextWindowScope(), pause.providerScope)
            assertEquals(p.model.id, pause.modelId)
            assertEquals(16_384, pause.providerWindowTokens)
            assertEquals(16_384, pause.windowTokens)
            assertTrue(pause.logicalRoundId.isNotBlank())
            assertTrue(h.modelDispatches.none { it.roundId == pause.logicalRoundId })
            assertEquals(h.modelDispatches.last().runId, pause.runId)
            assertTrue(h.calls.indexOfLast { it == "persistToolResultMessage" } < h.calls.indexOf("pauseForContext"))
            assertEquals(2, h.persistedToolResults.size)
            assertFalse("never consume queued input on the final turn", "injectQueuedPromptsAsNewTurn" in h.calls)
            assertTrue("a turn ceiling must not surface an inline error (it is resumable)", h.inlineErrors.isEmpty())
        } finally {
            AgentRunBudgetCeilings.clear(h.activeSessionId)
        }
    }

    // ── t12: 预算停止（deadline 门）─────────────────────────────────────────────

    /**
     * Deadline already reached at turn entry: the run must stop BEFORE the first
     * provider request and persist the pause without touching an older answer.
     */
    @Test
    fun t12_deadlineReached_stopsBeforeFirstRequestAndFinalizesExplicitly() = runTest(mainDispatcher) {
        val h = host()
        val p = provider()
        h.scripts.add(
            TurnScript(
                listOf(
                    LLMStreamChunk.Started,
                    usage(),
                    LLMStreamChunk.Text("never sent"),
                    LLMStreamChunk.Finished("stop"),
                )
            )
        )
        AgentRunBudgetCeilings.register(
            h.activeSessionId,
            AgentRunBudgetCeilings.Ceiling(
                deadlineMs = 0L,
                maxTurns = 8,
                maxEstimatedTokens = Long.MAX_VALUE,
            ),
        )
        try {
            val result = engine(h).runAgentLoop(p, systemPrompt = null)
            assertEquals(AgentLoopRunResult.ContextPaused(h.contextPauses.single()), result)
        } finally {
            AgentRunBudgetCeilings.clear(h.activeSessionId)
        }

        assertEquals("the deadline gate fires before the first request", 0, h.streamRequests.size)
        assertEquals("run_budget_deadline_reached", h.contextPauses.single().reason)
        assertTrue(h.calls.none { it.startsWith("addAssistantPlaceholder") || it.startsWith("updateAssistantMessage") })
        assertTrue(h.modelDispatches.isEmpty())
        assertTrue(h.persistedTurns.isEmpty())
        assertTrue(h.inlineErrors.isEmpty())
    }

    @Test
    fun deadlineDuringPreparation_isNotAProviderAttemptLimit() = runTest(mainDispatcher) {
        val h = host()
        h.modelProjection = { messages -> h.budgetNowMs = 5_000L; messages }
        AgentRunBudgetCeilings.register(h.activeSessionId, AgentRunBudgetCeilings.Ceiling(5_000L, 8, Long.MAX_VALUE))
        try {
            val result = engine(h).runAgentLoop(provider(), systemPrompt = null)
            assertEquals(5_000L, h.budgetNowMs)
            assertEquals(AgentLoopRunResult.ContextPaused(h.contextPauses.single()), result)
            assertEquals("run_budget_deadline_reached", h.contextPauses.single().reason)
            assertTrue(h.modelDispatches.isEmpty())
            assertTrue(h.streamRequests.isEmpty())
        } finally {
            AgentRunBudgetCeilings.clear(h.activeSessionId)
        }
    }

    @Test
    fun aFailedPauseWriteDoesNotClaimProgressIsSaved() = runTest(mainDispatcher) {
        val h = host()
        h.pauseFailure = IllegalStateException("pause storage unavailable")
        AgentRunBudgetCeilings.register(h.activeSessionId, AgentRunBudgetCeilings.Ceiling(0L, 8, Long.MAX_VALUE))
        try {
            val failure = runCatching { engine(h).runAgentLoop(provider(), systemPrompt = null) }.exceptionOrNull()
            assertTrue(failure === h.pauseFailure)
            assertTrue(h.contextPauses.isEmpty())
        } finally {
            AgentRunBudgetCeilings.clear(h.activeSessionId)
        }
    }

    // ── t13: 真实取消落在工具执行中 ─────────────────────────────────────────────

    /**
     * A user stop landing WHILE A TOOL IS IN FLIGHT — a different exit than t07
     * (stop during streaming). The engine has no catch around the sequential
     * `host.executeTool` call, and this pins that: kotlinx's CancellationException
     * IS an Exception, so a `catch (e: Exception)` added there later would swallow
     * the stop and keep the loop running after the user pressed stop. Required
     * behavior: propagate out of runAgentLoop, leave exactly the turn already
     * made durable by [fix/early-turn-persist] (no tool result, no rewrite),
     * reach no finalizer.
     */
    @Test
    fun t13_cancellationDuringToolExecution_propagatesAndPersistsNothing() = runTest(mainDispatcher) {
        val h = host(toolDef("shell"))
        val p = provider()
        h.scripts.add(
            TurnScript(
                listOf(
                    LLMStreamChunk.Started,
                    usage(),
                    LLMStreamChunk.ToolUseStart("t1", "shell"),
                    LLMStreamChunk.ToolInputDelta("t1", "{\"cmd\":\"sleep\"}"),
                    LLMStreamChunk.ToolCallComplete("t1", "shell", JSONObject("{\"cmd\":\"sleep\"}")),
                    LLMStreamChunk.Finished("tool_calls"),
                )
            )
        )
        // cause == null — a real job cancellation, not a wrapped model error.
        h.toolThrowables.add(CancellationException("user stopped"))

        try {
            engine(h).runAgentLoop(p, systemPrompt = null)
            fail("cancellation during tool execution must propagate out of runAgentLoop")
        } catch (e: CancellationException) {
            // expected exit
        }

        assertEquals("the tool really was dispatched", 1, h.toolExecutions.size)
        // [fix/early-turn-persist] (engine:3367) — the assistant row is made
        // durable BEFORE the tools run, precisely so a stop/kill inside the tool
        // window cannot erase a turn the user already read. The fix promises the
        // worst case is "a missing tool outcome on a row whose text is intact";
        // these four asserts pin both halves of that promise.
        assertEquals("the tool-call turn was already durable when the stop landed", 1, h.persistedTurns.size)
        assertEquals("the durable row carries the tool_use block", listOf("tool_use:shell"), h.persistedTurns[0].partKinds)
        assertTrue("a cancelled tool produces no persisted tool result", h.persistedToolResults.isEmpty())
        assertTrue("no terminal rewrite of the early row happened after the stop", h.updatedPersistedTurns.isEmpty())
        assertFalse(
            "a cancelled run must not reach any budget finalizer",
            h.contextPauses.isNotEmpty(),
        )
        assertTrue("a user stop is not an error banner", h.inlineErrors.isEmpty())
    }
}
