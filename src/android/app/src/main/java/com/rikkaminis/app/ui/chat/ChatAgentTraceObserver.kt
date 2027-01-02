package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.agent.runtime.AgentRunEvent
import com.rikkaminis.app.agent.runtime.AgentRunPhase
import com.rikkaminis.app.agent.runtime.AgentRunReducer
import com.rikkaminis.app.agent.runtime.AgentRunState
import com.rikkaminis.app.agent.runtime.AgentRunTransition
import com.rikkaminis.app.agent.runtime.traceName
import com.rikkaminis.app.agent.runtime.AgentTerminal
import com.rikkaminis.app.agent.runtime.AgentTerminalReason
import com.rikkaminis.app.agent.runtime.BudgetDecision
import com.rikkaminis.app.agent.runtime.BudgetExhaustedReason
import com.rikkaminis.app.agent.runtime.BudgetSnapshot
import com.rikkaminis.app.tools.AgentTraceRecorder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * FE-5 route C (step 1): T7/T9 agent-run observation layer extracted from
 * ChatViewModel. This class owns, verbatim, what used to be scattered VM
 * state + methods:
 *
 *  - T9 trace file management ([traceRunFile], [newTraceFile],
 *    [retainTraceFiles], [appendTraceLine]) — one JSONL file per run.
 *  - T7-A advisory budget consume/trace ([t7ConsumeAndTrace],
 *    [t7Remaining], [t7Total]).
 *  - T7-A observation state ([activeRunId], [activeRunBudget],
 *    [t7ObservedPhase], [t7BudgetStopReason]) + tolerant trace wrappers
 *    ([t7State], [t7Retry]).
 *  - T7-B resource lease wrappers ([t7ResourceAcquire],
 *    [t7ResourceRelease]) and unified run finalization ([t7EndRun]).
 *  - T7-D bypass-verification reducer ([t7Reduce], [t7ReducerState]).
 *  - [activeTraceTurn] — current loop turn index, read by executeTool so
 *    tool events carry the turn they belong to.
 *
 * Pure JVM concerns only: no Android framework imports (the session-scoped
 * trace directory is injected as [traceDirResolver], the wall/monotonic
 * clocks as [wallClockMs]/[monotonicClockMs], and the reducer-rejection
 * logger as [warn]). Behavior is verbatim-identical to the former VM
 * members, including the "trace failures never break the agent loop"
 * invariant.
 *
 * Concurrency: same as when these fields lived on the VM — the fields are
 * @Volatile and touched from the loop coroutine (plus Main hops for
 * cross-function events like compactAll / cancelStream). No new
 * synchronization is introduced by the move.
 */
