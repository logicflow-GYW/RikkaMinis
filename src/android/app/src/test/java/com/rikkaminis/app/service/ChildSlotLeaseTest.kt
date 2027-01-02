package com.rikkaminis.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChildSlotLeaseTest {
    private val slots = SessionConcurrencyManager

    @Before fun reset() {
        slots.resetForTesting()
        MemoryPressureGate.metricsReader = { MemoryPressureGate.Metrics(0L, 147L) }
        MemoryPressureGate.reclaimHook = {}
        MemoryPressureGate.pressureListener = { _, _, _, _ -> }
    }

    @Test fun `parents occupying all slots can each run a child and reclaim their original lease`() = runTest {
        val parents = (1..slots.effectiveMax).associate { "p$it" to slots.acquireSlot("p$it") }
        val children = parents.keys.map { parent ->
            async {
                slots.awaitingChild(parent) {
                    val id = slots.acquireSlot("child-$parent")
                    try {
                        assertFalse(parent in slots.runningSessions.value)
                        assertEquals(slots.effectiveMax, slots.occupancy().active)
                    } finally {
                        slots.releaseSlot("child-$parent", id)
                    }
                }
            }
        }
        children.forEach { it.await() }
        assertEquals(parents.keys, slots.runningSessions.value)
        parents.forEach { (session, id) -> slots.releaseSlot(session, id) }
        assertEquals(0, slots.occupancy().total)
    }

    @Test fun `cancel while waiting for a child cannot release a new run in the same session`() = runTest {
        val parent = launch {
            val lease = slots.acquireSlot("session")
            try {
                slots.awaitingChild("session") { awaitCancellation() }
            } finally {
                slots.releaseSlot("session", lease)
            }
        }
        runCurrent()
        val replacement = slots.acquireSlot("session")
        parent.cancelAndJoin()
        assertEquals(1, slots.occupancy().active)
        assertEquals(setOf("session"), slots.runningSessions.value)
        slots.releaseSlot("session", replacement)
        assertEquals(0, slots.occupancy().total)
    }

    @Test fun `cancel in the parent's FIFO reacquire leaves the replacement and other holders active`() = runTest {
        val other = slots.acquireSlot("other")
        val completed = CompletableDeferred<Unit>()
        val parent = launch {
            val original = slots.acquireSlot("s")
            try {
                slots.awaitingChild("s") { completed.await() }
            } finally {
                slots.releaseSlot("s", original)
            }
        }
        runCurrent()
        val replacement = slots.acquireSlot("s")
        completed.complete(Unit)
        runCurrent()
        assertTrue(slots.isSuspended("s"))
        parent.cancelAndJoin()
        assertFalse(slots.isSuspended("s"))
        assertEquals(2, slots.occupancy().active)
        slots.releaseSlot("s", replacement)
        slots.releaseSlot("other", other)
        assertEquals(0, slots.occupancy().total)
    }

    @Test fun `cancel after parent promotion before resume preserves the replacement lease`() = runTest {
        val holder = slots.acquireSlot("holder")
        val completed = CompletableDeferred<Unit>()
        val parent = launch {
            val lease = slots.acquireSlot("s")
            try {
                slots.awaitingChild("s") { completed.await() }
            } finally {
                slots.releaseSlot("s", lease)
            }
        }
        runCurrent()
        val replacement = slots.acquireSlot("s")
        completed.complete(Unit)
        runCurrent()
        assertTrue(slots.isSuspended("s"))
        slots.releaseSlot("holder", holder)
        parent.cancelAndJoin()
        assertFalse(slots.isSuspended("s"))
        assertEquals(1, slots.occupancy().active)
        slots.releaseSlot("s", replacement)
        assertEquals(0, slots.occupancy().total)
    }

    @Test fun `native waits defer only for an active parent at effective capacity`() = runTest {
        val a = slots.acquireSlot("a")
        assertFalse(slots.saturatedParent("a"))
        val b = slots.acquireSlot("b")
        assertTrue(slots.saturatedParent("a"))
        assertFalse(slots.saturatedParent("idle"))
        slots.releaseSlot("b", b)
        assertFalse(slots.saturatedParent("a"))
        slots.releaseSlot("a", a)
    }

    @Test fun `failure restores the parent behind an existing waiter`() = runTest {
        val holder = slots.acquireSlot("holder")
        val lease = slots.acquireSlot("p")
        val earlier = async { slots.acquireSlot("earlier") }
        runCurrent()
        val parent = async {
            runCatching { slots.awaitingChild("p") { error("child failure") } }.exceptionOrNull()
        }
        runCurrent()
        assertTrue(slots.isSuspended("p"))
        assertFalse(parent.isCompleted)
        slots.releaseSlot("earlier", earlier.await())
        assertEquals("child failure", parent.await()?.message)
        assertTrue("p" in slots.runningSessions.value)
        slots.releaseSlot("p", lease)
        slots.releaseSlot("holder", holder)
        assertEquals(0, slots.occupancy().total)
    }

    @Test fun `parent deadline includes FIFO reacquire and never releases the replacement`() = runTest {
        val holder = slots.acquireSlot("holder")
        val original = slots.acquireSlot("parent")
        val completed = CompletableDeferred<Unit>()
        val parent = async {
            runCatching {
                slots.awaitingChild("parent", remainingMs = { (100 - testScheduler.currentTime).coerceAtLeast(0) }) {
                    completed.await()
                }
            }.exceptionOrNull()
        }
        runCurrent()
        val replacement = slots.acquireSlot("parent")
        completed.complete(Unit)
        runCurrent()
        assertTrue(slots.isSuspended("parent"))
        val error = parent.await()
        assertTrue(error is ParentSlotDeadlineExceeded)
        assertEquals(100L, testScheduler.currentTime)
        slots.releaseSlot("parent", original)
        assertFalse(slots.isSuspended("parent"))
        assertEquals(2, slots.occupancy().active)
        slots.releaseSlot("parent", replacement)
        slots.releaseSlot("holder", holder)
        assertEquals(0, slots.occupancy().total)
    }

    @Test fun `parent deadline covers elevated memory delay before reacquire too`() = runTest {
        val original = slots.acquireSlot("parent")
        val error = runCatching {
            slots.awaitingChild("parent", remainingMs = { (100 - testScheduler.currentTime).coerceAtLeast(0) }) {
                MemoryPressureGate.metricsReader = { MemoryPressureGate.Metrics(700L, 847L) }
                "child response"
            }
        }.exceptionOrNull()
        assertTrue(error is ParentSlotDeadlineExceeded)
        assertEquals(100L, testScheduler.currentTime)
        slots.releaseSlot("parent", original)
        assertEquals(0, slots.occupancy().total)
    }
}
