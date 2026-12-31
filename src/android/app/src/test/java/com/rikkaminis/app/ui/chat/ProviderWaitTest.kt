package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentRunBudgetCeilings
import com.rikkaminis.app.data.model.FallbackExhaustedError
import com.rikkaminis.app.data.model.LLMError
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.parseRetryAfterMs
import com.rikkaminis.app.data.routing.GroupRouter
import com.rikkaminis.app.data.routing.MemberHealth
import com.rikkaminis.app.data.routing.RouteOutcome
import com.rikkaminis.app.provider.openai.openAiQuotaExhausted
import com.rikkaminis.app.sandbox.offload.ChatStreamJsonl
import com.rikkaminis.app.sandbox.offload.ModelStreamErrorException
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProviderWaitTest {
    private val dispatcher = StandardTestDispatcher()
    private val provider = ScriptedProvider("fixture", LLMModel("m", "m", "fixture"))
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun teardown() { Dispatchers.resetMain() }

    private fun frame(cause: LLMError, hadChunks: Boolean = false): ModelStreamErrorException {
        val line = ChatStreamJsonl.providerErrorLine(IllegalStateException("Stream error", cause))
        return ChatStreamJsonl.streamFailure(line, hadChunks)
    }

    private suspend fun run(fake: FakeAgentLoopHost, router: GroupRouter = fake.groupRouter,
        fallbacks: List<FallbackCandidate> = emptyList()): AgentLoopRunResult {
        val host = object : AgentLoopHost by fake {
            override val activeEntryId = "first"
            override val groupRouter = router
        }
        val dir = Files.createTempDirectory("provider-wait").toFile()
        try {
            val trace = ChatAgentTraceObserver(traceDirResolver = { dir },
                wallClockMs = { 0L }, monotonicClockMs = { 0L }, warn = { _, _ -> })
            return AgentLoopEngine(host, trace).runAgentLoop(provider, null, fallbacks)
        } finally { dir.deleteRecursively() }
    }

    @Test fun serverDelaySurvivesWorkerAndBlocksSecondChatWithoutAnotherDispatch() = runTest(dispatcher) {
        val h = FakeAgentLoopHost()
        val failure = frame(LLMError.RateLimited(parseRetryAfterMs("120", 0)))
        assertEquals(120_000L, failure.rateLimit?.retryAfterMs)
        h.scripts.add(TurnScript(throwBefore = failure))
        val first = (run(h) as AgentLoopRunResult.ContextPaused).descriptor
        val deadline = h.groupRouter.activeCooldown("first")!!.untilMs
        assertEquals("rate_wait_" + deadline, first.reason)
        assertEquals(h.modelDispatches.single().roundId, first.logicalRoundId)
        val second = FakeAgentLoopHost()
        val blocked = run(second, h.groupRouter) as AgentLoopRunResult.ContextPaused
        assertEquals(first.reason, blocked.descriptor.reason)
        assertTrue(second.streamRequests.isEmpty())
        assertTrue(second.modelDispatches.isEmpty())
    }

    @Test fun bothMembersCoolingAfterLastMemberFails() = runTest(dispatcher) {
        val h = FakeAgentLoopHost()
        h.scripts.add(TurnScript(throwBefore = frame(LLMError.RateLimited(80_000L))))
        h.scripts.add(TurnScript(throwBefore = frame(LLMError.RateLimited(120_000L))))
        val second = FallbackCandidate(ScriptedProvider("second", LLMModel("b", "b", "fixture")), "last")
        val paused = run(h, fallbacks = listOf(second)) as AgentLoopRunResult.ContextPaused
        assertEquals("rate_wait_" + h.groupRouter.activeCooldown("last")!!.untilMs, paused.descriptor.reason)
        assertNotNull(h.groupRouter.activeCooldown("first"))
        assertEquals(2, h.streamRequests.size)
        assertEquals(1, h.modelDispatches.map { it.roundId }.distinct().size)
    }

    @Test fun sharedLocalRefusalPreservesPendingAndResumedRequestsForManualRetry() = runTest(dispatcher) {
        for (quota in listOf(false, true)) for (resuming in listOf(false, true)) {
            val h = FakeAgentLoopHost()
            h.pendingContextLogicalRoundId = "original"
            h.resumingPausedRun = resuming
            h.groupRouter.recordResult("first", RouteOutcome.RateLimited(null, quota))
            val cooldown = h.groupRouter.activeCooldown("first")
            val pause = (run(h) as AgentLoopRunResult.ContextPaused).descriptor
            assertEquals("original", pause.logicalRoundId)
            assertTrue(pause.reason.startsWith(RATE_MANUAL))
            assertTrue(pause.reason.canResumePause(System.currentTimeMillis()) { false })
            assertEquals(cooldown, h.groupRouter.activeCooldown("first"))
            assertTrue(h.modelDispatches.isEmpty())
            assertTrue(h.streamRequests.isEmpty())
            assertFalse("onContextRequestReady" in h.calls)
        }
    }

    @Test fun deletingAScheduleWhileQueuedDoesNotAuthorizeAnAutomaticRetry() = runTest(dispatcher) {
        val h = FakeAgentLoopHost()
        val dispatch = BackgroundDispatch("scheduled") {}
        val ceiling = AgentRunBudgetCeilings.Ceiling(60_000L, 2, Long.MAX_VALUE)
        AgentRunBudgetCeilings.register(h.activeSessionId, ceiling)
        try {
            dispatch.captureScheduledCeiling(h.activeSessionId)
        } finally {
            AgentRunBudgetCeilings.clear(h.activeSessionId)
        }
        h.scripts.add(TurnScript(throwBefore = frame(LLMError.RateLimited(120_000))))
        val paused = withContext(dispatch) { run(h) } as AgentLoopRunResult.ContextPaused
        assertEquals(ceiling, dispatch.ceilingFor(paused.descriptor.runId))
        assertNull(dispatch.ceilingFor("later-foreground-run"))
        assertEquals(RATE_MANUAL + h.groupRouter.activeCooldown("first")!!.untilMs, paused.descriptor.reason)
    }

    @Test fun fallbackCarriesOnlyTheLastMembersProviderRefusalToTheUsageSheet() = runTest(dispatcher) {
        val second = FallbackCandidate(ScriptedProvider("second", LLMModel("b", "b", "fixture")), "last")
        for (quota in listOf(true, false)) {
            val h = FakeAgentLoopHost()
            h.scripts.add(TurnScript(throwBefore = frame(LLMError.RateLimited())))
            val last = if (quota) LLMError.RateLimited(quotaExhausted = true) else LLMError.InvalidApiKey()
            h.scripts.add(TurnScript(throwBefore = frame(last)))
            try {
                run(h, fallbacks = listOf(second))
                fail("Both members refused the request")
            } catch (failure: FallbackExhaustedError) {
                assertEquals(if (quota) "last" else null, failure.limitedRoute)
            }
        }
    }

    @Test fun overshootSurvivesGenericStreamWrapperWithoutCopyingErrorBody() = runTest(dispatcher) {
        val cause = LLMError.ProviderError("private body, maximum context length is 8192 tokens")
        val line = ChatStreamJsonl.providerErrorLine(IllegalStateException("Stream error", cause))
        assertFalse(line.contains("private body"))
        val h = FakeAgentLoopHost(seedUserPrompt = "中".repeat(20_000)).apply {
            contextWindow = 200_000
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            scripts.add(TurnScript(throwBefore = ChatStreamJsonl.streamFailure(line, false)))
        }
        val paused = run(h) as AgentLoopRunResult.ContextPaused
        assertEquals(8192, paused.descriptor.providerWindowTokens)
        assertEquals(1, h.modelDispatches.size)
    }

    @Test fun missingHeaderAndExhaustedQuotaAndPartialAnswersNeverAutoResume() = runTest(dispatcher) {
        for (failure in listOf(frame(LLMError.RateLimited()), frame(LLMError.RateLimited(120_000, true)),
            frame(LLMError.RateLimited(120_000), hadChunks = true))) {
            val h = FakeAgentLoopHost()
            if (failure.hadChunks) h.scripts.add(TurnScript(listOf(LLMStreamChunk.Text("partial")), throwAfter = failure))
            else h.scripts.add(TurnScript(throwBefore = failure))
            try { run(h); fail("manual intervention required") } catch (_: ModelStreamErrorException) { }
            assertTrue(h.contextPauses.isEmpty())
            assertEquals(1, h.modelDispatches.size)
            assertNotNull(h.groupRouter.activeCooldown("first"))
        }
    }

    @Test fun temporaryFailureAndQuotaAreDisjoint() {
        assertTrue(openAiQuotaExhausted("""{"error":{"code":"insufficient_quota"}}"""))
        assertTrue(openAiQuotaExhausted("""{"type":"quota_exceeded"}"""))
        assertFalse(openAiQuotaExhausted("""{"error":{"code":"rate_limit_exceeded","message":"quota_exceeded"}}"""))
        assertFalse(openAiQuotaExhausted("unstructured quota_exceeded"))
        assertNull(parseRetryAfterMs(Long.MAX_VALUE.toString(), 0L))
        assertNull(parseRetryAfterMs("-3", 0L))
        assertTrue(frame(LLMError.RateLimited(null, true)).rateLimit!!.quotaExhausted)
        assertNull(ChatStreamJsonl.streamFailure("""{"t":"error","k":"rate_limited"}""", false).rateLimit!!.retryAfterMs)
        assertNull(frame(LLMError.ProviderError("max_tokens must be at most 4096 tokens")).reportedWindowTokens)
    }

    @Test fun concurrentSuccessAndSelectionCannotShortenPersistedCooldown() {
        val saved = mutableMapOf<String, MemberHealth.Cooling>()
        val store = object : GroupRouter.CooldownStore {
            override fun read() = saved.toMap()
            override fun saveCooldown(id: String, cooling: MemberHealth.Cooling?) {
                if (cooling == null) saved.remove(id) else saved[id] = cooling
            }
        }
        var now = 10_000L
        val router = GroupRouter { now }.apply { attachCooldownStore(store) }
        router.recordResult("a", RouteOutcome.RateLimited(120_000L))
        router.recordResult("a", RouteOutcome.Success)
        router.recordResult("a", RouteOutcome.RateLimited(1_000L))
        router.onSelection(listOf("a", "b"))
        val restored = GroupRouter { now }.apply { attachCooldownStore(store) }
        assertEquals(130_000L, restored.activeCooldown("a")!!.autoResumeDeadline(now, true))
        assertTrue(restored.isUsable("b"))
        now = 129_999L
        assertFalse(restored.isUsable("a"))
        now++
        assertTrue(restored.isUsable("a"))
        restored.recordResult("a", RouteOutcome.RateLimited(null))
        assertNull(restored.activeCooldown("a")!!.autoResumeDeadline(now, true))
        restored.recordResult("b", RouteOutcome.RateLimited(null, true))
        assertFalse(restored.isUsable("b"))
        assertNull(restored.activeCooldown("b")!!.autoResumeDeadline(now, true))
        restored.onSelection(listOf("b"))
        assertTrue(restored.isUsable("b"))
    }
}
