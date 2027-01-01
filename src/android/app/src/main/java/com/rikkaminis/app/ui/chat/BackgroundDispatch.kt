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

/** Called by non-cancellable Stop cleanup; unconfirmed recovery files stay intact. */
internal suspend fun <T> clearStoppedContexts(
    contexts: List<T>,
    clearOwned: suspend (T) -> Boolean,
    discardHistory: suspend (T) -> Unit,
    writers: List<Job> = emptyList(),
): Boolean {
    // A cancelled Room call may still commit before its writer finally exits.
    // Inspect storage only after every captured writer and its cleanup finish.
    writers.forEach { it.cancel() }
    writers.forEach { it.join() }
    var clearedAll = true
    for (owned in contexts) {
        try {
            if (clearOwned(owned)) discardHistory(owned) else clearedAll = false
        } catch (_: Exception) {
            // Continue stopping the other captured contexts, but never turn a
            // failed durable acknowledgement into a successful cancellation.
            clearedAll = false
        }
    }
    return clearedAll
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
    private val onEnterRun: (BackgroundDispatch.(String) -> Unit)? = null,
    private val onFinish: BackgroundDispatch.(String) -> Unit,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<BackgroundDispatch>

    private val terminal = CompletableDeferred<String>()
    private var needsStopAcknowledgement = false
    private var stopAcknowledged = false
    private var stopAcknowledgementFailed = false
    private var attachedJobFinished = false

    @Synchronized
    fun requireStopAcknowledgement() { needsStopAcknowledgement = true }

    @Synchronized
    fun acknowledgeStop() {
        if (stopAcknowledgementFailed) return
        stopAcknowledged = true
        if (attachedJobFinished) settle("Cancelled")
    }

    /** Unknown is visible and keeps admission gated; it is never a stop proof. */
    @Synchronized
    fun failStopAcknowledgement() {
        if (stopAcknowledged) return
        stopAcknowledgementFailed = true
        settle("Unknown")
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

    @Synchronized
    fun enterRun(id: String) {
        if (runId != null) return
        if (terminal.isCompleted) throw CancellationException("Dispatch already settled")
        try {
            onEnterRun?.invoke(this, id)
        } catch (failure: Exception) {
            // The old durable pause still owns recovery. Do not let outer Error
            // finalization release its gate after a failed synchronous bind.
            settle("Unknown")
            throw failure
        }
        runId = id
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
            synchronized(this) {
                attachedJobFinished = true
                finish(status)
            }
        }
    }

    @Synchronized
    fun finish(status: String) {
        if (needsStopAcknowledgement) {
            if (stopAcknowledgementFailed) settle("Unknown")
            else if (stopAcknowledged && attachedJobFinished) settle("Cancelled")
            return
        }
        settle(status)
    }

    private fun settle(status: String) {
        if (terminal.complete(status)) onFinish(status)
    }

    suspend fun await(): String = terminal.await()

    fun owns(token: Any, streaming: Boolean): Boolean =
        token === this && streaming && !terminal.isCompleted
}
