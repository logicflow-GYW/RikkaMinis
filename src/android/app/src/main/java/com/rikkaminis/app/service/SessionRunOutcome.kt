package com.rikkaminis.app.service

/** Terminal result of one active session run. An explicit stop takes priority. */
enum class SessionRunOutcome {
    SUCCESS,
    ERROR,
    CANCELLED;

    companion object {
        fun fromFlags(wasError: Boolean, wasCancelled: Boolean): SessionRunOutcome = when {
            wasCancelled -> CANCELLED
            wasError -> ERROR
            else -> SUCCESS
        }
    }
}

/**
 * A stop intent must survive error recovery and reach whichever teardown wins
 * the active-to-inactive transition. Consuming or starting a fresh run clears it.
 */
internal class StreamCancellationFlags {
    private val lock = Any()
    private val flagged = mutableSetOf<String>()

    fun mark(sessionId: String): Boolean = synchronized(lock) { flagged.add(sessionId) }

    fun clear(sessionId: String): Boolean = synchronized(lock) { flagged.remove(sessionId) }

    fun consume(sessionId: String): Boolean = clear(sessionId)
}
