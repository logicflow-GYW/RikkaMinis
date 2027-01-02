package com.rikkaminis.app.service

import android.content.Context
import com.rikkaminis.app.agent.runtime.ParentRunDispatches
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** A bounded index into existing sessions. Never persist prompts, replies or a runnable command here. */
internal data class DispatchTask(
    val id: String,
    val parentId: String?,
    val sessionId: String,
    val status: String,
    val updatedAt: Long,
    val userMessageId: String? = null,
    val runId: String? = null,
    val assistantMessageId: String? = null,
    // A waiter for the original run may still time out after a resume.
    val generation: Long = 0,
    private val resumeFromRunId: String? = null,
    val childProfile: Boolean = false,
) {
    val outstanding: Boolean get() = status == "Running" || status == "Timeout"

    /** Unresolved work is an admission gate, not proof of an occupied execution slot. */
    val blocksChildAdmission: Boolean get() = parentId != null &&
        status in setOf("Running", "Timeout", "Paused", "Unknown")
    val needsAttention: Boolean get() = status == "Paused" || status == "Unknown" || status == "Timeout"

    // A killed first send or resume may still be queued behind a slot. Keep its receipt
    // eligible for the same retention as a pause, without declaring it live.
    // resumed() still requires the exact Room session and run at claim time.
    val holdsPause: Boolean get() = !userMessageId.isNullOrBlank() && !runId.isNullOrBlank() &&
        (status == "Paused" || (status == "Unknown" && !resumeFromRunId.isNullOrBlank()))

    /** Retained recovery evidence consumes capacity even after parent detach. */
    val protectsMetadata: Boolean get() = outstanding || blocksChildAdmission ||
        (childProfile && needsAttention) || holdsPause

    fun json(): JSONObject = JSONObject()
        .put("dispatch_id", id)
        .put("parent_session_id", parentId ?: JSONObject.NULL)
        .put("session_id", sessionId)
        .put("status", status)
        .put("updated_at", updatedAt)
        .put("user_message_id", userMessageId ?: JSONObject.NULL)
        .put("run_id", runId ?: JSONObject.NULL)
        .put("assistant_message_id", assistantMessageId ?: JSONObject.NULL)
        .put("generation", generation)
        .put("child_profile", childProfile)

    // Room's preparing/resume key is not the live engine run. It is only
    // used for recovery matching. Running/Timeout keep it private; Unknown may
    // expose the exact recovery key, without claiming a live engine run.
    fun storageJson(): JSONObject = json().apply {
        if (resumeFromRunId != null) put("resume_from_run_id", resumeFromRunId)
    }

    /** Bind the first saved input once, even if its caller has already timed out. */
    fun withPendingSend(dispatchId: String, sid: String, userId: String, pendingRun: String): DispatchTask {
        if (id != dispatchId || sessionId != sid || !outstanding || generation != 0L ||
            runId != null || resumeFromRunId != null || userId.isBlank() || pendingRun.isBlank() ||
            (userMessageId != null && userMessageId != userId)) return this
        return copy(userMessageId = userId, resumeFromRunId = pendingRun)
    }

    /** Commit the new engine identity without discarding the still-durable previous pause. */
    fun withEnteredRun(dispatchId: String, sid: String, userId: String, actualRun: String,
        expectedGeneration: Long): DispatchTask? {
        if (id != dispatchId || sessionId != sid || generation != expectedGeneration ||
            !outstanding || runId != null || userMessageId != userId || userId.isBlank() ||
            actualRun.isBlank() || resumeFromRunId.isNullOrBlank() || actualRun == resumeFromRunId) return null
        return copy(runId = actualRun)
    }

    /** Unknown may straddle the two exact keys of one cross-store pause transition. */
    fun matchesPause(sid: String, pausedRun: String): Boolean = sessionId == sid && pausedRun.isNotBlank() &&
        (runId == pausedRun || (status == "Unknown" && resumeFromRunId == pausedRun))

    /** Only an exactly owned saved pause may reopen a receipt. No prompt is resent. */
    fun resumed(sid: String, pausedRun: String, now: Long): DispatchTask? {
        if (status !in setOf("Paused", "Unknown") || userMessageId.isNullOrBlank() ||
            !matchesPause(sid, pausedRun)) return null
        return copy(status = "Running", updatedAt = now, generation = generation + 1,
            runId = null, assistantMessageId = null, resumeFromRunId = pausedRun)
    }

    /** A waiter timing out is not a terminal event. Stale waiters cannot replace a final result. */
    fun settle(
        next: String, now: Long,
        userId: String? = null, run: String? = null, answerId: String? = null,
        expectedGeneration: Long = 0,
    ): DispatchTask {
        if (generation != expectedGeneration) return this
        if (!outstanding || next == status || next == "Running") return this
        if (userMessageId != null && userId != null && userMessageId != userId) return this
        if (runId != null && run != null && runId != run) return this
        val status = next.takeIf { it in setOf("Completed", "Error", "Cancelled", "Paused", "Timeout") } ?: "Unknown"
        val effectiveRun = runId ?: run ?: resumeFromRunId.takeIf { status == "Unknown" }
        return copy(
            status = status, updatedAt = now,
            userMessageId = userMessageId ?: userId,
            runId = effectiveRun,
            assistantMessageId = if (status == "Completed") answerId else null,
            resumeFromRunId = when (status) {
                "Timeout" -> resumeFromRunId
                "Unknown" -> resumeFromRunId ?: effectiveRun
                else -> null
            },
        )
    }
}

