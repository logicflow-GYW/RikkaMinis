package com.rikkaminis.app.data.repository

import com.rikkaminis.app.data.db.ChatExecutionDao
import com.rikkaminis.app.data.db.DurableQueuedInputEntity
import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.db.ModelDispatchEntity
import com.rikkaminis.app.data.db.SessionExecutionCoverageEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** Coverage is explicit: no-event legacy/imported sessions are never presented as exact zero. */
data class ModelInteractionStats(val recordedRounds: Long, val complete: Boolean, val reason: String? = null)

class ChatExecutionRepository(private val dao: ChatExecutionDao) {
    suspend fun initializeSession(sessionId: String) =
        dao.putCoverage(SessionExecutionCoverageEntity(sessionId, complete = true, reason = null))

    suspend fun recordDispatch(
        sessionId: String,
        logicalRoundId: String,
        attemptId: String,
        runId: String,
        modelId: String,
        purpose: String = "main_chat",
        dispatchedAt: Long = System.currentTimeMillis(),
    ) {
        require(sessionId.isNotBlank() && logicalRoundId.isNotBlank() && attemptId.isNotBlank())
        dao.insertDispatch(ModelDispatchEntity(sessionId, attemptId, logicalRoundId, runId, purpose, modelId, dispatchedAt))
    }

    suspend fun statsIfPresent(sessionId: String): ModelInteractionStats? =
        dao.sessionRounds(sessionId)?.let { (count, coverage) -> interactionStats(count, coverage) }

    suspend fun stats(sessionId: String): ModelInteractionStats =
        statsIfPresent(sessionId) ?: interactionStats(0L, null)

    private fun interactionStats(count: Long, coverage: SessionExecutionCoverageEntity?) =
        ModelInteractionStats(count, coverage?.complete == true, coverage?.reason ?: if (coverage == null) "unrecorded_history" else null)

    fun observeTokenUsages(sessionId: String): Flow<List<String>> = dao.observeTokenUsages(sessionId)

    fun observeStats(sessionId: String): Flow<ModelInteractionStats> =
        combine(dao.observeRoundCount(sessionId), dao.observeCoverage(sessionId)) { count, coverage ->
            interactionStats(count, coverage)
        }.distinctUntilChanged()

    suspend fun pause(sessionId: String): ContextPauseEntity? = dao.pause(sessionId)
    fun observePause(sessionId: String): Flow<ContextPauseEntity?> = dao.observePause(sessionId)
    suspend fun savePause(pause: ContextPauseEntity) = dao.putPause(pause)
    suspend fun replacePauseIfCurrent(expected: ContextPauseEntity, updated: ContextPauseEntity): Boolean =
        dao.replacePauseIfCurrent(expected, updated)
    suspend fun clearPause(sessionId: String) = dao.clearPause(sessionId)
    suspend fun clearPauseIfOwned(sessionId: String, runId: String, logicalRoundId: String): Boolean =
        dao.clearPauseIfOwned(sessionId, runId, logicalRoundId) > 0
    fun observeTaskPauses() = dao.observeTaskPauses()
    suspend fun pausedSessionIds(): Set<String> = dao.pausedSessionIds().toSet()
    suspend fun resetSession(sessionId: String) = dao.resetSession(sessionId)
    suspend fun clearConversationContents(sessionId: String) = dao.clearConversationContents(sessionId)

    suspend fun queued(sessionId: String): List<DurableQueuedInputEntity> = dao.queued(sessionId)
    suspend fun saveQueued(input: DurableQueuedInputEntity) = dao.putQueued(input)
    suspend fun deleteQueued(sessionId: String, ids: List<String>) = dao.deleteQueued(sessionId, ids)
    suspend fun clearQueued(sessionId: String) = dao.clearQueued(sessionId)

    /** Bounded export; callers mark coverage incomplete if the extra sentinel row exists. */
    suspend fun exportDispatches(sessionId: String, limit: Int): List<ModelDispatchEntity> = dao.dispatches(sessionId, limit)
    suspend fun exportSnapshot(sessionId: String, limit: Int) = dao.exportSnapshot(sessionId, limit)
    suspend fun withImportTransaction(block: suspend () -> Pair<Int, Int>): Pair<Int, Int> =
        dao.withImportTransaction(block)

    /** Partial reimports preserve local coverage unless they also add unrecorded history. */
    suspend fun importDispatches(
        sessionId: String,
        events: List<ModelDispatchEntity>,
        complete: Boolean,
        reason: String?,
        isNewSession: Boolean,
        addsHistory: Boolean = false,
    ) {
        dao.importDispatches(sessionId, events, complete, reason, isNewSession, addsHistory)
    }
}
