package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.db.TaskPause
import com.rikkaminis.app.service.DispatchIndex
import com.rikkaminis.app.service.DispatchTask
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class TaskListRowsTest {
    private val ids = setOf("parent", "child", "other")
    private val child = DispatchTask("one", "parent", "child", "Running", 1)
    private val pause = TaskPause("child", "r", "run_budget_round_limit", 2)

    @Test fun stopRequiresTheSameIdlePauseAtDisplayAndConfirmation() {
        val current = ContextPauseEntity(
            sessionId = pause.sessionId, reason = pause.reason, runId = pause.runId,
            logicalRoundId = "round", historyAnchor = "user", conditionFingerprint = "fp",
            modelId = "model", inputTokens = 1, windowTokens = 100, outputFloor = 1, createdAt = pause.createdAt,
        )
        assertTrue(pause.canStop(current, streaming = false))
        assertFalse(pause.canStop(null, streaming = false))
        assertFalse(pause.canStop(current, streaming = true))
        assertFalse(pause.canStop(current.copy(sessionId = "other"), streaming = false))
        assertFalse(pause.canStop(current.copy(runId = "new"), streaming = false))
        assertFalse(pause.canStop(current.copy(createdAt = 3), streaming = false))
        assertFalse(pause.canStop(current.copy(reason = "rate_manual_123"), streaming = false))
    }

    @Test fun parentAndDeferredChildShareOneGroup() {
        val groups = taskGroups(ids, listOf(child.copy(status = "Timeout")), setOf("parent", "child"),
            listOf("child"), emptyList(), TaskFilter.All)
        assertEquals(listOf("parent"), groups.keys.toList())
        assertEquals(listOf(TaskFilter.Active, TaskFilter.Queued), groups.getValue("parent").map { it.filter })
        assertEquals("one", groups.getValue("parent").last().dispatch?.id)
    }

    @Test fun interruptedFirstSendShowsOnePausedChildUnderItsOriginalParent() {
        val queued = child.withPendingSend("one", "child", "user", "r")
        val restored = DispatchIndex.restored(JSONArray().put(queued.storageJson()).toString())
        val pending = pause.copy(reason = "preparing_request")
        val groups = taskGroups(ids, restored, emptySet(), emptyList(), listOf(pending), TaskFilter.All)
        assertEquals(setOf("parent"), groups.keys)
        val row = groups.getValue("parent").single()
        assertEquals(TaskFilter.Paused, row.filter)
        assertEquals("dispatch:one", row.key)
        assertEquals(pending, row.pause)
    }

    @Test fun historyNeverInheritsLiveStateOrANewerAnswer() {
        val prior = child.copy(status = "Completed", assistantMessageId = "answer")
        val old = child.copy(id = "two", status = "Paused", runId = "old")
        val rows = taskGroups(ids, listOf(old, prior), emptySet(), emptyList(), listOf(pause), TaskFilter.All)
        assertEquals(3, rows.values.flatten().map { it.key }.distinct().size)
        assertEquals(pause, rows.getValue("child").single().pause)
        assertTrue(rows.getValue("parent").all { it.filter == TaskFilter.Recent })
        assertEquals(listOf("answer"), rows.values.flatten().mapNotNull { it.resultId })
    }

    @Test fun restoredPauseMatchesOnlyItsRunAndDropsDeletedSessions() {
        val task = child.copy(status = "Unknown", runId = "r")
        val groups = taskGroups(ids - "parent", listOf(task, child.copy(sessionId = "gone")),
            setOf("other"), emptyList(), listOf(pause), TaskFilter.Paused)
        assertEquals(task, groups.getValue("child").single().dispatch)
        assertEquals(1, groups.size)
        assertTrue(taskGroups(ids, listOf(task), setOf("child"), emptyList(), listOf(pause),
            TaskFilter.Paused).isEmpty())
    }
}
