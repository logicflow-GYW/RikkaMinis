package com.rikkaminis.app.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey

/** Session content, rather than a cost ledger: clearing/deleting a session clears these rows. */
@Entity(
    tableName = "context_pauses",
    foreignKeys = [ForeignKey(entity = ChatSessionEntity::class, parentColumns = ["id"], childColumns = ["session_id"], onDelete = ForeignKey.CASCADE)],
    primaryKeys = ["session_id"],
)
data class ContextPauseEntity(
    @ColumnInfo(name = "session_id") val sessionId: String,
    val reason: String,
    @ColumnInfo(name = "run_id") val runId: String,
    @ColumnInfo(name = "logical_round_id") val logicalRoundId: String,
    @ColumnInfo(name = "history_anchor") val historyAnchor: String,
    @ColumnInfo(name = "condition_fingerprint") val conditionFingerprint: String,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "input_tokens") val inputTokens: Int,
    @ColumnInfo(name = "window_tokens") val windowTokens: Int,
    @ColumnInfo(name = "output_floor") val outputFloor: Int,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "pending_continuation_tail") val continuationTail: String? = null,
    /** Only a provider-corroborated correction; user/group window changes must remain effective. */
    @ColumnInfo(name = "provider_window_tokens") val providerWindowTokens: Int? = null,
)

/**
 * One entry at the client dispatch boundary. Network delivery is deliberately unknown:
 * SQLite and the provider cannot commit atomically. A crash after this durable write
 * must never be interpreted as proof that replaying a request is safe.
 */
@Entity(
    tableName = "model_dispatches",
    foreignKeys = [ForeignKey(entity = ChatSessionEntity::class, parentColumns = ["id"], childColumns = ["session_id"], onDelete = ForeignKey.CASCADE)],
    primaryKeys = ["session_id", "attempt_id"],
)
data class ModelDispatchEntity(
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "attempt_id") val attemptId: String,
    @ColumnInfo(name = "logical_round_id") val logicalRoundId: String,
    @ColumnInfo(name = "run_id") val runId: String,
    val purpose: String,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "dispatched_at") val dispatchedAt: Long,
    @ColumnInfo(name = "delivery_state", defaultValue = "'unknown'") val deliveryState: String = "unknown",
)

@Entity(
    tableName = "session_execution_coverage",
    foreignKeys = [ForeignKey(entity = ChatSessionEntity::class, parentColumns = ["id"], childColumns = ["session_id"], onDelete = ForeignKey.CASCADE)],
    primaryKeys = ["session_id"],
)
data class SessionExecutionCoverageEntity(
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(defaultValue = "0") val complete: Boolean = false,
    val reason: String?,
)

/** Durable waiting input; payload contains only app-managed readable attachment references. */
@Entity(
    tableName = "context_queued_inputs",
    foreignKeys = [ForeignKey(entity = ChatSessionEntity::class, parentColumns = ["id"], childColumns = ["session_id"], onDelete = ForeignKey.CASCADE)],
    primaryKeys = ["session_id", "id"],
)
data class DurableQueuedInputEntity(
    @ColumnInfo(name = "session_id") val sessionId: String,
    val id: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)
