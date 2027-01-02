package com.rikkaminis.app.ui.chat

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.config.FakeSharedPreferences
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AgentToolParam
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.tools.AgentTraceRecorder
import com.rikkaminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Drives real Engine dispatch; the leaf only supplies controlled suspension points. */
@OptIn(ExperimentalCoroutinesApi::class)
class AgentLoopToolAdmissionTest {
    private val dispatcher = StandardTestDispatcher()

    private class PrefsContext(private val store: SharedPreferences) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = store
    }

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        AgentRuntimeLimitsPrefs.prime(PrefsContext(FakeSharedPreferences(mapOf(
            AgentRuntimeLimitsPrefs.KEY_MAX_CONCURRENT_TOOLS to 2,
        ))))
        assertEquals(2, AgentRuntimeLimitsPrefs.maxConcurrentTools())
    }

    @After fun tearDown() {
        AgentRuntimeLimitsPrefs.prime(PrefsContext(FakeSharedPreferences()))
        Dispatchers.resetMain()
    }

    private val ids = (0 until 6).map { "read-$it" }

    private fun fake() = FakeAgentLoopHost(agentTools = listOf(
        AgentToolDefinition(
            name = "file_read",
            description = "controlled read",
            parameters = mapOf("path" to AgentToolParam("string", "path")),
        ),
    )).also { fake ->
        fake.scripts.add(TurnScript(chunks = buildList {
            add(LLMStreamChunk.Started)
            ids.forEachIndexed { index, id ->
                val args = "{\"path\":\"/var/minis/workspace/input-$index.txt\"}"
                add(LLMStreamChunk.ToolUseStart(id, "file_read"))
                add(LLMStreamChunk.ToolInputDelta(id, args))
                add(LLMStreamChunk.ToolCallComplete(id, "file_read", JSONObject(args)))
            }
            add(LLMStreamChunk.Finished("tool_calls"))
        }))
        fake.scripts.add(TurnScript(chunks = listOf(
            LLMStreamChunk.Started,
            LLMStreamChunk.Text("All reads complete."),
            LLMStreamChunk.Finished("stop"),
        )))
    }

    private fun provider() = ScriptedProvider(
        "p-main", LLMModel(id = "m-main", displayName = "m-main", provider = "scripted"),
    )

    private fun observer(traceDir: File? = null) = ChatAgentTraceObserver(
        traceDirResolver = { _ -> traceDir },
        wallClockMs = { 0L },
        monotonicClockMs = { 0L },
        warn = { _, _ -> },
    )

    @Test fun `six blocking reads obey cap two and each executes once`() = runTest(dispatcher) {
        val fake = fake()
        val entered = mutableListOf<String>()
        val pairEntered = CompletableDeferred<Unit>()
        val release = ids.associateWith { CompletableDeferred<Unit>() }
        var active = 0
        var peak = 0
        val host = object : AgentLoopHost by fake {
            override suspend fun executeTool(
                name: String, argsJson: String, toolId: String,
                toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
            ): ToolExecutionResult {
                entered.add(toolId)
                if (entered.size == 2) pairEntered.complete(Unit)
                active++
                peak = maxOf(peak, active)
                try {
                    release.getValue(toolId).await()
                    return ToolExecutionResult("result-$toolId", true)
                } finally { active-- }
            }
        }
        val trace = observer()
        val job = launch { AgentLoopEngine(host, trace).runAgentLoop(provider(), null) }
        try {
            pairEntered.await()
            runCurrent()
            val budget = trace.activeRunBudget!!
            assertEquals("only the admitted pair may enter a blocked leaf", ids.take(2), entered)
            ids.forEach { id ->
                release.getValue(id).complete(Unit)
                runCurrent()
            }
            job.join()
            assertEquals(ids, entered)
            assertTrue("peak=$peak", peak <= 2)
            assertEquals(0, active)
            assertEquals(0, budget.snapshot().concurrentToolsActive)
            assertEquals(ids, fake.agentHistory.flatMap { it.contentParts }
                .filterIsInstance<AgentContentPart.ToolResult>().map { it.id })
        } finally { job.cancelAndJoin() }
    }

    @Test fun `stop with two active reads never dispatches the four waiters`() = runTest(dispatcher) {
        val fake = fake()
        val entered = mutableListOf<String>()
        val pairEntered = CompletableDeferred<Unit>()
        var active = 0
        val host = object : AgentLoopHost by fake {
            override suspend fun executeTool(
                name: String, argsJson: String, toolId: String,
                toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
            ): ToolExecutionResult {
                entered.add(toolId)
                if (entered.size == 2) pairEntered.complete(Unit)
                active++
                try { awaitCancellation() } finally { active-- }
            }
        }
        val traceDir = Files.createTempDirectory("t1-stop-trace").toFile()
        val trace = observer(traceDir)
        val job = launch { AgentLoopEngine(host, trace).runAgentLoop(provider(), null) }
        try {
            pairEntered.await()
            runCurrent()
            val budget = trace.activeRunBudget!!
            val runFile = trace.traceRunFile!!
            job.cancelAndJoin()
            assertEquals("Stop must leave all four queued calls undispatched", ids.take(2), entered)
            assertEquals(0, active)
            assertEquals(0, budget.snapshot().concurrentToolsActive)
            val slotEvents = runFile.readLines().map(::JSONObject).filter {
                it.optString("resource_type") == AgentTraceRecorder.RESOURCE_TOOL_SLOT
            }
            val acquired = slotEvents.filter { it.getString("type") == AgentTraceRecorder.TYPE_RESOURCE_ACQUIRE }
            val released = slotEvents.filter { it.getString("type") == AgentTraceRecorder.TYPE_RESOURCE_RELEASE }
            assertEquals(ids.take(2), acquired.map { it.getString("resource_id") })
            assertEquals(2, released.size)
            assertEquals(
                acquired.map { it.getString("lease_token") }.toSet(),
                released.map { it.getString("lease_token") }.toSet(),
            )
            assertTrue("each acquired token has exactly one release", released.groupBy {
                it.getString("lease_token")
            }.values.all { it.size == 1 })
        } finally {
            job.cancelAndJoin()
            traceDir.deleteRecursively()
        }
    }

    @Test fun `only admitted calls publish running while four reads wait`() = runTest(dispatcher) {
        val fake = fake()
        val snapshots = mutableListOf<List<AssistantBlock>>()
        val pairEntered = CompletableDeferred<Unit>()
        var entered = 0
        val host = object : AgentLoopHost by fake {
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
                if (++entered == 2) pairEntered.complete(Unit)
                return awaitCancellation()
            }
        }
        val job = launch { AgentLoopEngine(host, observer()).runAgentLoop(provider(), null) }
        try {
            pairEntered.await()
            runCurrent()
            val last = snapshots.last().filter { it.id in ids }
            assertEquals(ids.take(2), last.filter { it.toolStatus == ToolBlockStatus.RUNNING }.map { it.id })
            assertEquals(ids.drop(2), last.filter { it.toolStatus == ToolBlockStatus.PENDING }.map { it.id })
            assertTrue("a queued call must never briefly appear RUNNING", snapshots.none { snapshot ->
                snapshot.any { it.id in ids.drop(2) && it.toolStatus == ToolBlockStatus.RUNNING }
            })
        } finally { job.cancelAndJoin() }
    }

    @Test fun `stop after one completed read preserves exactly one paired result per call`() = runTest(dispatcher) {
        AgentRuntimeLimitsPrefs.prime(PrefsContext(FakeSharedPreferences(mapOf(
            AgentRuntimeLimitsPrefs.KEY_MAX_CONCURRENT_TOOLS to 1,
        ))))
        assertEquals(1, AgentRuntimeLimitsPrefs.maxConcurrentTools())
        val fake = fake()
        val secondEntered = CompletableDeferred<Unit>()
        val rows = mutableListOf<List<AgentContentPart>>()
        val entered = mutableListOf<String>()
        val host = object : AgentLoopHost by fake {
            override suspend fun executeTool(
                name: String, argsJson: String, toolId: String,
                toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
            ): ToolExecutionResult {
                entered.add(toolId)
                if (toolId == "read-0") return ToolExecutionResult("first real result", true)
                secondEntered.complete(Unit)
                awaitCancellation()
            }

            override suspend fun persistToolResultMessage(
                parts: List<AgentContentPart>, transcriptRedactions: Map<String, String>,
            ): String {
                rows.add(parts.toList())
                return "stop-results"
            }
        }
        val trace = observer()
        val job = launch { AgentLoopEngine(host, trace).runAgentLoop(provider(), null) }
        try {
            secondEntered.await()
            val budget = requireNotNull(trace.activeRunBudget)
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            assertEquals(listOf("read-0", "read-1"), entered)
            assertEquals(0, budget.snapshot().concurrentToolsActive)
            assertEquals("Stop must persist one paired row", 1, rows.size)
            val results = rows.single().filterIsInstance<AgentContentPart.ToolResult>()
            assertEquals(ids, results.map { it.id })
            assertEquals("first real result", results.first().content)
            assertEquals(false, results.first().isError)
            assertTrue(results.drop(1).all { it.isError && it.content == CANCELLED_MARKER })
            assertEquals(results, fake.agentHistory.flatMap { it.contentParts }
                .filterIsInstance<AgentContentPart.ToolResult>())
        } finally { job.cancelAndJoin() }
    }

    @Test fun `VM Stop claims the paired row before cancellation without a second Engine write`() = runTest(dispatcher) {
        AgentRuntimeLimitsPrefs.prime(PrefsContext(FakeSharedPreferences(mapOf(
            AgentRuntimeLimitsPrefs.KEY_MAX_CONCURRENT_TOOLS to 1,
        ))))
        val fake = fake()
        val trace = observer()
        var beforeStop = emptyList<AssistantBlock>()
        val blocked = CompletableDeferred<Unit>()
        val writes = mutableListOf<List<AgentContentPart>>()
        val host = object : AgentLoopHost by fake {
            override fun updateAssistantMessage(
                assistantId: String, text: String, isStreaming: Boolean,
                blocks: List<AssistantBlock>, isAwaitingModelResponse: Boolean,
            ) {
                beforeStop = blocks.toList()
                fake.updateAssistantMessage(assistantId, text, isStreaming, blocks, isAwaitingModelResponse)
            }
            override suspend fun executeTool(
                name: String, argsJson: String, toolId: String,
                toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
            ): ToolExecutionResult {
                if (toolId == "read-0") return ToolExecutionResult("finished read", true)
                blocked.complete(Unit)
                awaitCancellation()
            }
            override suspend fun persistToolResultMessage(
                parts: List<AgentContentPart>, transcriptRedactions: Map<String, String>,
            ): String {
                writes.add(parts.toList())
                return "unexpected-engine-write"
            }
        }
        val tracker = com.rikkaminis.app.service.SessionActivityTracker
        val session = host.activeSessionId
        tracker.setActive(session)
        val job = launch { AgentLoopEngine(host, trace).runAgentLoop(provider(), null) }
        try {
            blocked.await()
            val owner = trace.toolTurnStop
            val claim = requireNotNull(owner.take())
            assertTrue("second read is still active", tracker.isToolRunning.value)
            // The VM takes over the notification and drops the session before the cancelled child unwinds.
            job.cancel()
            tracker.setInactive(session, false)
            job.join()
            assertTrue("Stop must retire the session notification", !tracker.isToolRunning.value)
            assertEquals(null, owner.take())
            assertTrue("VM owns persistence; Engine may not duplicate the row", writes.isEmpty())
            assertEquals(ids, claim.results.map { it.id })
            assertEquals("finished read", claim.results.first().content)
            assertEquals(false, claim.results.first().isError)
            assertTrue(claim.results.drop(1).all { it.isError && it.content == CANCELLED_MARKER })
            val cards = claim.reconcile(beforeStop).filter { it.id in ids }
            assertEquals(ids, cards.map { it.id })
            assertEquals(ToolBlockStatus.SUCCESS, cards.first().toolStatus)
            assertEquals("finished read", cards.first().content)
            assertTrue(cards.drop(1).all { it.toolStatus == ToolBlockStatus.CANCELLED })
        } finally {
            job.cancelAndJoin()
            if (tracker.isActive(session)) tracker.setInactive(session, false)
        }
    }

    @Test fun `parallel sibling failure preserves the completed real result`() = runTest(dispatcher) {
        val fake = fake()
        val failSecond = CompletableDeferred<Unit>()
        val firstCompleted = CompletableDeferred<Unit>()
        val primary = IllegalStateException("second read failed")
        val rows = mutableListOf<List<AgentContentPart>>()
        var caught: Throwable? = null
        val host = object : AgentLoopHost by fake {
            override suspend fun executeTool(
                name: String, argsJson: String, toolId: String,
                toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
            ): ToolExecutionResult = when (toolId) {
                ids[0] -> {
                    firstCompleted.complete(Unit)
                    ToolExecutionResult("first real result", true)
                }
                ids[1] -> { failSecond.await(); throw primary }
                else -> awaitCancellation()
            }

            override suspend fun persistToolResultMessage(
                parts: List<AgentContentPart>, transcriptRedactions: Map<String, String>,
            ): String {
                rows.add(parts.toList())
                return "results"
            }
        }
        val trace = observer()
        val job = launch {
            try { AgentLoopEngine(host, trace).runAgentLoop(provider(), null) }
            catch (e: IllegalStateException) { caught = e }
        }
        try {
            firstCompleted.await()
            runCurrent()
            val budget = trace.activeRunBudget!!
            failSecond.complete(Unit)
            job.join()
            assertEquals(primary.message, caught?.message)
            // Coroutine stack-trace recovery may copy the exception and retain
            // the original as its cause; the primary failure must survive.
            assertTrue(generateSequence(caught) { it.cause }.any { it === primary })
            val results = rows.single().filterIsInstance<AgentContentPart.ToolResult>()
            assertEquals(listOf(ids[0]), results.map { it.id })
            assertEquals("first real result", results.single().content)
            assertEquals(0, budget.snapshot().concurrentToolsActive)
        } finally { job.cancelAndJoin() }
    }

    @Test fun `cancellation while publishing first running call returns its lease before leaf entry`() = runTest(dispatcher) {
        val fake = fake()
        val trace = observer()
        lateinit var job: Job
        var cancelledAtPublish = false
        var capturedBudget: AgentExecutionBudget? = null
        var activeAtPublish = 0
        var leafCalls = 0
        val host = object : AgentLoopHost by fake {
            override fun updateAssistantMessage(
                assistantId: String, text: String, isStreaming: Boolean,
                blocks: List<AssistantBlock>, isAwaitingModelResponse: Boolean,
            ) {
                fake.updateAssistantMessage(assistantId, text, isStreaming, blocks, isAwaitingModelResponse)
                if (!cancelledAtPublish && blocks.any { it.id in ids && it.toolStatus == ToolBlockStatus.RUNNING }) {
                    cancelledAtPublish = true
                    capturedBudget = trace.activeRunBudget!!
                    activeAtPublish = capturedBudget!!.snapshot().concurrentToolsActive
                    job.cancel()
                }
            }

            override suspend fun executeTool(
                name: String, argsJson: String, toolId: String,
                toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
            ): ToolExecutionResult {
                leafCalls++
                return ToolExecutionResult("unexpected dispatch", true)
            }
        }
        job = launch { AgentLoopEngine(host, trace).runAgentLoop(provider(), null) }
        try {
            // join crosses the Engine's real IO hops and waits for cancellation cleanup.
            job.join()
            assertTrue("the test must cancel at the Main dispatch publication", cancelledAtPublish)
            assertEquals("the published call already owns its lease", 1, activeAtPublish)
            assertEquals("cancellation before launch must never enter a leaf", 0, leafCalls)
            assertEquals(0, capturedBudget!!.snapshot().concurrentToolsActive)
        } finally { job.cancelAndJoin() }
    }

    @Test fun `deadline expiring while reads wait refuses the tail without dispatch`() = runTest(dispatcher) {
        val fake = fake()
        val trace = observer()
        val pairEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val entered = mutableListOf<String>()
        var active = 0
        val host = object : AgentLoopHost by fake {
            override suspend fun executeTool(
                name: String, argsJson: String, toolId: String,
                toolBlocks: MutableList<AssistantBlock>, assistantId: String, currentText: String,
            ): ToolExecutionResult {
                entered.add(toolId)
                active++
                if (entered.size == 2) pairEntered.complete(Unit)
                try {
                    release.await()
                    return ToolExecutionResult("result-$toolId", true)
                } finally { active-- }
            }
        }
        val job = launch { AgentLoopEngine(host, trace).runAgentLoop(provider(), null) }
        try {
            pairEntered.await()
            runCurrent()
            val budget = trace.activeRunBudget!!
            assertEquals(ids.take(2), entered)
            fake.budgetNowMs = budget.deadlineMonotonicMs
            release.complete(Unit)
            job.join()
            assertEquals("queued reads must recheck deadline before leaf entry", ids.take(2), entered)
            assertEquals(0, active)
            assertEquals(0, budget.snapshot().concurrentToolsActive)
            assertEquals("no next model request against an expired run", 1, fake.streamRequests.size)
            assertEquals("run_budget_deadline_reached", fake.contextPauses.single().reason)
        } finally { job.cancelAndJoin() }
    }
}
