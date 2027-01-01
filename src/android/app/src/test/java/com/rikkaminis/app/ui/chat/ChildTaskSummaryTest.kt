package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.service.DispatchTask
import org.junit.Assert.*
import org.junit.Test

class ChildTaskSummaryTest {
    private val task = DispatchTask("d", "parent", "child", "Running", 1)

    @Test fun noWorkUnrelatedParentsAndTerminalReceiptsHideTheEntry() {
        assertNull(childTaskSummary("parent", emptyList(), emptyList()))
        assertNull(childTaskSummary("other", listOf(task), emptyList()))
        for (state in listOf("Completed", "Error", "Failed", "Cancelled")) {
            assertNull(childTaskSummary("parent", listOf(task.copy(status = state)), emptyList()))
        }
    }

    @Test fun queueAndRunningUseTheSameReceiptIdentity() {
        assertEquals(ChildTaskSummary(1, ChildTaskState.Running),
            childTaskSummary("parent", listOf(task), emptyList()))
        assertEquals(ChildTaskSummary(1, ChildTaskState.Queued),
            childTaskSummary("parent", listOf(task), listOf("child")))
        assertEquals(1, childTaskSummary("parent", listOf(task, task), emptyList())?.count)
    }

    @Test fun timeoutPauseAndUnknownRemainDistinctAttentionStates() {
        val states = mapOf("Timeout" to ChildTaskState.Timeout, "Paused" to ChildTaskState.Paused,
            "Unknown" to ChildTaskState.Unknown)
        for ((receipt, expected) in states) {
            assertEquals(ChildTaskSummary(1, expected),
                childTaskSummary("parent", listOf(task.copy(status = receipt)), listOf("child")))
        }
    }

    @Test fun countIncludesOnlyThisParentsUnresolvedChildrenAndPrioritizesVerification() {
        val other = task.copy(id = "other", parentId = "other")
        val unknown = task.copy(id = "unknown", sessionId = "unknown", status = "Unknown")
        val done = task.copy(id = "done", status = "Completed")
        assertEquals(ChildTaskSummary(2, ChildTaskState.Unknown),
            childTaskSummary("parent", listOf(task, other, unknown, done), emptyList()))
    }

    @Test fun refreshedReceiptReplacesStateWithoutDispatchingAnything() {
        assertEquals(ChildTaskState.Running, childTaskSummary("parent", listOf(task), emptyList())?.state)
        assertEquals(ChildTaskState.Timeout,
            childTaskSummary("parent", listOf(task.copy(status = "Timeout")), emptyList())?.state)
        assertNull(childTaskSummary("parent", listOf(task.copy(status = "Completed")), emptyList()))
    }
}
