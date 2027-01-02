package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.ToolSlotLease
import com.rikkaminis.app.tools.AgentTraceRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/** Owns only the handoff from an admitted parent to its tool child. */
internal object ToolBatchExecutor {
    fun <T> asyncWithLease(
        scope: CoroutineScope,
        lease: ToolSlotLease,
        block: suspend () -> T,
    ): Deferred<T> = try {
        scope.async { withLease(lease, block) }.also { child ->
            // A cancelled child may never enter its body (and its finally).
            child.invokeOnCompletion { lease.close() }
        }
    } catch (failure: Throwable) {
        lease.close()
        throw failure
    }

    suspend fun <T> withLease(lease: ToolSlotLease, block: suspend () -> T): T =
        try { block() } finally { lease.close() }

    /** The wrapper's one-shot close pairs trace events as well as permits. */
    fun tracedLease(
        lease: ToolSlotLease,
        observer: ChatAgentTraceObserver,
        runId: String,
        turn: Int,
        toolId: String,
    ): ToolSlotLease {
        val token = "tool-$runId-$turn-$toolId"
        observer.t7ResourceAcquire(AgentTraceRecorder.RESOURCE_TOOL_SLOT, toolId, token)
        return ToolSlotLease {
            try {
                observer.t7ResourceRelease(
                    AgentTraceRecorder.RESOURCE_TOOL_SLOT, toolId, token,
                    AgentTraceRecorder.RELEASED_FINALIZE,
                )
            } finally { lease.close() }
        }
    }
}
