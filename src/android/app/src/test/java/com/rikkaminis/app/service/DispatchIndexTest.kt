package com.rikkaminis.app.service

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DispatchIndexTest {
    private fun pending(name: String) = DispatchTask(name, "parent", "child-$name", "Running", 10L)

    @Test fun `timeout stays outstanding and cannot overtake a final result`() {
        val late = pending("d").settle("Timeout", 11L, "u", "r")
        assertTrue(late.outstanding)
        assertEquals("dispatch_capacity", DispatchIndex.refusal(listOf(late), pending("new"), 1))
        val done = late.settle("Completed", 12L, "u", "r", "a")
        assertFalse(done.outstanding)
        assertEquals("a", done.assistantMessageId)
        assertEquals(done, done.settle("Timeout", 13L))
        assertEquals(done, done.settle("Cancelled", 14L))
        assertEquals("dispatch_duplicate", DispatchIndex.refusal(listOf(done), pending("d"), 2))
    }

    @Test fun `completed receipts survive restart but live work is never silently replayed`() {
        val done = pending("completed").settle("Completed", 12L, "user", "run", "answer")
        val rows = JSONArray().put(done.json()).put(pending("live").json())
            .put(pending("late").settle("Timeout", 13L).json()).put(done.json())
            .put(JSONObject().put("session_id", "broken").put("dispatch_id", JSONObject.NULL))
        val restored = DispatchIndex.restored(rows.toString())
        assertEquals(3, restored.size)
        assertEquals(done, restored.first())
        assertEquals(listOf("Unknown", "Unknown"), restored.drop(1).map { it.status })
        assertTrue(restored.none { it.outstanding })
        assertTrue(DispatchIndex.restored("broken").isEmpty())
    }

    @Test fun `trim keeps all live tasks while bounding finished history`() {
        val done = (0..DispatchIndex.HISTORY).map { pending("done-$it").settle("Error", 12L) }
        val waiting = pending("last")
        val rows = DispatchIndex.trim(done + waiting)
        assertEquals(DispatchIndex.HISTORY + 1, rows.size)
        assertEquals(waiting, rows.first())
        assertFalse(rows.contains(done.last()))
    }

    @Test fun `paused child keeps its receipt across history rotation and restart`() {
        val paused = pending("held").settle("Paused", 11L, "user", "run")
        val done = (0..DispatchIndex.HISTORY).map { pending("done-$it").settle("Completed", 12L) }
        val snapshot = DispatchIndex.trim(done + paused)
        assertEquals(done.take(DispatchIndex.HISTORY) + paused, snapshot)
        val restored = DispatchIndex.restored(JSONArray(snapshot.map { it.json() }).toString())
        assertEquals(snapshot, restored)
        // Paused work releases execution occupancy but must retain bounded
        // recovery evidence; admitting at capacity one would make it unbounded.
        assertEquals(0, restored.count { it.outstanding })
        assertEquals(1, restored.count { it.protectsMetadata })
        assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(restored, pending("next"), 1))
        assertNull(DispatchIndex.refusal(restored, pending("next"), 2))
        assertEquals("parent_child_capacity", DispatchIndex.refusal(
            restored, pending("next"), 2, childDispatch = true,
        ))
        val recoveredPause = restored.last()
        assertTrue(recoveredPause.holdsPause)
        assertNull(recoveredPause.resumed("other-child", "run", 13L))
        assertNull(recoveredPause.resumed(paused.sessionId, "other-run", 13L))
        val resumed = checkNotNull(recoveredPause.resumed(paused.sessionId, "run", 13L))
        assertEquals(paused.id, resumed.id)
        assertEquals("dispatch_nested", DispatchIndex.refusal(
            listOf(resumed), pending("nested").copy(parentId = resumed.sessionId), 2,
        ))
        val cancelled = paused.copy(status = "Cancelled")
        assertEquals(done.take(DispatchIndex.HISTORY), DispatchIndex.trim(done + cancelled))
    }

    @Test fun `all unresolved child gates survive rotation even without a resumable pause key`() {
        val paused = pending("held").settle("Paused", 11L, "user", "run")
        val older = paused.copy(id = "old", runId = "old-run")
        val invalid = pending("invalid").settle("Paused", 10L)
        val other = pending("other").settle("Paused", 10L, "other-user", "other-run")
        val done = List(DispatchIndex.HISTORY) { pending("done-$it").settle("Error", 12L) }
        assertEquals(done + listOf(paused, older, invalid, other), DispatchIndex.trim(done + listOf(paused, older, invalid, other)))
    }

    @Test fun `paused work reserves metadata but cancelled and failed work release capacity`() {
        for (s in listOf("Cancelled", "Paused", "Error")) {
            val ended = pending("d").settle(s, 11L, "u", "run", "a")
            assertNull(ended.assistantMessageId)
            assertFalse(ended.outstanding)
            assertEquals(ended, ended.settle("Completed", 13L))
            assertEquals(s == "Paused", ended.protectsMetadata)
            assertEquals(s == "Paused", ended.blocksChildAdmission)
            val capacityOneRefusal = if (s == "Paused") "dispatch_metadata_capacity" else null
            assertEquals(capacityOneRefusal, DispatchIndex.refusal(listOf(ended), pending("next"), 1))
            assertNull(DispatchIndex.refusal(listOf(ended), pending("next"), 2))
        }
    }

    @Test fun `only an active delegated task is subject to the depth limit`() {
        val child = pending("one")
        val next = pending("two").copy(parentId = child.sessionId)
        for (row in listOf(child, child.settle("Timeout", 11L))) {
            assertEquals("dispatch_nested", DispatchIndex.refusal(listOf(row), next, 2))
            assertNull(DispatchIndex.refusal(listOf(row), pending("sibling"), 2))
            assertNull(DispatchIndex.refusal(listOf(row.copy(parentId = null)), next, 2))
        }
        assertNull(DispatchIndex.refusal(listOf(child.settle("Completed", 12L)), next, 1))
    }

    @Test fun `reject invalid transient self and already occupied targets before creation`() {
        val candidate = pending("new")
        fun refuse(task: DispatchTask) = DispatchIndex.refusal(listOf(pending("old")), task, 2)
        assertEquals("dispatch_invalid_id", refuse(candidate.copy(id = "x".repeat(129))))
        assertEquals("session_is_draft", refuse(candidate.copy(sessionId = "__new__draft")))
        assertEquals("dispatch_to_self", refuse(candidate.copy(sessionId = "parent")))
        assertEquals("session_busy", refuse(candidate.copy(sessionId = "child-old")))
    }
}