internal class ChatAgentTraceObserver(
    private val traceDirResolver: (sessionId: String) -> File?,
    private val wallClockMs: () -> Long = System::currentTimeMillis,
    private val monotonicClockMs: () -> Long = System::nanoTime,
    private val warn: (String, String) -> Unit = { _, _ -> },
) {
    // Late resource release and t7EndRun must stay with the captured run, not the VM's next claim.
    internal fun forNewRun() = ChatAgentTraceObserver(traceDirResolver, wallClockMs, monotonicClockMs, warn)

    internal val toolTurnStop = ToolTurnStop()

    /** T9: trace recorder, sunk into [appendTraceLine]. */
    internal val agentTraceRecorder =
        AgentTraceRecorder(appendLine = { line -> appendTraceLine(line) })

    /**
     * Host-side state backing [agentTraceRecorder]:
     *  - [traceRunFile] — the file of the run currently being recorded
     *    (null when no run is active). Captured at runAgentLoop entry so
     *    every event of one run lands in the same file even though the
     *    recorder's sink is a stateless callback.
     *  - [activeTraceTurn] — current loop turn index, read by executeTool so
     *    tool events carry the turn they belong to.
     */
    @Volatile
    internal var traceRunFile: File? = null

    @Volatile
    internal var activeTraceTurn = -1

    /**
     * T7: Agent Run 观察状态（T7-A 阶段只接入 trace，不改变行为）。
     *
     *  - [activeRunId] — 本轮 run 的唯一标识（T1 runId 语义；T7-A 阶段用
     *    局部 UUID，T7-B 接 SessionSlotController 后替换为槽位 runId）。
     *  - [activeRunBudget] — 本轮 run 的观察预算（advisory）：各计数
     *    consume 并在 trace 里记录 budget_consume / budget_refuse，但
     *    **不阻断任何行为**（T7-C 才启用 deadline/计数预算的 enforced 语义）。
     */
    @Volatile
    internal var activeRunId: String? = null

    @Volatile
    internal var activeRunBudget: AgentExecutionBudget? = null

    /**
     * T7-C: 本轮 run 因预算耗尽（deadline / 计数上限）而中断的原因。
     * 由调用点（turn/provider/tool/shell 循环）在 Denied 时设置，
     * runAgentLoop 出口据此选择显式终态（BudgetExhausted 不是静默失败）。
     */
    @Volatile
    internal var t7BudgetStopReason: String? = null

    /**
     * T7-A: 观察用当前 phase（schema 枚举字符串）。仅用于让 UserCancelled /
     * 中断等"任意阶段可达"的事件有准确的 from；不是状态机单一事实源
     * （T7-D 才接 reducer）。
     */
    @Volatile
    internal var t7ObservedPhase: String? = null

    /**
     * T7-D: 终态 reducer 旁路验证状态 —— 类级持有，使 compactAll /
     * cancelStream / executeTool 等独立函数也能发事件（null = 无活跃 run）。
     * 只在 runAgentLoop 生命周期内非 null：入口初始化为 IDLE，
     * t7EndRun 落终态后置 null。
     */
    @Volatile
    internal var t7ReducerState: AgentRunState? = null

    /**
     * T7-D: 把 AgentRun 事件发给 T5 状态机（旁路验证）。reducer 拒绝时只
     * 记录日志，不改生产行为；无活跃 run 时 no-op。
     *
     * Returns the transition so [t7EndRun] can see whether its own
     * `RunFinalized` was refused (R8-B C-04) without re-running the reducer.
     * Callers that only care about the side effect keep ignoring the value.
     */
    internal fun t7Reduce(event: AgentRunEvent): AgentRunTransition? {
        val state = t7ReducerState ?: return null
        return when (val r = AgentRunReducer.reduce(state, event)) {
            is AgentRunTransition.Accepted -> {
                if (r.changed) t7ReducerState = r.state
                r
            }
            is AgentRunTransition.Rejected -> {
                // [SYMPTOM-A F-A2a] Say what this actually is: a SHADOW reducer
                // declining a verdict. `t7Reduce` never writes state on Rejected and
                // never touches control flow — the run has already returned
                // normally by the time this prints. The old wording ("reducer
                // REJECTED <event>") read like "the turn failed to finish" and
                // misled a triage pass on 10-29 (12 rejections that day, 20% of
                // runs; the run itself was fine every time).
                //
                // Still on the `warn` channel: the injected logger is
                // `warn: (String, String) -> Unit` (constructor above) and has no
                // info slot. Adding one would touch every assembly point (and the
                // constructor-arity assertions some tests rely on) for a log
                // level — device-proportion says no. Downgrading to info is
                // therefore REGISTERED, NOT FIXED; it needs a new injection slot.
                warn(
                    "ChatVMStream",
                    "T7-D shadow reducer declined ${event.traceName()} (non-controlling; " +
                        "no state or control-flow change): ${r.rejection.message}",
                )
                r
            }
        }
    }

    /**
     * T9: persist one trace line into the run's trace file. The file is
     * captured once at runAgentLoop entry ([newTraceFile]) so a single run
     * never fragments across files. Failures are swallowed — tracing must
     * never break the agent loop.
     */
    internal fun appendTraceLine(line: String) {
        runCatching {
            val file = traceRunFile ?: return
            file.appendText("$line\n")
        }
    }

    internal fun t7ConsumeAndTrace(
        dimension: String,
        consume: (AgentExecutionBudget) -> BudgetDecision,
    ): Boolean = t7ConsumeRefusal(dimension, consume) == null

    /** Preserve the exact decision: a deadline may expire during request preparation. */
    internal fun t7ConsumeRefusal(
        dimension: String,
        consume: (AgentExecutionBudget) -> BudgetDecision,
    ): BudgetExhaustedReason? {
        val budget = activeRunBudget ?: return null
        // consume 本身是纯逻辑（计数 + 决策），不包 runCatching —— 预算状态
        // 变化不因 trace 失败而丢失；trace 记录单独包 runCatching。
        val decision = consume(budget)
        return when (decision) {
            is BudgetDecision.Allowed -> {
                runCatching {
                    val snap = budget.snapshot()
                    agentTraceRecorder.budgetConsume(
                        dimension = dimension,
                        consumed = 1,
                        remaining = t7Remaining(dimension, snap),
                        total = t7Total(dimension, budget),
                    )
                }
                null
            }
            is BudgetDecision.Denied -> {
                val deniedReason = decision.reason  // smart-cast to Denied
                runCatching {
                    agentTraceRecorder.budgetRefuse(
                        dimension = dimension,
                        requested = 1,
                        remaining = t7Remaining(dimension, budget.snapshot()),
                        reason = when (deniedReason) {
                            BudgetExhaustedReason.TURN_LIMIT,
                            BudgetExhaustedReason.PROVIDER_ATTEMPT_LIMIT,
                            BudgetExhaustedReason.TOOL_CALL_LIMIT,
                            BudgetExhaustedReason.SHELL_COMMAND_LIMIT,
                            BudgetExhaustedReason.COMPACTION_CALL_LIMIT,
                            BudgetExhaustedReason.CONCURRENT_TOOLS_LIMIT,
                            BudgetExhaustedReason.TOKEN_BUDGET_EXCEEDED -> AgentTraceRecorder.REFUSE_BUDGET_EXHAUSTED
                            BudgetExhaustedReason.DEADLINE_EXPIRED -> AgentTraceRecorder.REFUSE_DEADLINE_REACHED
                        },
                    )
                }
                deniedReason
            }
        }
    }

    internal fun t7Remaining(dimension: String, snap: BudgetSnapshot): Int =
        t7RemainingOf(dimension, snap, activeRunBudget)

    /**
     * [fix/runtime-limits-audit] Remaining is derived from THIS run's budget
     * (the same object the consumption came from), NOT a live prefs re-read.
     * The engine snapshots limits at runAgentLoop entry; a mid-run settings
     * change must not make remaining jump or go negative on subsequent
     * trace events (the run keeps the budget it started with — same
     * rationale as the banner numbers).
     */
    private fun t7RemainingOf(dimension: String, snap: BudgetSnapshot, budget: AgentExecutionBudget?): Int {
        val total = budget?.let { t7Total(dimension, it) }
            // No budget (JVM test path / pre-prime) → fall back to the live
            // prefs value, which reads as the defaults in that context.
            ?: t7TotalOf(dimension)
        return when (dimension) {
            AgentTraceRecorder.DIMENSION_TURNS -> total - snap.turnsUsed
            AgentTraceRecorder.DIMENSION_PROVIDER_ATTEMPTS -> total - snap.providerAttemptsUsed
            AgentTraceRecorder.DIMENSION_TOOL_CALLS -> total - snap.toolCallsUsed
            AgentTraceRecorder.DIMENSION_SHELL_COMMANDS -> total - snap.shellCommandsUsed
            AgentTraceRecorder.DIMENSION_COMPACTION_CALLS -> total - snap.compactionCallsUsed
            AgentTraceRecorder.DIMENSION_CONCURRENT_TOOLS -> total - snap.concurrentToolsActive
            else -> 0
        }
    }

    /** [feat/runtime-limits-panel] Live prefs limit — fallback only (no active budget). */
    private fun t7TotalOf(dimension: String): Int = when (dimension) {
        AgentTraceRecorder.DIMENSION_TURNS -> com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxTurns()
        AgentTraceRecorder.DIMENSION_PROVIDER_ATTEMPTS -> com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxProviderAttempts()
        AgentTraceRecorder.DIMENSION_TOOL_CALLS -> com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxToolCalls()
        AgentTraceRecorder.DIMENSION_SHELL_COMMANDS -> com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxShellCommands()
        AgentTraceRecorder.DIMENSION_COMPACTION_CALLS -> com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxCompactionCalls()
        AgentTraceRecorder.DIMENSION_CONCURRENT_TOOLS -> com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.maxConcurrentTools()
        else -> 0
    }

    internal fun t7Total(dimension: String, budget: AgentExecutionBudget): Int = when (dimension) {
        AgentTraceRecorder.DIMENSION_TURNS -> budget.maxTurns
        AgentTraceRecorder.DIMENSION_PROVIDER_ATTEMPTS -> budget.maxProviderAttempts
        AgentTraceRecorder.DIMENSION_TOOL_CALLS -> budget.maxToolCalls
        AgentTraceRecorder.DIMENSION_SHELL_COMMANDS -> budget.maxShellCommands
        AgentTraceRecorder.DIMENSION_COMPACTION_CALLS -> budget.maxCompactionCalls
        AgentTraceRecorder.DIMENSION_CONCURRENT_TOOLS -> budget.maxConcurrentTools
        else -> 0
    }

    /**
     * T7-A: stateTransition 的容错封装 —— trace 观察失败不影响主执行。
     * 同时维护 [t7ObservedPhase] 供"任意阶段可达"事件（UserCancelled 等）
     * 作为准确的 from。
     */
    internal fun t7State(from: String, to: String, reason: String?) {
        runCatching { agentTraceRecorder.stateTransition(from, to, reason) }
        t7ObservedPhase = to
    }

    /**
     * T7-A: retryDecision 的容错封装 —— 记录 T3 重试策略的观察结果。
     */
    internal fun t7Retry(
        operationType: String,
        operationName: String?,
        safetyLevel: String?,
        outcome: String?,
        reason: String?,
        attempt: Int?,
        maxAttempts: Int?,
        willRetry: Boolean?,
    ) {
        runCatching {
            agentTraceRecorder.retryDecision(
                operationType = operationType,
                operationName = operationName,
                safetyLevel = safetyLevel,
                outcome = outcome,
                reason = reason,
                attempt = attempt,
                maxAttempts = maxAttempts,
                willRetry = willRetry,
            )
        }
    }

    /**
     * T7-B: 资源 lease 的容错封装，只记录 resource_acquire，不改变预算。
     * resourceType 用 AgentTraceRecorder 的
     * RESOURCE_* 常量；leaseToken 用 runId + 资源前缀保证唯一。
     * 观察失败不影响主执行。
     */
    internal fun t7ResourceAcquire(
        resourceType: String,
        resourceId: String,
        leaseToken: String,
    ) {
        runCatching { agentTraceRecorder.resourceAcquire(resourceType, resourceId, leaseToken) }
    }

    /**
     * T7-B: 资源 lease 释放的容错封装，只记录 resource_release，不改变预算。
     * releasedBy 用 AgentTraceRecorder 的 RELEASED_*
     * 常量，供审计判断释放原因（normal/cancel/finalize/error/timeout）。
     */
    internal fun t7ResourceRelease(
        resourceType: String,
        resourceId: String,
        leaseToken: String,
        releasedBy: String,
    ) {
        runCatching { agentTraceRecorder.resourceRelease(resourceType, resourceId, leaseToken, releasedBy) }
    }

    /** Admission has already made its decision against the captured run budget. */
    internal fun t7ToolAdmissionRefused(budget: AgentExecutionBudget, reason: BudgetExhaustedReason) {
        val expired = reason == BudgetExhaustedReason.DEADLINE_EXPIRED
        t7BudgetStopReason = if (expired) "deadline_reached" else "concurrent_tools_limit"
        runCatching {
            agentTraceRecorder.budgetRefuse(
                dimension = AgentTraceRecorder.DIMENSION_CONCURRENT_TOOLS,
                requested = 1,
                remaining = budget.remaining().concurrentToolSlotsRemaining,
                reason = if (expired) AgentTraceRecorder.REFUSE_DEADLINE_REACHED
                    else AgentTraceRecorder.REFUSE_BUDGET_EXHAUSTED,
            )
        }
        t7Reduce(AgentRunEvent.ProcessInterrupted("budget_exhausted($t7BudgetStopReason)"))
    }

    /**
     * T7-B: 统一终态收尾 —— 写 2.0 trace_end（terminal state + budget 终态
     * 快照），并清空本轮观察上下文。幂等：trace 侧由 recorder 的 terminal
     * 去重保证只写一次；本函数对 null budget 安全（观察未启动时 no-op）。
     */
    internal fun t7EndRun(
        terminal: AgentTerminal,
        reason: AgentTerminalReason?,
        durationMs: Long,
        error: String? = null,
    ) {
        val budget = activeRunBudget
        val runId = activeRunId
        // [T-terminate-before-finalize] Route the state into FINALIZING before
        // RunFinalized: the reducer rejects RunFinalized from any running phase,
        // and the cancel/exception exits of runAgentLoop reach here without a
        // pre-emitted termination event (only user_stop / switch_model send
        // UserCancelled upstream - everything else lands mid-CALLING_MODEL).
        // Reducer tolerates duplicates as no-op in FINALIZING, so this is safe
        // when the state is already FINALIZING. [backlog item 15]
        when (terminal) {
            AgentTerminal.CANCELLED ->
                t7Reduce(AgentRunEvent.UserCancelled(error ?: reason?.name ?: "cancelled"))
            AgentTerminal.FAILED, AgentTerminal.INTERRUPTED ->
                t7Reduce(AgentRunEvent.ProcessInterrupted(error ?: reason?.name ?: "run end"))
            AgentTerminal.SUCCEEDED -> {
                // WorkCompleted already routes the state to FINALIZING; no
                // pre-emission needed here.
            }
        }
        // T7-D: 终态 reducer —— RunFinalized 只产生一次终态（reducer 幂等保护）
        //
        // [R8-B C-04] The trace must not stamp a terminal the state machine
        // REFUSED. `terminal` comes from AgentLoopExitDecision (the loop's own
        // verdict), while the reducer knows things the loop does not: an
        // outcome-unknown tool result or a required persistence failure makes
        // SUCCEEDED illegal (SUCCEED_WITH_UNKNOWN_TOOL /
        // SUCCEED_WITH_PERSISTENCE_FAILURE). Until this check the rejection was
        // logged and the trace file still said `"terminal_state":"Succeeded"` —
        // the one artifact an auditor reads was contradicting the invariant.
        //
        // SCOPE: trace output only. The run has already finished; `terminal`, the
        // returned value, the loop's control flow and the reducer's own state are
        // all untouched — we merely record what the state machine actually
        // accepted. When no reducer state exists (JVM/no-run path) the loop's
        // verdict is the only evidence there is and is written as-is.
        val finalizeTransition = t7Reduce(
            AgentRunEvent.RunFinalized(
                terminal = terminal,
                reason = reason,
            )
        )
        val refusal = finalizeTransition as? AgentRunTransition.Rejected
        val recorded = if (refusal != null) downgradedTerminal(terminal) else terminal
        val recordedReason = if (refusal != null) {
            AgentTerminalReason.EXECUTION_FAILED
        } else {
            reason
        }
        val recordedError = if (refusal != null) {
            listOfNotNull(
                error,
                "trace terminal downgraded from ${t7TerminalSchema(terminal)}: " +
                    refusal.rejection.message,
            ).joinToString(" | ")
        } else {
            error
        }
        runCatching {
            // T7-B: session slot lease 释放 —— 任何终态路径都在这里 release，
            // 与 runAgentLoop 入口的 acquire 配对（lease 平衡可被审计）。
            runId?.let { rid ->
                t7ResourceRelease(
                    resourceType = AgentTraceRecorder.RESOURCE_SESSION_SLOT,
                    resourceId = releaseSessionId,
                    leaseToken = "slot-$rid",
                    releasedBy = when (terminal) {
                        AgentTerminal.SUCCEEDED -> AgentTraceRecorder.RELEASED_NORMAL
                        AgentTerminal.CANCELLED -> AgentTraceRecorder.RELEASED_CANCEL
                        AgentTerminal.INTERRUPTED -> AgentTraceRecorder.RELEASED_RECOVERY
                        AgentTerminal.FAILED -> AgentTraceRecorder.RELEASED_ERROR
                    },
                )
            }
            val snap = budget?.snapshot()
            agentTraceRecorder.endRun(
                terminalState = t7TerminalSchema(recorded),
                terminalReason = t7TerminalReasonSchema(recordedReason),
                durationMs = durationMs,
                totalProviderAttempts = snap?.providerAttemptsUsed,
                totalToolCalls = snap?.toolCallsUsed,
                totalShellCommands = snap?.shellCommandsUsed,
                totalCompactions = snap?.compactionCallsUsed,
                budgetFinalJson = snap?.let { t7BudgetSnapshotJson(it) },
                leasesRemaining = 0,
                error = recordedError,
            )
        }
        toolTurnStop.retire()
        activeRunBudget = null
        activeRunId = null
        t7ObservedPhase = null
        t7BudgetStopReason = null
        t7ReducerState = null  // T7-D: run 结束，状态机清理
    }

    /**
     * T7-B: session id used for the session-slot lease release events. The
     * observer itself is session-agnostic (the VM re-points it on session
     * switch); the loop sets this at run start so release events carry the
     * same id the acquire used even if the active session changed mid-run.
     */
    @Volatile
    internal var releaseSessionId: String = ""

    /**
     * T9: allocate the trace file for a new run:
     * `minis-sessions/<sid>/workspace/.traces/agent-<stamp>.jsonl`.
     * Collision-safe (appends -2/-3…) and applies a simple retention cap
     * (oldest files pruned beyond [MAX_TRACE_FILES_PER_SESSION]) so a chatty
     * session can't accumulate unbounded trace data.
     */
    internal fun newTraceFile(sessionId: String): File? {
        return runCatching {
            val stamps = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
            val baseName = "agent-${stamps.format(Date())}"
            val dir = traceDirResolver(sessionId)
                ?: return null
            dir.mkdirs()
            var file = File(dir, "$baseName.jsonl")
            var n = 2
            while (file.exists()) {
                file = File(dir, "$baseName-$n.jsonl")
                n++
            }
            // Allocate the file now so its timestamp marks it as the newest —
            // retention (which prunes oldest FIRST) then never kills the file
            // we are about to write into.
            file.createNewFile()
            retainTraceFiles(dir)
            file
        }.getOrNull()
    }

    /** Keep at most [MAX_TRACE_FILES_PER_SESSION] files in [dir], oldest first. */
    internal fun retainTraceFiles(dir: File) {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jsonl") }
                ?.sortedBy { it.lastModified() }?.toMutableList() ?: return
            while (files.size > MAX_TRACE_FILES_PER_SESSION) {
                files.removeAt(0).delete()
            }
        }
    }

    companion object {
        /** T9: trace retention cap per session (oldest pruned first). */
        const val MAX_TRACE_FILES_PER_SESSION = 20

        // ── T7-A: 观察预算默认上限（advisory 观察用，不阻断任何行为）──
        // 这些数字只用于 trace 记录当前消耗进度（budget_consume/refuse 事件），
        // 不改变生产行为；T7-C 接入 enforced 模式前由 T4-B/T10 依据真实基线校准。
        // [fix/budget-stop-silent-exit] provider attempts 64→128：真实长任务基线
        // （2026-09-07 field log：28 分钟 agent 会话烧满 64 次，任务仍在中途）
        // 证明 64 在 enforced 语义下会截断合法长任务。128 = 2× 观测到的真实峰值。
        // [fix/budget-stop-banner] 用户实测 128 也会撞墙（超长 agent 会话）——
        // 但 Resume 语义保证无损续跑，撞墙从"静默死"变成"分节"。预算不追着极端
        // 长任务无限抬（防失控循环烧 token），横幅数字引用本常量（Banner mirror）。
        // [feat/runtime-limits-panel] 这些常量降级为 DEFAULT：运行时真值来自
        // AgentRuntimeLimitsPrefs（Settings → Agent Runtime → Runtime Limits），
        // 引擎在 runAgentLoop 入口构造 AgentExecutionBudget 时读取；未 prime 的
        // JVM 测试路径仍命中这些默认值（prime 未跑时 prefs 读数即默认）。
        // [2026-09-09 user decision] 统一抬到 256（turns/provider/tool/shell）+ 120min
        // deadline：128/60 仍会撞墙（Resume 无损但中断频繁），默认值与用户运行时
        // 配置对齐（runtime.max* 与 runDeadlineMinutes 同一批调高）。
        internal const val T7_OBSERVE_MAX_TURNS = 256
        internal const val T7_OBSERVE_MAX_PROVIDER_ATTEMPTS = 256
        internal const val T7_OBSERVE_MAX_TOOL_CALLS = 256
        internal const val T7_OBSERVE_MAX_SHELL_COMMANDS = 256
        internal const val T7_OBSERVE_MAX_COMPACTION_CALLS = 8
        internal const val T7_OBSERVE_MAX_CONCURRENT_TOOLS = 4
        /** 观察 deadline：120 分钟单调时间（advisory，不阻断）。 */
        internal const val T7_OBSERVE_DEADLINE_MS = 120L * 60L * 1000L

        /**
         * T7-A: 把 [AgentRunPhase] 映射为 trace schema v2 的 state_transition
         * 枚举字符串（驼峰，如 "CallingModel"）。schema 枚举见
         * docs/stability/trace-schema-v2.md —— 不能用 `.name`（全大写）。
         * internal companion 纯函数（无实例依赖），供 JVM 测试直接断言。
         */
        internal fun t7PhaseSchema(phase: AgentRunPhase): String = when (phase) {
            AgentRunPhase.IDLE -> "Idle"
            AgentRunPhase.PREPARING -> "Preparing"
            AgentRunPhase.CALLING_MODEL -> "CallingModel"
            AgentRunPhase.EXECUTING_TOOLS -> "ExecutingTools"
            AgentRunPhase.RETRYING -> "Retrying"
            AgentRunPhase.FALLING_BACK -> "FallingBack"
            AgentRunPhase.COMPACTING -> "Compacting"
            AgentRunPhase.FINALIZING -> "Finalizing"
            AgentRunPhase.SUCCEEDED -> "Succeeded"
            AgentRunPhase.FAILED -> "Failed"
            AgentRunPhase.CANCELLED -> "Cancelled"
            AgentRunPhase.INTERRUPTED -> "Interrupted"
        }

        /**
         * T7-A: 把 [AgentTerminal] 映射为 trace schema v2 的 terminal_state
         * 枚举（驼峰）。不能用 `.name`（全大写）。
         */
        internal fun t7TerminalSchema(terminal: AgentTerminal): String = when (terminal) {
            AgentTerminal.SUCCEEDED -> "Succeeded"
            AgentTerminal.FAILED -> "Failed"
            AgentTerminal.CANCELLED -> "Cancelled"
            AgentTerminal.INTERRUPTED -> "Interrupted"
        }

        /**
         * [R8-B C-04] The terminal to RECORD when the state machine refused the
         * loop's verdict. `SUCCEEDED` is the only verdict the reducer can refuse
         * while still being "a run that ended" (the other three are always
         * accepted), so it degrades to `FAILED` — "it did not succeed" is the
         * fact, and `FAILED` keeps it distinct from the `INTERRUPTED` that means
         * "we cannot prove what happened". Anything else is left alone.
         */
        internal fun downgradedTerminal(terminal: AgentTerminal): AgentTerminal =
            if (terminal == AgentTerminal.SUCCEEDED) AgentTerminal.FAILED else terminal

        /**
         * T7-A: 把 [AgentTerminalReason] 映射为 trace schema v2 的
         * terminal_reason 枚举（snake_case）。
         */
        internal fun t7TerminalReasonSchema(reason: AgentTerminalReason?): String? = when (reason) {
            null -> null
            AgentTerminalReason.COMPLETED -> "completed_normally"
            AgentTerminalReason.EXECUTION_FAILED -> "all_fallbacks_exhausted"
            AgentTerminalReason.USER_CANCELLED -> "user_cancelled"
            AgentTerminalReason.DEADLINE_EXCEEDED -> "deadline_reached"
            AgentTerminalReason.PROCESS_INTERRUPTED -> "process_interrupted"
            AgentTerminalReason.PERSISTENCE_FAILED -> "persistence_failed"
            AgentTerminalReason.RUN_BUDGET_EXHAUSTED -> "run_budget_exhausted"
            AgentTerminalReason.PROVIDER_RATE_LIMITED -> "provider_rate_limited"
            AgentTerminalReason.CONTEXT_LIMIT_REACHED -> "context_limit_reached"
            AgentTerminalReason.IMAGE_BUDGET_EXCEEDED -> "image_budget_exceeded"
            AgentTerminalReason.CONTEXT_COMPACTION_PENDING -> "context_compaction_pending"
            // schema 无 outcome_unknown 枚举；结果未知最接近"执行未确认完成"语义
            AgentTerminalReason.OUTCOME_UNKNOWN -> "process_interrupted"
        }
    }
}