internal object DispatchIndex {
    const val HISTORY = 64

    // The restriction follows the current job, not the entire lifetime of
    // its chat. A wait timeout still belongs to the outstanding child.
    fun isActiveChild(rows: List<DispatchTask>, sessionId: String): Boolean =
        rows.any { it.sessionId == sessionId && ((it.parentId != null || it.childProfile) &&
            it.status in setOf("Running", "Timeout", "Paused", "Unknown")) }

    fun refusal(rows: List<DispatchTask>, row: DispatchTask, capacity: Int, childDispatch: Boolean = row.childProfile): String? = when {
        row.id.isBlank() || row.sessionId.isBlank() || row.id.length > 128 -> "dispatch_invalid_id"
        rows.any { it.id == row.id } -> "dispatch_duplicate"
        row.sessionId.startsWith("__new__") -> "session_is_draft"
        row.parentId == row.sessionId -> "dispatch_to_self"
        row.parentId != null && isActiveChild(rows, row.parentId) -> "dispatch_nested"
        rows.any { it.sessionId == row.sessionId && it.outstanding } -> "session_busy"
        rows.count { it.outstanding } >= capacity -> "dispatch_capacity"
        childDispatch && rows.any { it.parentId == row.parentId && it.blocksChildAdmission } -> "parent_child_capacity"
        rows.count { it.protectsMetadata } >= capacity -> "dispatch_metadata_capacity"
        else -> null
    }

    fun trim(rows: List<DispatchTask>): List<DispatchTask> {
        // Room holds one pause per session. Retain its receipt separately so
        // unrelated completions cannot erase the parent or the dispatch ID.
        // This does not occupy an execution slot or make the child runnable.
        val pausedSessions = mutableSetOf<String>()
        var history = 0
        return rows.filter { it.outstanding } + rows.filter { row ->
            when {
                row.outstanding -> false
                row.blocksChildAdmission || (row.childProfile && row.needsAttention) -> true
                row.holdsPause && pausedSessions.add(row.sessionId) -> true
                else -> history++ < HISTORY
            }
        }
    }

    fun restored(raw: String): List<DispatchTask> {
        val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val seen = mutableSetOf<String>()
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                fun field(key: String) = (item.opt(key) as? String)?.takeIf { it.isNotBlank() }
                val id = field("dispatch_id") ?: continue
                val session = field("session_id") ?: continue
                if (id.length > 128 || !seen.add(id)) continue
                // A previous process no longer owns live work, including timed-out jobs.
                val status = when (val saved = field("status")) {
                    "Completed", "Error", "Cancelled", "Paused" -> saved
                    else -> "Unknown"
                }
                val resumeFrom = if (status == "Unknown") field("resume_from_run_id") else null
                add(DispatchTask(
                    id, field("parent_session_id"), session, status, item.optLong("updated_at"),
                    field("user_message_id"),
                    field("run_id") ?: resumeFrom,
                    if (status == "Completed") field("assistant_message_id") else null,
                    item.optLong("generation"), resumeFrom, item.optBoolean("child_profile", false),
                ))
            }
        }.let(::trim)
    }
}

/** Admission and durable publication share one lock, including existing-session children. */
internal object DispatchAdmission {
    @Synchronized
    fun reserve(
        receipts: () -> List<DispatchTask>, task: DispatchTask, capacity: Int,
        parentRunId: String?, verifyCaller: (() -> Boolean)?, publish: (Boolean) -> Unit,
    ): String? {
        if (task.parentId != null && !task.childProfile) return "dispatch_child_required"
        if ((task.childProfile && task.parentId.isNullOrBlank()) ||
            (task.childProfile && parentRunId.isNullOrBlank()) ||
            (!task.childProfile && parentRunId != null)) return "parent_run_unavailable"
        if (task.childProfile && verifyCaller == null) return "dispatch_owner_changed"
        if (verifyCaller?.invoke() == false) return "dispatch_owner_changed"
        if (task.parentId != null && ParentRunDispatches.isChild(task.parentId, parentRunId)) return "dispatch_nested"
        DispatchIndex.refusal(receipts(), task, capacity)?.let { return it }
        if (task.childProfile) {
            return ParentRunDispatches.admit(requireNotNull(task.parentId), parentRunId, verifyCaller) {
                publish(true)
            }
        }
        publish(false)
        return null
    }
}

