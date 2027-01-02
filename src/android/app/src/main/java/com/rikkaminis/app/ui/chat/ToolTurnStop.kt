package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.sandbox.toolOutputForStorage
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.service.ToolOutcome
import com.rikkaminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

/** A stopped VM can be reused while the cancelled job is still unwinding. */
internal class ToolTurnStop {
    data class Snapshot(
        val assistantId: String,
        val results: List<AgentContentPart.ToolResult>,
        val completed: Map<String, ToolExecutionResult>,
        val redactions: Map<String, String>,
    ) {
        fun persistenceRedactions(): Map<String, String> {
            if (completed.values.none { it.privacyRedacted } ||
                !com.rikkaminis.app.data.EnvVarPrivacyStore.isEnabled) return redactions
            val snapshot = com.rikkaminis.app.data.EnvVarRedactor.snapshot()
            return redactions.toMutableMap().apply {
                for ((id, result) in completed) {
                    if (result.privacyRedacted && id !in this) {
                        this[id] = com.rikkaminis.app.data.EnvVarRedactor.redactWithSnapshot(result.output, snapshot, null).text
                    }
                }
            }
        }

        fun reconcile(blocks: List<AssistantBlock>): List<AssistantBlock> {
            val byId = results.associateBy { it.id }
            return blocks.map { block ->
                if (block.kind != "tool_use" || block.id !in byId) return@map block
                val result = completed[block.id]
                if (result == null) {
                    if (byId.getValue(block.id).content == CANCELLED_MARKER) {
                        block.copy(toolStatus = ToolBlockStatus.CANCELLED)
                    } else block
                } else block.copy(
                    toolStatus = when {
                        result.success -> ToolBlockStatus.SUCCESS
                        result.timedOut -> ToolBlockStatus.TIMEOUT
                        else -> ToolBlockStatus.FAILED
                    },
                    content = if (block.toolName == "shell_execute") {
                        toolOutputForStorage(block.content, toolOutputTail(result.output))
                    } else result.output,
                    toolTitle = result.toolTitle.ifEmpty { block.toolTitle },
                    browserURL = result.pageURL ?: block.browserURL,
                    imageFilePath = result.imageFilePath ?: block.imageFilePath,
                )
            }
        }
    }

    private var pending: (() -> Snapshot)? = null
    private var stopped = false
    private var writing = false

    @Synchronized fun open(capture: () -> Snapshot) {
        if (stopped) throw CancellationException("Stopped before tool dispatch")
        pending = capture
        writing = false
    }

    @Synchronized fun beginWrite() {
        if (stopped) throw CancellationException("Tool turn already settled by Stop")
        writing = true
        pending = null
    }

    @Synchronized fun retire() {
        pending = null
        writing = false
    }

    // Only one of VM Stop, coroutine cancellation and the normal receipt path may own the row.
    @Synchronized fun take(): Snapshot? {
        if (stopped) return null
        stopped = true
        val capture = pending
        pending = null
        return if (writing) null else capture?.invoke()
    }

    suspend fun dispatch(
        session: String, name: String, args: JSONObject,
        execute: suspend () -> ToolExecutionResult,
    ): ToolExecutionResult {
        currentCoroutineContext().ensureActive()
        synchronized(this) {
            if (stopped) throw CancellationException("Tool dispatch stopped")
            SessionActivityTracker.updateToolStatus(
                sessionId = session, status = "Running: $name", toolName = name, isRunning = true,
                toolTitle = args.optString("tool_title", "").takeIf { it.isNotBlank() },
            )
        }
        var outcome = ToolOutcome.Error
        try {
            currentCoroutineContext().ensureActive()
            return execute().also {
                outcome = when {
                    it.success -> ToolOutcome.Success
                    it.timedOut -> ToolOutcome.Timeout
                    else -> ToolOutcome.Error
                }
            }
        } catch (cancelled: CancellationException) {
            outcome = ToolOutcome.Cancelled
            throw cancelled
        } finally {
            synchronized(this) {
                // The VM drops the entire session slot on Stop. A late child must not finish its successor.
                if (!stopped) SessionActivityTracker.clearToolRunning(outcome, session)
            }
        }
    }
}
