package com.rikkaminis.app.ui.chat

import android.content.Context
import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.agent.runtime.ParentRunDispatches
import com.rikkaminis.app.service.DispatchTasks
import java.io.Closeable
import java.util.UUID

/** Supplies explicit parent-run authority; UI fixtures never invoke a provider. */
internal class ChildTaskAdmissionFixture : Closeable {
    private data class Admission(val context: Context, val id: String, val parentId: String, val runId: String)
    private val admissions = mutableListOf<Admission>()

    fun begin(context: Context, id: String, parentId: String, sessionId: String): String? {
        val parentRunId = "ui-parent-${UUID.randomUUID()}"
        val startedAt = System.nanoTime() / 1_000_000L
        val budget = AgentExecutionBudget(
            startedAtMonotonicMs = startedAt,
            deadlineMonotonicMs = startedAt + 10 * 60_000L,
            maxTurns = 32, maxProviderAttempts = 32, maxToolCalls = 48,
            maxShellCommands = 24, maxCompactionCalls = 4,
            maxConcurrentTools = 2, maxEstimatedTokens = null,
        )
        // Each historical child belongs to a distinct parent turn. Reusing a
        // turn here would correctly fail the production once-per-run gate.
        ParentRunDispatches.register(parentId, parentRunId, budget)
        admissions += Admission(context, id, parentId, parentRunId)
        return DispatchTasks.begin(context, id, parentId, sessionId,
            parentRunId = parentRunId, verifyCaller = { true })
    }

    override fun close() {
        try {
            for (admission in admissions.asReversed()) {
                val receipt = DispatchTasks.tasks.value.singleOrNull { it.id == admission.id }
                if (receipt != null) DispatchTasks.finish(admission.context, admission.id,
                    "Cancelled", generation = receipt.generation)
            }
        } finally {
            admissions.asReversed().forEach { ParentRunDispatches.unregister(it.parentId, it.runId) }
            admissions.clear()
        }
    }
}
