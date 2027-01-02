package com.rikkaminis.app.ui.chat

import android.content.ContextWrapper
import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.agent.runtime.ToolExecutionAdmission
import com.rikkaminis.app.agent.runtime.ToolSlotAcquisition
import com.rikkaminis.app.data.EnvVarRedactor
import com.rikkaminis.app.tools.AgentTraceRecorder
import com.rikkaminis.app.tools.ToolFailureHook
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Executes the production ChatPromptAndTools entry point, including its real
 * consumeToolCall gate. Missing file_read.path deterministically reaches the
 * real leaf's argument rejection before PRoot or file IO. This verifies call
 * accounting, not successful file IO, permissions, or the full Engine wiring.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RealToolCallBudgetTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun budget() = AgentExecutionBudget(
        startedAtMonotonicMs = 0L,
        deadlineMonotonicMs = 1_000L,
        maxTurns = 10,
        maxProviderAttempts = 10,
        maxToolCalls = 1,
        maxShellCommands = 10,
        maxCompactionCalls = 1,
        maxConcurrentTools = 1,
        maxEstimatedTokens = null,
        monotonicClock = { 0L },
    )

    private class FilesContext(private val dir: File) : ContextWrapper(null) {
        override fun getFilesDir(): File = dir
    }

    /**
     * Same allocation technique as BrowserHistorySnapshotTest: avoid VM
     * construction (Room, routing, session loading) while running its genuine
     * extension function. Install every VM field read by this selected path.
     */
    private fun viewModel(observer: ChatAgentTraceObserver, dir: File): ChatViewModel {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafeField = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null)
        val vm = unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, ChatViewModel::class.java) as ChatViewModel
        fun install(name: String, value: Any) {
            ChatViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
        }
        install("traceObserver", observer)
        install("context", FilesContext(dir))
        install("sessionId", "real-tool-call-budget")
        install("realSessionId", "real-tool-call-budget")
        install("toolFailureHook", ToolFailureHook(writeErrorBlock = { }))
        return vm
    }

    private fun events(file: File): List<JSONObject> =
        file.readLines().filter { it.isNotBlank() }.map { JSONObject(it) }

    private fun toolConsumes(file: File): List<JSONObject> = events(file).filter {
        it.getString("type") == AgentTraceRecorder.TYPE_BUDGET_CONSUME &&
            it.optString("dimension") == AgentTraceRecorder.DIMENSION_TOOL_CALLS
    }

    @Test fun `waiting consumes zero and real leaf dispatch consumes once`() = runTest {
        val budget = budget()
        val admission = ToolExecutionAdmission(budget)
        val traceFile = tmp.newFile("agent-trace.jsonl")
        val observer = ChatAgentTraceObserver(
            traceDirResolver = { tmp.root },
            wallClockMs = { 0L },
            monotonicClockMs = { 0L },
        ).apply {
            activeRunBudget = budget
            activeRunId = "real-budget-run"
            activeTraceTurn = 0
            traceRunFile = traceFile
            agentTraceRecorder.beginRun("real-budget-run", "real-tool-call-budget", "test", "test")
        }
        val vm = viewModel(observer, tmp.root)
        val held = (admission.acquire() as ToolSlotAcquisition.Granted).lease
        // The test has no credential source; restore globals even on failure.
        val priorRepository = EnvVarRedactor.envVarRepository
        val priorAdditionalSecrets = EnvVarRedactor.additionalSecretValues
        EnvVarRedactor.envVarRepository = null
        EnvVarRedactor.additionalSecretValues = null
        var dispatched = false
        val waiting = async {
            val lease = (admission.acquire() as ToolSlotAcquisition.Granted).lease
            try {
                dispatched = true
                lease to vm.executeTool("file_read", "{}", "call-1", mutableListOf(), "assistant", "")
            } finally {
                lease.close()
            }
        }
        try {
            runCurrent()
            assertFalse("a slot waiter must not reach the production executeTool", dispatched)
            assertFalse(waiting.isCompleted)
            assertEquals(0, budget.snapshot().toolCallsUsed)
            assertTrue(toolConsumes(traceFile).isEmpty())
            assertTrue(events(traceFile).none { it.getString("type") == AgentTraceRecorder.TYPE_TOOL_CALL })

            held.close()
            val (completedLease, result) = waiting.await()
            assertTrue(dispatched)
            assertFalse(result.success)
            assertEquals("Error: 'path' is required", result.output)
            assertEquals(1, budget.snapshot().toolCallsUsed)
            assertEquals(0, budget.snapshot().concurrentToolsActive)
            val consume = toolConsumes(traceFile).single()
            assertEquals(1, consume.getInt("consumed"))
            assertEquals(0, consume.getInt("remaining"))
            assertEquals(1, consume.getInt("total"))
            assertEquals(1, events(traceFile).count { it.getString("type") == AgentTraceRecorder.TYPE_TOOL_CALL })
            val leafResult = events(traceFile).single { it.getString("type") == AgentTraceRecorder.TYPE_TOOL_RESULT }
            assertEquals("call-1", leafResult.getString("tool_id"))
            assertEquals("Error: 'path' is required", leafResult.getString("output"))

            held.close()
            completedLease.close()
            assertEquals(1, budget.snapshot().toolCallsUsed)
            assertEquals(1, toolConsumes(traceFile).size)
            assertEquals(0, budget.snapshot().concurrentToolsActive)

            val nextLease = (admission.acquire() as ToolSlotAcquisition.Granted).lease
            val denied = try {
                vm.executeTool("file_read", "{}", "call-2", mutableListOf(), "assistant", "")
            } finally {
                nextLease.close()
            }
            assertFalse(denied.success)
            assertEquals("Error: Agent budget exhausted (tool_calls)", denied.output)
            assertEquals("tool_call_limit", observer.t7BudgetStopReason)
            assertEquals(1, budget.snapshot().toolCallsUsed)
            assertEquals(0, budget.snapshot().concurrentToolsActive)
            assertEquals(1, toolConsumes(traceFile).size)
            val refusal = events(traceFile).single {
                it.getString("type") == AgentTraceRecorder.TYPE_BUDGET_REFUSE &&
                    it.optString("dimension") == AgentTraceRecorder.DIMENSION_TOOL_CALLS
            }
            assertEquals(AgentTraceRecorder.REFUSE_BUDGET_EXHAUSTED, refusal.getString("reason"))
            assertEquals(1, events(traceFile).count { it.getString("type") == AgentTraceRecorder.TYPE_TOOL_RESULT })
        } finally {
            try {
                waiting.cancelAndJoin()
            } finally {
                held.close()
                EnvVarRedactor.envVarRepository = priorRepository
                EnvVarRedactor.additionalSecretValues = priorAdditionalSecrets
            }
        }
    }
}
