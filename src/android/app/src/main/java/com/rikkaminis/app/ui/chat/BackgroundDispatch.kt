package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentRunBudgetCeilings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** A separate admission policy for background work. None of these states may be consumed. */
internal fun backgroundBusyReason(
    editing: Boolean,
    attachments: Boolean,
    pastes: Boolean,
    draft: Boolean,
    streaming: Boolean,
    queued: Boolean,
    compacting: Boolean,
    resumable: Boolean,
): String? = when {
    editing -> "session_editing"
    attachments -> "session_has_attachments"
    pastes -> "session_has_pastes"
    draft -> "session_has_draft"
    streaming -> "session_busy"
    queued -> "session_has_queue"
    compacting -> "session_compacting"
    resumable -> "session_awaiting_resume"
    else -> null
}

/**
 * Identity of one admitted headless prompt. The context follows its stream coroutine,
 * never the VM or session, so a late callback from a previous job cannot settle this one.
 * Only the initial engine run may issue a final answer. A queued drain owns another turn.
 */
internal class BackgroundDispatch(
    val id: String,
    val generation: Long = 0,
    val isChild: Boolean = false,
    private val childCeiling: AgentRunBudgetCeilings.Ceiling? = null,
    private val onFinish: BackgroundDispatch.(String) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BackgroundDispatch>

    private val terminal = CompletableDeferred<String>()
    private var needsStopAcknowledgement = false
    private var stopAcknowledged = false
    private var deferredCancellation = false

    @Synchronized
    fun requireStopAcknowledgement() { needsStopAcknowledgement = true }

    @Synchronized
    fun acknowledgeStop() {
        stopAcknowledged = true
        if (deferredCancellation) finish("Cancelled")
    }
    @Volatile var userMessageId: String? = null
        private set
    @Volatile var runId: String? = null
        private set
    @Volatile var assistantMessageId: String? = null
        private set
    @Volatile var pauseReason: String? = null
        private set
    @Volatile var attached = false
        private set
    // Schedule deletion detaches its bookkeeping even if this job is still
    // waiting for a slot. Keep the admitted limits for the original run only.
    @Volatile private var scheduledCeiling: AgentRunBudgetCeilings.Ceiling? = null

    fun captureScheduledCeiling(sessionId: String) {
        scheduledCeiling = AgentRunBudgetCeilings.lookup(sessionId)
    }

    val hasChildCeiling: Boolean get() = childCeiling != null

    fun ceilingFor(run: String) = (childCeiling ?: scheduledCeiling)?.takeIf { run == runId }

    fun persistedUser(messageId: String) {
        userMessageId = messageId
    }

    fun enterRun(id: String) {
        if (runId == null) runId = id
    }

    fun answered(run: String, answerId: String?) {
        if (run == runId && userMessageId != null) assistantMessageId = answerId
    }

    fun paused(reason: String) {
        pauseReason = reason
    }

    /** Settle before a foreground queue drain can become the active turn. */
    fun finishTurn(reason: String?) {
        if (reason != null) paused(reason)
        finish(when {
            reason != null -> "Paused"
            userMessageId != null && assistantMessageId != null -> "Completed"
            else -> "Error"
        })
    }

    /** Observe the parent job including setup, stream, and early cancellation before launch. */
    fun attach(job: Job) {
        attached = true
        job.invokeOnCompletion { cause ->
            val status = when {
                cause is CancellationException -> "Cancelled"
                cause != null -> "Error"
                pauseReason != null -> "Paused"
                userMessageId != null && assistantMessageId != null -> "Completed"
                else -> "Error"
            }
            finish(status)
        }
    }

    @Synchronized
    fun finish(status: String) {
        if (status == "Cancelled" && needsStopAcknowledgement && !stopAcknowledged) {
            deferredCancellation = true
            return
        }
        if (terminal.complete(status)) onFinish(status)
    }

    suspend fun await(): String = terminal.await()

    fun owns(token: Any, streaming: Boolean): Boolean =
        token === this && streaming && !terminal.isCompleted
}
