package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.*
import com.rikkaminis.app.tools.ToolExecutionResult
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Production Engine + final request preparer; transport, Android clock and
 * transcript writes are the explicit harness leaves. No paid model calls. */
@OptIn(ExperimentalCoroutinesApi::class)
class ContextControlsEngineTest {
    private val dispatcher = StandardTestDispatcher()
    private val provider = ScriptedProvider("fixture", LLMModel("fixture", "fixture", "fixture"))
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun teardown() { Dispatchers.resetMain() }

    private suspend fun run(host: AgentLoopHost, system: String? = null,
        fallbacks: List<FallbackCandidate> = emptyList()): AgentLoopRunResult {
        val dir = Files.createTempDirectory("context-controls-").toFile()
        try {
            val observer = ChatAgentTraceObserver(traceDirResolver = { dir },
                wallClockMs = { 0L }, monotonicClockMs = { 0L }, warn = { _, _ -> })
            return AgentLoopEngine(host, observer).runAgentLoop(provider, system, fallbacks)
        } finally { dir.deleteRecursively() }
    }
    private fun answer(text: String = "done") = TurnScript(listOf(
        LLMStreamChunk.Text(text), LLMStreamChunk.Finished("stop"),
    ))
    private fun oversized() = FakeAgentLoopHost(seedUserPrompt = "中".repeat(20_000)).apply { contextWindow = 8_000 }

    @Test fun allEightPoliciesBlockNoOpRecoveryAndCallOnlyEnabledActions() = runTest(dispatcher) {
        for (mask in 0..7) {
            val h = oversized()
            h.contextManagementPolicy = ContextManagementPolicy(mask and 1 != 0, mask and 2 != 0, mask and 4 != 0)
            val result = run(h)
            assertTrue("mask=$mask", result is AgentLoopRunResult.ContextPaused)
            assertEquals(if (mask and 1 != 0) 1 else 0, h.offloadCalls.size)
            assertEquals(if (mask and 2 != 0) 1 else 0, h.compactCalls.size)
            assertEquals(if (mask and 4 != 0) 1 else 0, h.trimCalls.size)
            assertTrue(h.streamRequests.isEmpty())
            assertTrue(h.modelDispatches.isEmpty())
            assertEquals(1, h.agentHistory.size)
            assertEquals(1, h.contextPauses.size)
            assertTrue(h.calls.none { it.startsWith("addAssistantPlaceholder") })
        }
    }

