package com.rikkaminis.app.ui.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Once a replacement user row commits, its entire live projection must follow.
 * Stop/clear/model-switch wait only for this local commit, never for model work.
 * The monitor is the same one used to claim/release streaming in the ViewModel. */
internal class TurnEditCommitGate(
    private val monitor: Any,
    private val completionDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private var publishing = false
    private val deferredActions = mutableListOf<() -> Unit>()

    fun deferUntilPublished(action: () -> Unit): Boolean = synchronized(monitor) {
        if (!publishing) return@synchronized false
        deferredActions.add(action)
        true
    }

    suspend fun <T> commitAndPublish(ownsClaim: () -> Boolean, block: suspend () -> T): T {
        val caller = currentCoroutineContext()
        synchronized(monitor) {
            caller.ensureActive()
            if (!ownsClaim()) throw CancellationException("Edited send claim was revoked")
            check(!publishing)
            publishing = true
        }
        try {
            return withContext(NonCancellable) { block() }
        } finally {
            // No new claim may slip between publication, delayed user actions
            // and the send shell's finally. Run actions even after rollback.
            withContext(NonCancellable + completionDispatcher) {
                synchronized(monitor) {
                    publishing = false
                    val actions = deferredActions.toList()
                    deferredActions.clear()
                    actions.forEach { it() }
                }
            }
        }
    }
}
