package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [deep-audit-1016 5a] The shell-command budget gate must terminate the run the
 * same way the tool-call gate does.
 *
 * Before this fix the two gates in `ChatPromptAndTools.executeTool` were
 * asymmetric: `dimension.tool_calls` exhaustion set the terminal
 * `t7BudgetStopReason` + told the reducer to leave the running state, while
 * `dimension.shell_commands` exhaustion only returned an error string. A run
 * that died on the shell budget therefore had no terminal reason: it was
 * recorded as a normal completion (`SUCCEEDED` / `COMPLETED`), the user saw
 * "answered" instead of "budget exhausted", and `AgentRunReducer` never left
 * `EXECUTING_TOOLS`.
 *
 * Every refusal must reach the persisted pause descriptor and terminal trace.
 *
 * The probe is a pure function of the source text (see the negative controls),
 * so it also runs against the pre-fix tree in the branch's differential closure.
 */
class ShellBudgetStopSymmetryTest {

    private val toolsPath =
        "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatPromptAndTools.kt"
    private val enginePath =
        "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/AgentLoopEngine.kt"

    @Test
    fun `the shell budget gate terminates the run like the tool-call gate`() {
        val src = readRepoFile(toolsPath)
        val gates = collectBudgetGates(src)

        // Self-check: both gates must be found, otherwise "every gate is
        // terminal" would hold vacuously on a mutated/pre-fix file.
        assertEquals(
            "expected the tool_calls + shell_commands gates",
            listOf("shell_commands", "tool_calls"),
            gates.map { it.dimension }.sorted(),
        )
        gates.forEach {
            assertTrue(
                "${it.dimension} gate at line ${it.line} is not terminal: " +
                    "the run would be recorded as a normal completion",
                it.setsStopReason,
            )
            assertTrue(
                "${it.dimension} gate does not move the reducer off the running state",
                it.reducesInterrupted,
            )
            assertEquals(
                "${it.dimension} gate must keep returning an explicit error to the LLM " +
                    "(not a silent failure)",
                true,
                it.returnsExplicitError,
            )
        }
    }

    @Test
    fun `the shell reason stays out of the four loop gates and child deadline helper`() {
        assertEngineBudgetSites(readRepoFile(enginePath))
        assertEquals(
            "the shell budget reason must be assigned exactly once",
            1,
            Regex("t7BudgetStopReason = \"shell_command_limit\"").findAll(readRepoFile(toolsPath)).count(),
        )
    }

    @Test
    fun `negative control - engine shell copy or missing child deadline reason is rejected`() {
        val src = readRepoFile(enginePath)
        val helperStart = src.indexOf("    private fun recordChildDeadlineReached() {")
        assertTrue("child deadline helper missing", helperStart >= 0)
        val reason = "traceObserver.t7BudgetStopReason = \"deadline_reached\""
        val reasonAt = src.indexOf(reason, helperStart)
        assertTrue("child deadline assignment missing", reasonAt > helperStart)
        for (replacement in listOf("", "traceObserver.t7BudgetStopReason = \"shell_command_limit\"")) {
            val mutated = src.replaceRange(reasonAt, reasonAt + reason.length, replacement)
            var rejected = false
            try {
                assertEngineBudgetSites(mutated)
            } catch (_: AssertionError) {
                rejected = true
            }
            assertTrue("the changed child deadline assignment must be rejected", rejected)
        }
    }

    private fun assertEngineBudgetSites(engine: String) {
        // AgentLoopBudgetStopExitTest still inspects the four loop gates with
        // breaks. The new operation-level child deadline callback is a fifth
        // assignment outside those loops, and must not become a shell gate.
        val helperStart = engine.indexOf("    private fun recordChildDeadlineReached() {")
        val helperEnd = engine.indexOf("    private suspend fun executeWithinChildDeadline(", helperStart)
        assertTrue("the separate child deadline callback must exist", helperStart >= 0 && helperEnd > helperStart)
        val helper = engine.substring(helperStart, helperEnd)
        val assignments = Regex("""\bt7BudgetStopReason\s*=(?!=)\s*(?!null\b)\S[^\n]*""")
        assertEquals("the child deadline callback has one terminal reason", 1, assignments.findAll(helper).count())
        assertTrue("the callback only records a deadline",
            helper.contains("traceObserver.t7BudgetStopReason = \"deadline_reached\""))
        assertTrue("the callback must also move the reducer out of execution",
            helper.contains("traceObserver.t7Reduce(AgentRunEvent.DeadlineReached())"))
        val loopSource = engine.removeRange(helperStart, helperEnd)
        assertEquals("the four original loop gates remain pinned", 4, assignments.findAll(loopSource).count())
        assertEquals("the shell budget reason must not be assigned in AgentLoopEngine", 0,
            Regex("t7BudgetStopReason = \"shell_command_limit\"").findAll(engine).count())
    }

    @Test
    fun `the shell budget reason reaches the persisted pause and trace`() {
        val engine = readRepoFile(enginePath)
        assertTrue(engine.contains("reason = RUN_BUDGET + reason"))
        assertTrue(engine.contains("budgetStop != null -> budgetStop"))
        assertTrue(engine.contains("host.pauseForContext(descriptor)"))
        assertTrue(engine.contains("error = \"context_paused:\${descriptor.reason}\""))
        assertTrue(engine.contains("AgentTerminalReason.RUN_BUDGET_EXHAUSTED"))
    }