    @Test fun allOffStillSendsFittingRequestAndShrinksOnlyOutput() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply {
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            contextWindow = 8_000
            scripts.add(answer())
        }
        assertEquals(AgentLoopRunResult.Completed, run(h))
        assertEquals(1, h.streamRequests.size)
        assertTrue(h.streamRequests.single().maxTokens in 1024 until 8192)
        assertEquals(1, h.modelDispatches.size)
        assertTrue(h.offloadCalls.isEmpty() && h.compactCalls.isEmpty() && h.trimCalls.isEmpty())
    }

    @Test fun systemPromptAndSchemasBelongToFinalCapacityCheck() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply {
            contextWindow = 8_000
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
        }
        assertTrue(run(h, "中".repeat(8_000)) is AgentLoopRunResult.ContextPaused)
        assertTrue(h.modelDispatches.isEmpty())
    }

    @Test fun recapturesActualProjectionAfterAllowedTrim() = runTest(dispatcher) {
        val h = oversized().apply {
            contextManagementPolicy = ContextManagementPolicy(false, false, true)
            trimAction = { agentHistory.clear(); agentHistory.add(LLMMessage(LLMMessage.Role.USER, "current")) }
            scripts.add(answer())
        }
        assertEquals(AgentLoopRunResult.Completed, run(h))
        assertEquals("current", h.streamMessageSnapshots.single().single().content)
        assertTrue(h.contextPauses.isEmpty())
    }

    @Test fun inFlightTimeoutCannotStartSecondSummaryOrTrimItsAnchor() = runTest(dispatcher) {
        val h = oversized().apply { isContextCompacting = true }
        val result = run(h) as AgentLoopRunResult.ContextPaused
        assertEquals(ContextPauseDescriptor.COMPACT_IN_FLIGHT, result.descriptor.reason)
        assertTrue(h.offloadCalls.isEmpty() && h.compactCalls.isEmpty() && h.trimCalls.isEmpty())
        assertTrue(h.streamRequests.isEmpty())
    }

    @Test fun fittingProjectionMayDispatchWhileAnExistingSummaryRemainsInFlight() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply {
            isContextCompacting = true
            scripts.add(answer())
        }
        assertEquals(AgentLoopRunResult.Completed, run(h))
        assertEquals(1, h.streamRequests.size)
        assertEquals(1, h.modelDispatches.size)
        assertTrue(h.offloadCalls.isEmpty() && h.compactCalls.isEmpty() && h.trimCalls.isEmpty())
        assertTrue(h.contextPauses.isEmpty())
    }

    @Test fun continuationCapacityPauseCommitsTheReceivedSegmentBeforeStopping() = runTest(dispatcher) {
        val segment = buildString { repeat(6500) { append((0x4e00 + it).toChar()) } }
        val h = FakeAgentLoopHost(seedUserPrompt = "起".repeat(5000)).apply {
            contextWindow = 16_000
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            scripts.add(TurnScript(listOf(LLMStreamChunk.Text(segment), LLMStreamChunk.Finished("length"))))
        }
        val result = run(h) as AgentLoopRunResult.ContextPaused
        assertEquals(ContextPauseDescriptor.CONTEXT_LIMIT, result.descriptor.reason)
        assertEquals(segment.takeLast(80), result.descriptor.continuationTail)
        assertEquals(1, h.streamRequests.size)
        assertEquals(1, h.modelDispatches.size)
        assertNotEquals(h.modelDispatches.single().roundId, result.descriptor.logicalRoundId)
        assertEquals(1, h.persistedTurns.size)
        val assistant = h.agentHistory.single { it.role == LLMMessage.Role.ASSISTANT }
        assertEquals(segment, assistant.content)
        assertNotNull(assistant.dbMessageId)
        assertEquals(segment to false, h.assistantSnapshots.last())
        assertTrue(h.calls.indexOfFirst { it.startsWith("persistAssistantTurn#") } < h.calls.indexOf("pauseForContext"))
    }

    @Test fun toolBatchPersistsBothSidesBeforeNextRequestPauses() = runTest(dispatcher) {
        val tool = AgentToolDefinition("fixture_echo", "inert", emptyMap())
        val h = FakeAgentLoopHost(agentTools = listOf(tool)).apply {
            contextWindow = 16_000
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            scripts.add(TurnScript(listOf(LLMStreamChunk.ToolUseStart("once", tool.name),
                LLMStreamChunk.ToolCallComplete("once", tool.name, JSONObject()), LLMStreamChunk.Finished("tool_use"))))
            toolResults.add(ToolExecutionResult(output = "中".repeat(30_000), success = true, toolTitle = tool.name))
        }
        assertTrue(run(h) is AgentLoopRunResult.ContextPaused)
        assertEquals(listOf("once"), h.toolExecutions.map { it.toolId })
        assertEquals(1, h.streamRequests.size)
        assertEquals(1, h.persistedTurns.size)
        assertEquals(1, h.persistedToolResults.size)
        val pause = h.calls.indexOf("pauseForContext")
        assertTrue(h.calls.indexOfLast { it.startsWith("persistToolResultMessage") } in 0 until pause)
        val parts = h.agentHistory.flatMap { it.contentParts }
        assertEquals(1, parts.filterIsInstance<AgentContentPart.ToolUse>().count { it.id == "once" })
        assertEquals(1, parts.filterIsInstance<AgentContentPart.ToolResult>().count { it.id == "once" })
    }

    @Test fun pauseSaveFailureIsAnErrorAndCannotClaimSavedProgress() = runTest(dispatcher) {
        val h = oversized().apply { pauseFailure = IllegalStateException("disk full") }
        try { run(h); fail("must surface save failure") } catch (e: IllegalStateException) {
            assertEquals("disk full", e.message)
        }
        assertTrue(h.contextPauses.isEmpty())
        assertTrue(h.modelDispatches.isEmpty())
    }

    @Test fun dispatchStoreFailureDoesNotFallBackOrRetry() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply { dispatchFailure = IllegalStateException("disk full") }
        try { run(h); fail("must surface ledger failure") } catch (e: ChatDispatchPersistenceException) {
            assertEquals("disk full", e.cause?.message)
        }
        assertTrue(h.streamRequests.isEmpty())
        assertTrue(h.fallbackTriggers.isEmpty())
        assertTrue(h.autoRetryCalls.isEmpty())
    }

    @Test fun continuationRoundsAreDistinctAndResumeRetainsPendingRoundIdentity() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply {
            pendingContextLogicalRoundId = "saved-round"
            scripts.add(TurnScript(listOf(LLMStreamChunk.Text("head"), LLMStreamChunk.Finished("length"))))
            scripts.add(TurnScript(listOf(LLMStreamChunk.Text("middle"), LLMStreamChunk.Finished("length"))))
            scripts.add(answer("tail"))
        }
        assertEquals(AgentLoopRunResult.Completed, run(h))
        assertEquals(3, h.modelDispatches.size)
        assertEquals(3, h.modelDispatches.map { it.roundId }.distinct().size)
        assertEquals("saved-round", h.modelDispatches.first().roundId)
        assertEquals(3, h.modelDispatches.map { it.attemptId }.distinct().size)
    }

    @Test fun resumedEmptyContinuationIntentAddsOnlyARequestLocalUserReminder() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply {
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            agentHistory.add(LLMMessage(LLMMessage.Role.ASSISTANT, "saved partial",
                contentParts = listOf(AgentContentPart.Text("saved partial")), dbMessageId = "saved-assistant"))
            scripts.add(answer("finished"))
        }
        val host = object : AgentLoopHost by h {
            override val pendingContextContinuationTail: String = ""
        }
        assertEquals(AgentLoopRunResult.Completed, run(host))
        val outgoing = h.streamMessageSnapshots.single()
        assertEquals(LLMMessage.Role.USER, outgoing.last().role)
        assertTrue(outgoing.last().content.contains(ContinuationHistoryMerge.LENGTH_WALL_REMINDER_MARKER))
        assertEquals(1, h.agentHistory.count { it.role == LLMMessage.Role.USER })
        assertEquals(1, h.persistedTurns.size)
        assertTrue(h.agentHistory.none { ContinuationHistoryMerge.isContinuationReminder(it) })
    }

    @Test fun parallelToolsAndThinkingBlocksDoNotBecomeExtraModelRounds() = runTest(dispatcher) {
        val tool = AgentToolDefinition("fixture_echo", "inert", emptyMap())
        val h = FakeAgentLoopHost(agentTools = listOf(tool))
        h.scripts.add(TurnScript(buildList {
            add(LLMStreamChunk.ThinkingDelta("plan"))
            repeat(5) { index ->
                add(LLMStreamChunk.ToolUseStart("tool-$index", tool.name))
                add(LLMStreamChunk.ToolCallComplete("tool-$index", tool.name, JSONObject().put("index", index)))
                h.toolResults.add(ToolExecutionResult(output = "ok-$index", success = true, toolTitle = tool.name))
            }
            add(LLMStreamChunk.Finished("tool_use"))
        }))
        h.scripts.add(TurnScript(listOf(LLMStreamChunk.ThinkingDelta("finish"), LLMStreamChunk.Text("done"), LLMStreamChunk.Finished("stop"))))
        assertEquals(AgentLoopRunResult.Completed, run(h))
        assertEquals(5, h.toolExecutions.size)
        assertEquals(2, h.modelDispatches.map { it.roundId }.distinct().size)
    }

    @Test fun streamKeepsInputAndCacheFromTheSameReport() = runTest(dispatcher) {
        val cached = LLMUsage(20, 1, cacheReadInputTokens = 80, latestContextTokens = 100)
        val fullHit = LLMUsage(0, 4, cacheReadInputTokens = 100, latestContextTokens = 100)
        val miss = LLMUsage(100, 4, cacheReadInputTokens = 0, latestContextTokens = 100)
        suspend fun persisted(last: LLMUsage): LLMUsage? {
            val h = FakeAgentLoopHost()
            h.scripts.add(TurnScript(listOf(
                LLMStreamChunk.Usage(cached), LLMStreamChunk.Text("done"),
                LLMStreamChunk.Usage(last), LLMStreamChunk.Finished("stop"),
            )))
            assertEquals(AgentLoopRunResult.Completed, run(h))
            return h.persistedTurns.single().usage
        }
        assertEquals(cached.copy(outputTokens = 4), persisted(LLMUsage(0, 4, cacheReadInputTokens = 0)))
        assertEquals(cached.copy(outputTokens = 4), persisted(LLMUsage(100, 4, latestContextTokens = 100)))
        assertEquals(fullHit, persisted(fullHit))
        assertEquals(miss, persisted(miss))
    }

    @Test fun retryDoesNotInheritUsageOrCacheCoverageFromFailedAttempt() = runTest(dispatcher) {
        val failed = LLMUsage(100, 0, cacheReadInputTokens = 0, latestContextTokens = 100)
        for (success in listOf(null, LLMUsage(200, 4, latestContextTokens = 200))) {
            val h = FakeAgentLoopHost()
            h.scripts.add(TurnScript(
                listOf(LLMStreamChunk.Usage(failed)),
                throwAfter = LLMError.NetworkError(java.io.IOException("reset")),
            ))
            h.scripts.add(TurnScript(listOfNotNull(
                success?.let { LLMStreamChunk.Usage(it) }, LLMStreamChunk.Text("done"), LLMStreamChunk.Finished("stop"),
            )))
            assertEquals(AgentLoopRunResult.Completed, run(h))
            assertEquals(2, h.streamRequests.size)
            assertEquals(success, h.persistedTurns.single().usage)
        }
    }

    @Test fun internalNetworkRetryKeepsRoundAndAllocatesAnotherAttempt() = runTest(dispatcher) {
        val h = FakeAgentLoopHost()
        h.scripts.add(TurnScript(throwBefore = LLMError.NetworkError(java.io.IOException("reset"))))
        h.scripts.add(answer())
        assertEquals(AgentLoopRunResult.Completed, run(h))
        assertEquals(2, h.streamRequests.size)
        assertEquals(1, h.modelDispatches.map { it.roundId }.distinct().size)
        assertEquals(2, h.modelDispatches.map { it.attemptId }.distinct().size)
        assertEquals(1, h.compactCalls.size)
    }

    @Test fun dispatchedCancellationKeepsObservationWithoutUsage() = runTest(dispatcher) {
        val h = FakeAgentLoopHost()
        h.scripts.add(TurnScript(throwBefore = kotlinx.coroutines.CancellationException("stop")))
        try { run(h); fail("must cancel") } catch (_: kotlinx.coroutines.CancellationException) { }
        assertEquals(1, h.modelDispatches.size)
        assertTrue(h.persistedTurns.isEmpty())
    }

    @Test fun actionBoundariesReadTheLatestPolicy() = runTest(dispatcher) {
        val h = oversized().apply {
            offloadAction = { contextManagementPolicy = ContextManagementPolicy(false, false, false) }
        }
        assertTrue(run(h) is AgentLoopRunResult.ContextPaused)
        assertEquals(1, h.offloadCalls.size)
        assertTrue(h.compactCalls.isEmpty() && h.trimCalls.isEmpty())
        assertTrue(h.modelDispatches.isEmpty())
    }

    @Test fun providerCorrectionNeverOverridesASmallerLiveWindow() = runTest(dispatcher) {
        val h = oversized().apply { contextManagementPolicy = ContextManagementPolicy(false, false, false) }
        val result = ContextRequestPreparer(h).prepare(provider, null, 8192, 1024, 100, windowOverride = 128_000)
        assertEquals(8_000, (result as PrepareContextResult.Blocked).windowTokens)
    }

    @Test fun finalModelProjectionIsMeasuredAndSentVerbatim() = runTest(dispatcher) {
        val blocked = FakeAgentLoopHost().apply {
            contextWindow = 8_000
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            modelProjection = { messages -> messages.map { it.copy(content = "中".repeat(20_000), contentParts = emptyList()) } }
        }
        assertTrue(run(blocked) is AgentLoopRunResult.ContextPaused)
        assertTrue(blocked.modelDispatches.isEmpty())
        val fitting = FakeAgentLoopHost().apply {
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            modelProjection = { messages -> messages.map { it.copy(content = "projected", contentParts = emptyList()) } }
            scripts.add(answer())
        }
        assertEquals(AgentLoopRunResult.Completed, run(fitting))
        assertEquals("projected", fitting.streamMessageSnapshots.single().single().content)
    }

    @Test fun reportedSmallerWindowPausesWithoutFallbackOrHiddenHistoryChanges() = runTest(dispatcher) {
        val h = oversized().apply {
            contextWindow = 200_000
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            scripts.add(TurnScript(throwBefore = LLMError.ProviderError("maximum context length is 8192 tokens")))
        }
        val result = run(h) as AgentLoopRunResult.ContextPaused
        assertEquals(8192, result.descriptor.providerWindowTokens)
        assertEquals(1, h.modelDispatches.size)
        assertTrue(h.offloadCalls.isEmpty() && h.compactCalls.isEmpty() && h.trimCalls.isEmpty())
        assertTrue(h.fallbackTriggers.isEmpty())
    }

    @Test fun resumedWindowCorrectionStaysWithTheReportingRoute() = runTest(dispatcher) {
        val first = ProviderInstance("instance-a", "A", ProviderType.openAI, ProviderCredential.apiKey,
            customBaseURL = "https://first.example.test")
        provider.instanceContext = first
        val original = oversized().apply {
            contextWindow = 128_000
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            scripts.add(TurnScript(throwBefore = LLMError.ProviderError("maximum context length is 8192 tokens")))
        }
        val pause = (run(original) as AgentLoopRunResult.ContextPaused).descriptor
        assertTrue(pause.providerScope.matches(Regex("[a-f0-9]{64}")))
        val reopened = ScriptedProvider("fixture", provider.model.copy()).apply {
            instanceContext = first.copy(createdAt = first.createdAt + 1, label = "renamed")
        }
        assertEquals(pause.providerScope, reopened.contextWindowScope())
        val saved = com.rikkaminis.app.data.db.ContextPauseEntity(
            "session", pause.reason, pause.runId, pause.logicalRoundId, "anchor",
            "${pause.providerScope}:projection", pause.modelId, pause.inputTokens.toInt(),
            pause.windowTokens, pause.outputFloor, providerWindowTokens = pause.providerWindowTokens,
        )
        assertNull(saved.copy(conditionFingerprint = "unscoped").scopedProviderWindow())
        for (route in listOf(first.copy(label = "renamed"), first.copy(id = "instance-b"),
                first.copy(customBaseURL = "https://second.example.test"))) {
            provider.instanceContext = route
            val resumed = oversized().apply {
                contextWindow = 256_000
                contextManagementPolicy = ContextManagementPolicy(false, false, false)
                scripts.add(answer())
            }
            val host = object : AgentLoopHost by resumed {
                override val pendingProviderWindow = saved.scopedProviderWindow()
                override val pendingContextLogicalRoundId = saved.logicalRoundId
            }
            val result = run(host)
            if (route.label == "renamed") {
                assertEquals(8192, (result as AgentLoopRunResult.ContextPaused).descriptor.windowTokens)
                assertTrue(resumed.modelDispatches.isEmpty())
            } else {
                assertEquals(AgentLoopRunResult.Completed, result)
                assertEquals(saved.logicalRoundId, resumed.modelDispatches.single().roundId)
            }
        }
    }

    @Test fun outputOnlyCapacityRetryRetainsLogicalRoundAndIsBounded() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply {
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            // Leave room for input + the existing 4000-token margin + 1024
            // output floor. A 4096 window cannot exercise an output-only retry.
            scripts.add(TurnScript(throwBefore = LLMError.ProviderError("maximum context length is 8192 tokens")))
            scripts.add(TurnScript(throwBefore = LLMError.ProviderError("maximum context length is 8192 tokens")))
        }
        assertTrue(run(h) is AgentLoopRunResult.ContextPaused)
        assertEquals(2, h.modelDispatches.size)
        assertEquals(1, h.modelDispatches.map { it.roundId }.distinct().size)
        assertEquals(1024, h.streamRequests.last().maxTokens)
    }

    @Test fun providerCeilingDoesNotPersistTheUsersSmallerBudget() = runTest(dispatcher) {
        val h = FakeAgentLoopHost().apply {
            contextWindow = 64_000
            contextManagementPolicy = ContextManagementPolicy(false, false, false)
            scripts.add(TurnScript(throwBefore = LLMError.ProviderError("maximum context length is 128000 tokens")))
            scripts.add(TurnScript(throwBefore = LLMError.ProviderError("maximum context length is 128000 tokens")))
        }
        val paused = run(h) as AgentLoopRunResult.ContextPaused
        assertEquals(64_000, paused.descriptor.windowTokens)
        assertEquals(128_000, paused.descriptor.providerWindowTokens)
    }

    @Test fun contentFilterFallbackRetainsRoundAndChecksTheNewWindow() = runTest(dispatcher) {
        val next = ScriptedProvider("smaller", LLMModel("smaller", "smaller", "fixture"))
        for (newWindow in listOf(8_000, 200_000)) {
            val h = oversized().apply {
                contextWindow = 200_000
                contextManagementPolicy = ContextManagementPolicy(false, false, false)
                providerSwitchAction = { contextWindow = newWindow }
                scripts.add(TurnScript(listOf(LLMStreamChunk.Finished("content_filter"))))
                scripts.add(answer())
            }
            val result = run(h, fallbacks = listOf(FallbackCandidate(next, "smaller")))
            if (newWindow == 8_000) {
                assertTrue(result is AgentLoopRunResult.ContextPaused)
                assertEquals(1, h.modelDispatches.size)
            } else {
                assertEquals(AgentLoopRunResult.Completed, result)
                assertEquals(2, h.modelDispatches.size)
                assertEquals(1, h.modelDispatches.map { it.roundId }.distinct().size)
            }
        }
    }

    @Test fun imagePressureWithOffloadDisabledCanBeSolvedByAllowedTrim() = runTest(dispatcher) {
        for (trim in listOf(false, true)) {
            val h = FakeAgentLoopHost(seedUserPrompt = null).apply {
                contextWindow = 100_000_000
                contextManagementPolicy = ContextManagementPolicy(false, false, trim)
                val image = ByteArray(14 * 1024 * 1024)
                agentHistory.add(LLMMessage(LLMMessage.Role.USER, "old", contentParts = listOf(AgentContentPart.ImageData(image, "image/png"))))
                agentHistory.add(LLMMessage(LLMMessage.Role.USER, "new", contentParts = listOf(AgentContentPart.ImageData(image.copyOf(), "image/png"))))
                trimAction = { agentHistory.removeAt(0) }
                scripts.add(answer())
            }
            val result = run(h)
            if (trim) {
                assertEquals(AgentLoopRunResult.Completed, result)
                assertEquals(14L * 1024 * 1024, requestImageBytes(h.streamMessageSnapshots.single()))
            } else {
                assertEquals(ContextPauseDescriptor.IMAGE_BUDGET, (result as AgentLoopRunResult.ContextPaused).descriptor.reason)
                assertTrue(h.streamRequests.isEmpty())
                assertEquals(2, h.agentHistory.size)
            }
            assertTrue(h.offloadCalls.isEmpty())
        }
    }

    @Test fun imagePressureWithOffloadDisabledCanBeSolvedByAllowedSummary() = runTest(dispatcher) {
        val h = FakeAgentLoopHost(seedUserPrompt = null).apply {
            contextWindow = 100_000_000
            contextManagementPolicy = ContextManagementPolicy(false, true, false)
            repeat(2) { index ->
                agentHistory.add(LLMMessage(LLMMessage.Role.USER, "image-$index", contentParts = listOf(
                    AgentContentPart.ImageData(ByteArray(14 * 1024 * 1024), "image/png"),
                )))
            }
            compactAction = { agentHistory.removeAt(0) }
            scripts.add(answer())
        }
        assertEquals(AgentLoopRunResult.Completed, run(h))
        assertEquals(1, h.compactCalls.size)
        assertTrue(h.offloadCalls.isEmpty() && h.trimCalls.isEmpty())
        assertEquals(14L * 1024 * 1024, requestImageBytes(h.streamMessageSnapshots.single()))
        assertTrue(h.contextPauses.isEmpty())
    }
}
