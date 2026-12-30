package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.db.TaskPause
import com.rikkaminis.app.service.DispatchTask

internal enum class TaskFilter { All, Active, Queued, Paused, Recent }

internal data class TaskRow(
    val sessionId: String,
    val filter: TaskFilter,
    val dispatch: DispatchTask? = null,
    val pause: TaskPause? = null,
) {
    val key: String get() = dispatch?.let { "dispatch:${it.id}" } ?: "session:$sessionId"
    val group: String get() = dispatch?.parentId ?: sessionId
    val resultId: String? get() = dispatch?.takeIf { it.status == "Completed" }?.assistantMessageId
}

/** Use the same identity when showing Stop and when confirming it after a possible resume. */
internal fun TaskPause.canStop(current: ContextPauseEntity?, streaming: Boolean): Boolean =
    !streaming && current != null && current.sessionId == sessionId && current.runId == runId &&
        current.createdAt == createdAt && current.reason == reason

/** Match durable pauses by run, never just by chat. A chat can have many
 * historical receipts but at most one live pause. Foreground work has no receipt. */
internal fun taskGroups(
    sessions: Set<String>,
    receipts: List<DispatchTask>,
    active: Set<String>,
    queued: List<String>,
    pauses: List<TaskPause>,
    filter: TaskFilter,
): Map<String, List<TaskRow>> {
    val waiting = queued.toSet()
    val live = active + waiting
    val bySession = pauses.associateBy { it.sessionId }
    val rows = receipts.filter { it.sessionId in sessions }.map { task ->
        val sid = task.sessionId
        val pause = bySession[sid]?.takeIf {
            it.runId == task.runId && sid !in live && task.status in setOf("Paused", "Unknown")
        }
        val state = when {
            task.outstanding && sid in waiting -> TaskFilter.Queued
            task.outstanding -> TaskFilter.Active
            pause != null -> TaskFilter.Paused
            else -> TaskFilter.Recent
        }
        TaskRow(sid, state, task, pause)
    }.toMutableList()
    val covered = rows.filter { it.filter != TaskFilter.Recent }.mapTo(mutableSetOf()) { it.sessionId }
    for (sid in live + bySession.keys) {
        if (sid !in sessions || sid in covered) continue
        val state = when (sid) {
            in waiting -> TaskFilter.Queued
            in active -> TaskFilter.Active
            else -> TaskFilter.Paused
        }
        rows.add(TaskRow(sid, state, pause = bySession[sid]?.takeIf { sid !in live }))
    }
    // One level only. Even a malformed or circular historical parent reference
    // cannot hide a row or recurse. LinkedHashMap keeps live groups first.
    return rows.filter { filter == TaskFilter.All || it.filter == filter }
        .sortedWith(compareBy<TaskRow> { it.filter.ordinal }
            .thenByDescending { it.pause?.createdAt ?: it.dispatch?.updatedAt ?: Long.MAX_VALUE })
        .groupBy { it.group.takeIf(sessions::contains) ?: it.sessionId }
}
