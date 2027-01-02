package com.rikkaminis.app.service

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Same executable policy assertions are run before and after phase A integration. */
class ChildDispatchBaselineReproductionTest {
    private fun child(id: String) = DispatchTask(id, "parent", "child-$id", "Running", 10L)

    // Phase A may add an explicit new-child selector; keep the assertions and
    // fixture bytes identical while selecting that same operation on both APIs.
    private fun refusal(rows: List<DispatchTask>, next: DispatchTask, capacity: Int): String? {
        val method = DispatchIndex::class.java.declaredMethods.single { it.name == "refusal" }
        return if (method.parameterCount == 4) {
            method.invoke(DispatchIndex, rows, next, capacity, true) as String?
        } else {
            method.invoke(DispatchIndex, rows, next, capacity) as String?
        }
    }

    @Test fun secondChildOfTheSameParentIsRefusedBeforeCreation() {
        assertEquals("parent_child_capacity", refusal(listOf(child("first")), child("next"), 4))
    }

    @Test fun restoredUnknownChildStillBlocksANewDispatch() {
        val restored = DispatchIndex.restored(JSONArray().put(child("lost").storageJson()).toString())
        assertEquals("Unknown", restored.single().status)
        assertEquals("parent_child_capacity", refusal(restored, child("next"), 4))
    }

    @Test fun pausedChildMustBeResolvedBeforeStartingAnother() {
        val paused = child("paused").settle("Paused", 11L, "user", "run")
        assertEquals("parent_child_capacity", refusal(listOf(paused), child("next"), 4))
    }

    @Test fun completedChildAllowsANewDispatch() {
        val completed = child("done").settle("Completed", 11L, "user", "run", "answer")
        assertNull(refusal(listOf(completed), child("next"), 4))
    }
}
