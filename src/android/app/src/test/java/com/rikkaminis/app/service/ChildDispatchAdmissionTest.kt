package com.rikkaminis.app.service

import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ChildDispatchAdmissionTest {
    private fun child(id: String, parent: String = "p") =
        DispatchTask(id, parent, "child-$id", "Running", 1L, childProfile = true)

    @Test fun sameParentIsBlockedThroughWaitTimeoutPauseAndTwoRestarts() {
        val first = child("first")
        val states = listOf(first, first.settle("Timeout", 2), first.settle("Paused", 2, "u", "r"))
        for (row in states) {
            assertEquals("parent_child_capacity", DispatchIndex.refusal(listOf(row), child("new"), 10, true))
            val restarted = DispatchIndex.restored(JSONArray().put(row.storageJson()).toString())
            val twice = DispatchIndex.restored(JSONArray(restarted.map { it.storageJson() }).toString())
            assertEquals("parent_child_capacity", DispatchIndex.refusal(twice, child("new"), 10, true))
            assertTrue(twice.single().blocksChildAdmission)
            assertTrue(twice.single().childProfile)
            assertFalse(twice.single().outstanding)
        }
    }

    @Test fun terminalChildAllowsNextRunAndLateWaiterCannotChangeThatTerminal() {
        val done = child("first").settle("Completed", 2, "u", "r", "answer")
        assertNull(DispatchIndex.refusal(listOf(done), child("new"), 10, true))
        assertEquals(done, done.settle("Timeout", 3))
        assertFalse(done.blocksChildAdmission)
    }

    @Test fun unresolvedMetadataSurvivesHistoryRotationAndBoundsUnrelatedNewChildren() {
        val unresolved = listOf(child("paused").settle("Paused", 2), child("unknown", "other").copy(status = "Unknown"))
        val done = List(DispatchIndex.HISTORY + 1) { child("done-$it").settle("Error", 2) }
        val trimmed = DispatchIndex.trim(done + unresolved)
        assertTrue(trimmed.containsAll(unresolved))
        assertEquals(DispatchIndex.HISTORY + unresolved.size, trimmed.size)
        assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(unresolved, child("new", "third"), 2, true))
        assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(unresolved, child("new", "third"), 1, true))
        // Occupancy is separate: no Unknown/Paused row pretends to hold a live slot.
        assertTrue(unresolved.none { it.outstanding })
    }

    @Test fun unparentedOrdinaryContinuationDoesNotConsumeTheParentsOutstandingChildGate() {
        val running = child("running")
        val ordinary = DispatchTask("ordinary", null, "ordinary-session", "Running", 2L)
        assertNull(DispatchIndex.refusal(listOf(running), ordinary, 10))
        assertFalse(ordinary.childProfile)
        assertEquals("dispatch_nested", DispatchIndex.refusal(listOf(running), child("nested", running.sessionId), 10))
    }

    @Test fun detachedUnresolvedChildrenRetainEvidenceAndConsumeMetadataCapacity() {
        for (status in listOf("Paused", "Unknown")) {
            val detached = child("detached").copy(parentId = null, status = status)
            val restarted = DispatchIndex.restored(JSONArray().put(detached.storageJson()).toString())
            val history = List(DispatchIndex.HISTORY + 1) { child("done-$it").settle("Error", 2) }
            val kept = DispatchIndex.trim(history + restarted)
            assertTrue(kept.contains(restarted.single()))
            assertTrue(restarted.single().protectsMetadata)
            assertFalse(restarted.single().blocksChildAdmission)
            assertTrue(DispatchIndex.isActiveChild(kept, detached.sessionId))
            assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(kept, child("next", "other"), 1, true))
        }
    }

    @Test fun parentlessResumablePauseAlsoCountsBeforeCreatingMoreMetadata() {
        val pause = child("ordinary").copy(parentId = null, childProfile = false)
            .settle("Paused", 2, "user", "run")
        assertTrue(pause.holdsPause)
        assertTrue(pause.protectsMetadata)
        assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(listOf(pause), child("new"), 1, true))
        val ordinary = DispatchTask("new-ordinary", null, "ordinary-session", "Running", 3)
        assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(listOf(pause), ordinary, 1, false))
        assertNull(DispatchIndex.refusal(listOf(pause), ordinary, 2, false))
    }
}
