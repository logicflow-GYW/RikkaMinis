package com.rikkaminis.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

// SQLite substr() counts Unicode code points. Even four-byte characters
// keep each payload projection below 500 KB, safely inside a CursorWindow.
private const val QUEUED_INPUT_CHUNK_CHARS = 120_000

/** The drawer never needs the working transcript or continuation tail. */
data class TaskPause(val sessionId: String, val runId: String, val reason: String, val createdAt: Long)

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

    // Only this stream observes messages. A new dispatch alone must not re-read token JSON.
    @Query("SELECT token_usage FROM messages WHERE session_id = :sessionId AND token_usage IS NOT NULL ORDER BY sort_order ASC")
    fun observeTokenUsages(sessionId: String): Flow<List<String>>

    @Query("SELECT * FROM model_dispatches WHERE session_id = :sessionId ORDER BY dispatched_at DESC, attempt_id LIMIT :limit")
    suspend fun dispatches(sessionId: String, limit: Int): List<ModelDispatchEntity>

    @Query("SELECT * FROM session_execution_coverage WHERE session_id = :sessionId")
    suspend fun coverage(sessionId: String): SessionExecutionCoverageEntity?

    @Query("SELECT * FROM session_execution_coverage WHERE session_id = :sessionId")
    fun observeCoverage(sessionId: String): Flow<SessionExecutionCoverageEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putCoverage(coverage: SessionExecutionCoverageEntity)

    /** Read membership, count and coverage together even during import or a whole-chat clear. */
    @Transaction
    suspend fun sessionRounds(sessionId: String): Pair<Long, SessionExecutionCoverageEntity?>? =
        if (sessionExists(sessionId)) roundCount(sessionId) to coverage(sessionId) else null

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

    /** Stop and replacement pauses win over a stale timer or snapshot repair. */
    @Transaction
    suspend fun replacePauseIfCurrent(expected: ContextPauseEntity, updated: ContextPauseEntity): Boolean {
        require(expected.sessionId == updated.sessionId && expected.runId == updated.runId &&
            expected.logicalRoundId == updated.logicalRoundId)
        if (pause(expected.sessionId) != expected) return false
        putPause(updated)
        return true
    }

    @Query("SELECT session_id AS sessionId, run_id AS runId, reason, created_at AS createdAt FROM context_pauses ORDER BY created_at DESC")
    fun observeTaskPauses(): Flow<List<TaskPause>>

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

    @Query("""
        SELECT session_id, id, substr(payload_json, 1, :size) AS payload_json, created_at
        FROM context_queued_inputs WHERE session_id = :sessionId ORDER BY created_at, id
    """)
    suspend fun queuedPrefixes(sessionId: String, size: Int): List<DurableQueuedInputEntity>

    @Query("""
        SELECT substr(payload_json, :start, :size) FROM context_queued_inputs
        WHERE session_id = :sessionId AND id = :id
    """)
    suspend fun queuedPayloadChunk(sessionId: String, id: String, start: Int, size: Int): String

    /** Pending input must survive reload verbatim, including multi-megabyte
     * folded pastes. Read normal queues in one query and only page long rows.
     * One transaction keeps every slice on the same version of the input. */
    @Transaction
    suspend fun queued(sessionId: String): List<DurableQueuedInputEntity> {
        val size = QUEUED_INPUT_CHUNK_CHARS
        return queuedPrefixes(sessionId, size).map { row ->
            if (row.payloadJson.length < size) return@map row
            var chunk = row.payloadJson
            var start = 1
            val payload = StringBuilder(chunk)
            while (chunk.length >= size && chunk.codePointCount(0, chunk.length) == size) {
                start += size
                chunk = queuedPayloadChunk(sessionId, row.id, start, size)
                payload.append(chunk)
            }
            row.copy(payloadJson = payload.toString())
        }
    }

    @Query("DELETE FROM context_queued_inputs WHERE session_id = :sessionId AND id IN (:ids)")
    suspend fun deleteQueued(sessionId: String, ids: List<String>)

    @Query("DELETE FROM context_queued_inputs WHERE session_id = :sessionId")
    suspend fun clearQueued(sessionId: String)

    @Query("DELETE FROM messages WHERE session_id = :sessionId")
    suspend fun deleteSessionMessages(sessionId: String)

    @Query("DELETE FROM compact_markers WHERE session_id = :sessionId")
    suspend fun deleteSessionMarkers(sessionId: String)

    @Query("SELECT EXISTS(SELECT 1 FROM sessions WHERE id = :sessionId)")
    suspend fun sessionExists(sessionId: String): Boolean

    /** Whole-conversation clear is atomic with its pause and execution ledger reset. */
    @Transaction
    suspend fun clearConversationContents(sessionId: String) {
        deleteSessionMessages(sessionId)
        deleteSessionMarkers(sessionId)
        resetSession(sessionId)
    }

    @Transaction
    suspend fun resetSession(sessionId: String) {
        // /clear also applies to unsent drafts. Only a persisted session can
        // own a fresh coverage row. Check inside the reset transaction.
        if (!sessionExists(sessionId)) return
        clearPause(sessionId)
        clearQueued(sessionId)
        deleteDispatches(sessionId)
        putCoverage(SessionExecutionCoverageEntity(sessionId, complete = true, reason = null))
    }
}
