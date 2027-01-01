package com.rikkaminis.app.agent.runtime

/** Independent child-run limits. Tokens have no hard enforcement in the engine. */
internal object ChildDispatchPolicy {
    val ceiling = AgentRunBudgetCeilings.Ceiling(
        deadlineMs = 10 * 60_000L,
        maxTurns = 32,
        maxProviderAttempts = 32,
        maxToolCalls = 48,
        maxShellCommands = 24,
        maxCompactionCalls = 4,
        maxConcurrentTools = 2,
    )

    fun cap(global: Int, child: Int?): Int = child?.let { minOf(global, it) } ?: global
}

/**
 * The native CLI crosses a coroutine/process boundary. Match its original run,
 * not whichever run happens to own the same session when a delayed shell arrives.
 * This registry is admission authority only; no budget object is passed to a child.
 */
internal object ParentRunDispatches {
    private data class Run(val id: String, val budget: AgentExecutionBudget, val isChild: Boolean)
    private val runs = mutableMapOf<String, Run>()

    @Synchronized
    fun register(sessionId: String, runId: String, budget: AgentExecutionBudget, isChild: Boolean = false) {
        runs[sessionId] = Run(runId, budget, isChild)
    }

    @Synchronized
    fun unregister(sessionId: String, runId: String) {
        if (runs[sessionId]?.id == runId) runs.remove(sessionId)
    }

    /** The caller holds dispatch admission's lock; reserve is durable before starting work. */
    @Synchronized
    fun admit(sessionId: String, runId: String?, verifyCaller: (() -> Boolean)? = null, reserve: () -> Unit): String? {
        val run = runs[sessionId]?.takeIf { it.id == runId } ?: return "parent_run_unavailable"
        if (run.isChild) return "dispatch_nested"
        if (verifyCaller?.invoke() == false) return "dispatch_owner_changed"
        return run.budget.admitChildDispatch(reserve)
    }

    @Synchronized
    fun isChild(sessionId: String, runId: String?): Boolean =
        runs[sessionId]?.takeIf { it.id == runId }?.isChild == true

    @Synchronized
    fun remainingMs(sessionId: String, runId: String?): Long? =
        runs[sessionId]?.takeIf { it.id == runId }?.budget?.remaining()?.millisRemaining
}