internal object DispatchTasks {
    private const val PREFS = "dispatch_tasks"
    private const val KEY = "recent"
    private val rows = MutableStateFlow<List<DispatchTask>>(emptyList())
    val tasks: StateFlow<List<DispatchTask>> = rows.asStateFlow()
    private var loaded = false

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        rows.value = DispatchIndex.restored(prefs.getString(KEY, null).orEmpty())
        loaded = true
    }

    private fun publish(context: Context, fresh: List<DispatchTask>, sync: Boolean = false) {
        val snapshot = DispatchIndex.trim(fresh)
        if (snapshot == rows.value) return
        val editor = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, JSONArray(snapshot.map { it.storageJson() }).toString())
        if (sync) check(editor.commit()) { "Cannot save pending dispatch receipt" } else editor.apply()
        rows.value = snapshot
    }

    fun isActiveChild(sessionId: String) = DispatchIndex.isActiveChild(rows.value, sessionId)

    /** Returns a refusal reason or null after reserving this dispatch. */
    @Synchronized
    fun begin(
        context: Context, id: String, parentId: String?, sessionId: String,
        childDispatch: Boolean = parentId != null, parentRunId: String? = null, verifyCaller: (() -> Boolean)? = null,
    ): String? {
        load(context)
        val task = DispatchTask(id, parentId?.takeIf { it.isNotBlank() }, sessionId,
            "Running", System.currentTimeMillis(), childProfile = childDispatch)
        val capacity = SessionConcurrencyManager.effectiveMax + AgentRuntimeLimitsPrefs.queueAdmission()
        return DispatchAdmission.reserve({ rows.value }, task, capacity, parentRunId, verifyCaller) { sync ->
            publish(context, listOf(task) + rows.value, sync)
        }
    }

    /** Bind under the send claim monitor, before its preparing pause can become durable. */
    @Synchronized
    fun bindPendingSend(context: Context, id: String, sid: String, userId: String, pendingRun: String) {
        load(context)
        publish(context, rows.value.map { it.withPendingSend(id, sid, userId, pendingRun) }, sync = true)
    }

    /** Must finish synchronously before the engine can persist a pause under its new run ID. */
    @Synchronized
    fun bindEnteredRun(context: Context, id: String, sid: String, userId: String, run: String, generation: Long) {
        load(context)
        val old = rows.value.singleOrNull { it.id == id }
        val next = old?.withEnteredRun(id, sid, userId, run, generation)
        checkNotNull(next) { "Dispatch engine ownership changed" }
        publish(context, listOf(next) + (rows.value - old), sync = true)
    }

    /** A legacy/unmatched protected child pause must never fall back to an ordinary run. */
    @Synchronized
    fun hasUnresolvedChild(context: Context, sid: String): Boolean {
        load(context)
        return rows.value.any { it.sessionId == sid && (it.childProfile || it.parentId != null) &&
            (it.outstanding || it.needsAttention) }
    }

    @Synchronized
    fun resume(context: Context, sid: String, pausedRun: String): DispatchTask? {
        load(context)
        val old = rows.value.singleOrNull { it.matchesPause(sid, pausedRun) } ?: return null
        val next = old.resumed(sid, pausedRun, System.currentTimeMillis()) ?: return null
        publish(context, listOf(next) + (rows.value - old))
        return next
    }

    @Synchronized
    fun cancelPaused(context: Context, sid: String, pausedRun: String, expected: DispatchTask? = null) {
        load(context)
        val old = rows.value.singleOrNull { it.matchesPause(sid, pausedRun) } ?: return
        if (old.status !in setOf("Paused", "Unknown")) return
        if (expected != null && (old.id != expected.id || old.generation != expected.generation)) return
        val next = old.copy(status = "Cancelled", updatedAt = System.currentTimeMillis(), resumeFromRunId = null)
        publish(context, listOf(next) + (rows.value - old), sync = true)
    }

    /** Failure to confirm a stop is unresolved; never release its admission gate. */
    @Synchronized
    fun markStopUnknown(context: Context, sid: String, pausedRun: String, expected: DispatchTask? = null) {
        load(context)
        val old = rows.value.singleOrNull { it.matchesPause(sid, pausedRun) } ?: return
        if (old.status !in setOf("Paused", "Unknown")) return
        if (expected != null && (old.id != expected.id || old.generation != expected.generation)) return
        val next = old.copy(status = "Unknown", updatedAt = System.currentTimeMillis(), resumeFromRunId = pausedRun)
        publish(context, listOf(next) + (rows.value - old), sync = true)
    }

    @Synchronized
    fun finish(
        context: Context, id: String, status: String,
        userMessageId: String? = null, runId: String? = null, assistantMessageId: String? = null,
        generation: Long = 0,
    ) {
        load(context)
        val current = rows.value.firstOrNull { it.id == id } ?: return
        val next = current.settle(status, System.currentTimeMillis(), userMessageId, runId, assistantMessageId, generation)
        if (next != current) publish(context, listOf(next) + (rows.value - current))
    }

    @Synchronized
    fun removeSession(context: Context, sid: String) {
        load(context)
        publish(context, rows.value.filterNot { it.sessionId == sid }.map {
            if (it.parentId == sid) it.copy(parentId = null) else it
        })
    }
}