    // ── negative controls ────────────────────────────────────────────────

    @Test
    fun `negative control - a gate that only returns an error is rejected`() {
        val src = readRepoFile(toolsPath)
        val mutated = src.replace(
            "        traceObserver.t7BudgetStopReason = \"shell_command_limit\"\n" +
                "        traceObserver.t7Reduce(AgentRunEvent.ProcessInterrupted(" +
                "\"budget_exhausted(shell_commands)\"))\n",
            "",
        )
        assertTrue("mutation must change the source", mutated != src)
        val gates = collectBudgetGates(mutated)
        assertEquals(2, gates.size)
        assertTrue(
            "the pre-fix shape (error without a terminal reason) must be flagged",
            gates.any { !it.setsStopReason },
        )
    }

    @Test
    fun `negative control - a terminal reason without the reducer signal is rejected`() {
        val src = readRepoFile(toolsPath)
        val mutated = src.replace(
            "        traceObserver.t7Reduce(AgentRunEvent.ProcessInterrupted(" +
                "\"budget_exhausted(shell_commands)\"))\n",
            "",
        )
        assertTrue("mutation must change the source", mutated != src)
        val gates = collectBudgetGates(mutated)
        assertTrue(
            "a stop reason without the reducer transition must be flagged",
            gates.any { !it.reducesInterrupted },
        )
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private fun readRepoFile(relative: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: error("user.dir unset"))
        while (dir != null) {
            val f = java.io.File(dir, relative)
            if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw java.io.FileNotFoundException(
            "$relative not found from user.dir=${System.getProperty("user.dir")}",
        )
    }
}

/** One budget gate in `ChatPromptAndTools.executeTool`, and how it terminates. */
internal data class BudgetGate(
    val dimension: String,
    val line: Int,
    val setsStopReason: Boolean,
    val reducesInterrupted: Boolean,
    val returnsExplicitError: Boolean,
)

/**
 * Finds every RUN-LEVEL `t7ConsumeAndTrace(DIMENSION_…)` budget gate in
 * [toolsSrc] and reports the terminating signals present in its `if (!…) { … }`
 * body.
 *
 * Dispatch-level refusals are excluded BY POSITION, not by class name: every
 * budget gate inside `ChatViewModel.executeSpawnAgentTool` guards a dispatch
 * that fails as a tool result while the RUN keeps going (setting
 * `t7BudgetStopReason` there would end the parent run because a sub-agent ran
 * out of attempts). The old filter matched a `SubagentBudgetExhaustedException`
 * token; after the dispatch rework (`rework/spawn-agent-as-real-session`) that
 * type is gone and the refusal is a plain failed `ToolExecutionResult`, so a
 * token-shaped filter silently reclassified the dispatch gates as run-level.
 * The function-region test pins the decision and survives renames. Those gates
 * are pinned by `SubagentBudgetGateTest`; this collector is about the gates
 * that terminate the run, and only those may — indeed must — set a stop reason.
 */
internal fun collectBudgetGates(toolsSrc: String): List<BudgetGate> {
    val lines = toolsSrc.split("\n")
    // Region of the sub-agent dispatch: its budget gates refuse a TOOL, not the
    // run (see the KDoc above). Computed from the source shape so a rename of
    // the refusal type cannot turn them into run-level gates again.
    val dispatchStart = lines.indexOfFirst {
        it.startsWith("internal suspend fun ChatViewModel.executeSpawnAgentTool(")
    }
    var dispatchEnd = lines.size
    if (dispatchStart >= 0) {
        for (k in dispatchStart + 1 until lines.size) {
            val l = lines[k]
            if (l.startsWith("@") || l.startsWith("internal ") || l.startsWith("private ") ||
                l.startsWith("public ") || l.startsWith("fun ")
            ) {
                dispatchEnd = k
                break
            }
        }
    }
    val out = mutableListOf<BudgetGate>()
    lines.forEachIndexed { i, line ->
        val dim = Regex("DIMENSION_([A-Z_]+)").find(line) ?: return@forEachIndexed
        if (!line.contains("t7ConsumeAndTrace")) return@forEachIndexed
        val dimension = dim.groupValues[1].lowercase()
        // The gate body is the following lines until the block closes.
        var depth = 0
        val body = StringBuilder()
        var j = i
        while (j < lines.size) {
            val l = lines[j]
            body.append(l).append('\n')
            depth += l.count { it == '{' } - l.count { it == '}' }
            if (j > i && depth <= 0) break
            j++
        }
        val text = body.toString()
        // Not a run-level gate when it lives in the dispatch function — see the
        // KDoc above (position-based, survives renames).
        if (dispatchStart >= 0 && i in dispatchStart until dispatchEnd) return@forEachIndexed
        out += BudgetGate(
            dimension = dimension,
            line = i + 1,
            setsStopReason = text.contains("t7BudgetStopReason = "),
            reducesInterrupted = text.contains("t7Reduce(AgentRunEvent.ProcessInterrupted("),
            returnsExplicitError = text.contains("return ToolExecutionResult(\"Error: Agent budget exhausted"),
        )
    }
    return out
}
