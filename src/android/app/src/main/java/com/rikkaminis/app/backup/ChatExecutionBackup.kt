package com.rikkaminis.app.backup

import com.rikkaminis.app.data.db.ModelDispatchEntity
import com.rikkaminis.app.data.db.ChatExecutionExportSnapshot
import com.rikkaminis.app.data.repository.ChatExecutionRepository
import org.json.JSONArray
import org.json.JSONObject

/** Kept inside each packed session header so the existing byte budget accounts for the ledger. */
internal object ChatExecutionBackup {
    const val MAX_EVENTS_PER_SESSION = 256
    const val MAX_EVENTS_TOTAL = 4096
    const val KEY = "modelInteractionLedger"

    suspend fun export(repository: ChatExecutionRepository, sessionId: String, budget: Int): JSONObject {
        val limit = budget.coerceIn(0, MAX_EVENTS_PER_SESSION)
        val snapshot = repository.exportSnapshot(sessionId, limit + 1)
        return encode(snapshot, budget)
    }

    /** Encode an already-paired ledger after its message-tail transaction has ended. */
    fun encode(snapshot: ChatExecutionExportSnapshot, budget: Int): JSONObject {
        val limit = budget.coerceIn(0, MAX_EVENTS_PER_SESSION)
        val events = snapshot.dispatches
        val coverage = snapshot.coverage
        val truncated = events.size > limit
        return JSONObject().apply {
            put("version", 1)
            put("complete", coverage?.complete == true && !truncated)
            if (truncated) put("eventLimitReached", true)
            put("reason", if (truncated) "incomplete_export" else coverage?.reason ?: if (coverage == null) "unrecorded_history" else JSONObject.NULL)
            put("dispatches", JSONArray(events.take(limit).map { event ->
                JSONObject().apply {
                    put("attemptId", event.attemptId)
                    put("logicalRoundId", event.logicalRoundId)
                    put("runId", event.runId)
                    put("purpose", event.purpose)
                    put("modelId", event.modelId)
                    put("dispatchedAt", event.dispatchedAt)
                    put("deliveryState", event.deliveryState)
                }
            }))
        }
    }

    data class Imported(val events: List<ModelDispatchEntity>, val complete: Boolean, val reason: String?)

    /** Unknown versions/malformed rows are incomplete, never an exact empty conversation. */
    fun decode(sessionId: String, json: JSONObject?, historyIncomplete: Boolean): Imported {
        if (json == null || json.optInt("version") != 1) return Imported(emptyList(), false, "incomplete_import")
        val array = json.optJSONArray("dispatches") ?: return Imported(emptyList(), false, "incomplete_import")
        val events = linkedMapOf<String, ModelDispatchEntity>()
        var malformed = false
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index)
            if (row == null) { malformed = true; continue }
            fun identity(key: String) = (row.opt(key) as? String)?.takeIf { it.isNotBlank() }
            val attemptId = identity("attemptId")
            val roundId = identity("logicalRoundId")
            val runId = identity("runId")
            val purpose = identity("purpose")
            val dispatchedAt = (row.opt("dispatchedAt") as? Number)?.toLong()
            if (attemptId == null || roundId == null || runId == null || purpose == null || dispatchedAt == null || dispatchedAt < 0) {
                malformed = true
                continue
            }
            val event = ModelDispatchEntity(
                sessionId = sessionId,
                attemptId = attemptId,
                logicalRoundId = roundId,
                runId = runId,
                purpose = purpose,
                modelId = row.optString("modelId"),
                dispatchedAt = dispatchedAt,
                // Imports never claim confirmed provider delivery.
                deliveryState = "unknown",
            )
            val previous = events.putIfAbsent(attemptId, event)
            if (previous != null && previous != event) malformed = true
        }
        val complete = json.opt("complete") == true && !historyIncomplete && !malformed
        val reason = if (complete) null else if (historyIncomplete || malformed) "incomplete_import"
            else json.optString("reason").takeUnless { it.isBlank() || it == "null" } ?: "incomplete_import"
        return Imported(events.values.toList(), complete, reason)
    }
}
