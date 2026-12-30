package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMStreamChunk
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Actual Engine + scripted transport: automatic empty EOF retry retains its
 * logical interaction, while continuing visible output starts another round. */
@OptIn(ExperimentalCoroutinesApi::class)
class ContextEofRoundIdentityTest {
    private val dispatcher = StandardTestDispatcher()
    private val provider = ScriptedProvider("fixture", LLMModel("fixture", "fixture", "fixture"))
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun teardown() { Dispatchers.resetMain() }

    private suspend fun run(host: AgentLoopHost): AgentLoopRunResult {
        val dir = Files.createTempDirectory("eof-rounds-").toFile()
        try {
            val observer = ChatAgentTraceObserver(traceDirResolver = { dir },
                wallClockMs = { 0L }, monotonicClockMs = { 0L }, warn = { _, _ -> })
            return AgentLoopEngine(host, observer).runAgentLoop(provider, null)
        } finally { dir.deleteRecursively() }
    }
    private fun answer(text: String = "done") = TurnScript(listOf(
        LLMStreamChunk.Text(text), LLMStreamChunk.Finished("stop"),
    ))
    private fun emptyEof() = TurnScript(listOf(
        LLMStreamChunk.Started, LLMStreamChunk.Finished(null, truncated = true),
    ))

    @Test fun emptyEofNetworkRetryRetainsRoundAndAllocatesAnotherAttempt() = runTest(dispatcher) {
        val host = FakeAgentLoopHost().apply {
            scripts.add(emptyEof())
            scripts.add(answer())
        }
        assertEquals(AgentLoopRunResult.Completed, run(host))
        assertEquals(2, host.streamRequests.size)
        assertEquals(2, host.modelDispatches.map { it.attemptId }.distinct().size)
        assertEquals(1, host.modelDispatches.map { it.roundId }.distinct().size)
    }

    @Test fun emptyEofDuringLengthContinuationRetainsTheContinuationRound() = runTest(dispatcher) {
        val host = FakeAgentLoopHost().apply {
            scripts.add(TurnScript(listOf(LLMStreamChunk.Text("head"), LLMStreamChunk.Finished("length"))))
            scripts.add(emptyEof())
            scripts.add(answer("tail"))
        }
        assertEquals(AgentLoopRunResult.Completed, run(host))
        assertEquals(3, host.streamRequests.size)
        assertEquals(3, host.modelDispatches.map { it.attemptId }.distinct().size)
        assertNotEquals(host.modelDispatches[0].roundId, host.modelDispatches[1].roundId)
        assertEquals(host.modelDispatches[1].roundId, host.modelDispatches[2].roundId)
        assertEquals(2, host.modelDispatches.map { it.roundId }.distinct().size)
    }

    @Test fun visibleLengthContinuationStartsANewRound() = runTest(dispatcher) {
        val host = FakeAgentLoopHost().apply {
            scripts.add(TurnScript(listOf(LLMStreamChunk.Text("head"), LLMStreamChunk.Finished("length"))))
            scripts.add(answer("tail"))
        }
        assertEquals(AgentLoopRunResult.Completed, run(host))
        assertEquals(2, host.modelDispatches.map { it.attemptId }.distinct().size)
        assertEquals(2, host.modelDispatches.map { it.roundId }.distinct().size)
    }

    @Test fun visibleEofContinuationStartsANewRound() = runTest(dispatcher) {
        val host = FakeAgentLoopHost().apply {
            scripts.add(TurnScript(listOf(LLMStreamChunk.Text("head"), LLMStreamChunk.Finished(null, truncated = true))))
            scripts.add(answer("tail"))
        }
        assertEquals(AgentLoopRunResult.Completed, run(host))
        assertEquals(2, host.modelDispatches.map { it.attemptId }.distinct().size)
        assertEquals(2, host.modelDispatches.map { it.roundId }.distinct().size)
    }
}
