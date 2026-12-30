package com.rikkaminis.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

data class ChatExecutionExportSnapshot(
    val dispatches: List<ModelDispatchEntity>,
    val coverage: SessionExecutionCoverageEntity?,
)

/** Stable client observations, independent of message/usage/trace lifetimes. */
@Dao
interface ChatExecutionDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertDispatch(event: ModelDispatchEntity): Long

    @Query("SELECT * FROM model_dispatches WHERE session_id = :sessionId AND attempt_id = :attemptId")
    suspend fun dispatch(sessionId: String, attemptId: String): ModelDispatchEntity?

    @Query("SELECT COUNT(DISTINCT logical_round_id) FROM model_dispatches WHERE session_id = :sessionId AND purpose = 'main_chat'")
    suspend fun roundCount(sessionId: String): Long

    @Query("SELECT COUNT(DISTINCT logical_round_id) FROM model_dispatches WHERE session_id = :sessionId AND purpose = 'main_chat'")
    fun observeRoundCount(sessionId: String): Flow<Long>

    @Query("SELECT * FROM model_dispatches WHERE session_id = :sessionId ORDER BY dispatched_at DESC, attempt_id LIMIT :limit")
    suspend fun dispatches(sessionId: String, limit: Int): List<ModelDispatchEntity>

    @Query("SELECT * FROM session_execution_coverage WHERE session_id = :sessionId")
    suspend fun coverage(sessionId: String): SessionExecutionCoverageEntity?

    @Query("SELECT * FROM session_execution_coverage WHERE session_id = :sessionId")
    fun observeCoverage(sessionId: String): Flow<SessionExecutionCoverageEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putCoverage(coverage: SessionExecutionCoverageEntity)

    @Transaction
    suspend fun exportSnapshot(sessionId: String, limit: Int): ChatExecutionExportSnapshot =
        ChatExecutionExportSnapshot(dispatches(sessionId, limit), coverage(sessionId))

    /** Both DAOs belong to the same Room database. Suspending nested DAO calls
     * inherit this transaction, so imported history and its coverage commit together. */
    @Transaction
    suspend fun withImportTransaction(block: suspend () -> Pair<Int, Int>): Pair<Int, Int> = block()

    @Transaction
    suspend fun importDispatches(
        sessionId: String,
        events: List<ModelDispatchEntity>,
        complete: Boolean,
        reason: String?,
        isNewSession: Boolean,
        addsHistory: Boolean,
    ) {
        val existing = coverage(sessionId)
        var addsDispatches = false
        var conflictingIdentity = false
        events.forEach {
            val event = it.copy(sessionId = sessionId)
            if (insertDispatch(event) != -1L) addsDispatches = true
            else if (dispatch(sessionId, event.attemptId) != event) conflictingIdentity = true
        }
        val importedComplete = complete && !conflictingIdentity
        if (isNewSession || existing == null || conflictingIdentity || ((addsHistory || addsDispatches) && !importedComplete)) {
            val importedReason = if (conflictingIdentity) "incomplete_import" else reason ?: "incomplete_import"
            putCoverage(SessionExecutionCoverageEntity(sessionId, importedComplete, if (importedComplete) null else importedReason))
        }
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putPause(pause: ContextPauseEntity)

    @Query("SELECT * FROM context_pauses WHERE session_id = :sessionId")
    suspend fun pause(sessionId: String): ContextPauseEntity?

    @Query("SELECT * FROM context_pauses WHERE session_id = :sessionId")
    fun observePause(sessionId: String): Flow<ContextPauseEntity?>

    @Query("SELECT session_id FROM context_pauses")
    suspend fun pausedSessionIds(): List<String>

    @Query("DELETE FROM context_pauses WHERE session_id = :sessionId")
    suspend fun clearPause(sessionId: String)

    /** A late finalizer may only clear the pause belonging to its own logical turn. */
    @Query("DELETE FROM context_pauses WHERE session_id = :sessionId AND run_id = :runId AND logical_round_id = :logicalRoundId")
    suspend fun clearPauseIfOwned(sessionId: String, runId: String, logicalRoundId: String): Int

    @Query("DELETE FROM model_dispatches WHERE session_id = :sessionId")
    suspend fun deleteDispatches(sessionId: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putQueued(input: DurableQueuedInputEntity)

    @Query("SELECT * FROM context_queued_inputs WHERE session_id = :sessionId ORDER BY created_at, id")
    suspend fun queued(sessionId: String): List<DurableQueuedInputEntity>

    @Query("DELETE FROM context_queued_inputs WHERE session_id = :sessionId AND id IN (:ids)")
    suspend fun deleteQueued(sessionId: String, ids: List<String>)

    @Query("DELETE FROM context_queued_inputs WHERE session_id = :sessionId")
    suspend fun clearQueued(sessionId: String)

    @Query("DELETE FROM messages WHERE session_id = :sessionId")
    suspend fun deleteSessionMessages(sessionId: String)

    @Query("DELETE FROM compact_markers WHERE session_id = :sessionId")
    suspend fun deleteSessionMarkers(sessionId: String)

    /** Whole-conversation clear is atomic with its pause and execution ledger reset. */
    @Transaction
    suspend fun clearConversationContents(sessionId: String) {
        deleteSessionMessages(sessionId)
        deleteSessionMarkers(sessionId)
        resetSession(sessionId)
    }

    @Transaction
    suspend fun resetSession(sessionId: String) {
        clearPause(sessionId)
        clearQueued(sessionId)
        deleteDispatches(sessionId)
        putCoverage(SessionExecutionCoverageEntity(sessionId, complete = true, reason = null))
    }
}
