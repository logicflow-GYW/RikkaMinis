package com.rikkaminis.app.ui.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TurnEditCommitGateTest {
    @Test fun stopAfterCommitPublishesWholeUserBeforeCleanupAndNeverCallsModel() = runTest {
        val gate = TurnEditCommitGate(Any(), StandardTestDispatcher(testScheduler))
        val committed = CompletableDeferred<Unit>()
        val allowPublication = CompletableDeferred<Unit>()
        var database = "old user + old assistant"
        var history = database
        var bubble = database
        var streaming = true
        var cleanupRan = false
        var modelCalled = false
        val send = launch {
            gate.commitAndPublish({ streaming }) {
                database = "edited user"
                committed.complete(Unit)
                // The original bug is cancellation at the Main publication hop.
                allowPublication.await()
                history = database
                bubble = database
            }
            currentCoroutineContext().ensureActive()
            modelCalled = true
        }
        committed.await()
        assertTrue(gate.deferUntilPublished {
            assertEquals(database, history)
            assertEquals(database, bubble)
            cleanupRan = true
            streaming = false
        })
        send.cancel()
        runCurrent()
        assertTrue("the claim stays busy until its transcript is aligned", streaming)
        assertFalse(cleanupRan)
        allowPublication.complete(Unit)
        send.join()
        assertEquals("edited user", history)
        assertEquals(history, bubble)
        assertTrue(cleanupRan)
        assertFalse(streaming)
        assertFalse(modelCalled)
    }

    @Test fun stopBeforeCommitCannotEnterNonCancellableWrite() = runTest {
        val gate = TurnEditCommitGate(Any(), StandardTestDispatcher(testScheduler))
        var wrote = false
        val send = launch {
            currentCoroutineContext().cancel()
            gate.commitAndPublish({ true }) { wrote = true }
        }
        send.join()
        assertFalse(wrote)
        assertFalse(gate.deferUntilPublished { fail("not pending") })
    }

    @Test fun supersededClaimDoesNotCommit() = runTest {
        val gate = TurnEditCommitGate(Any(), StandardTestDispatcher(testScheduler))
        var wrote = false
        try {
            gate.commitAndPublish({ false }) { wrote = true }
            fail("revoked claim must cancel")
        } catch (_: CancellationException) { }
        assertFalse(wrote)
        assertFalse(gate.deferUntilPublished { fail("not pending") })
    }

    @Test fun rollbackStillRunsDeferredClearAndReleasesGate() = runTest {
        val gate = TurnEditCommitGate(Any(), StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val rollback = CompletableDeferred<Unit>()
        var cleared = false
        var failed = false
        val send = launch {
            try {
                gate.commitAndPublish({ true }) {
                    entered.complete(Unit)
                    rollback.await()
                    error("transaction rolled back")
                }
            } catch (_: IllegalStateException) { failed = true }
        }
        entered.await()
        assertTrue(gate.deferUntilPublished { cleared = true })
        rollback.complete(Unit)
        send.join()
        assertTrue(failed)
        assertTrue(cleared)
        assertFalse(gate.deferUntilPublished { fail("gate must be released") })
        assertEquals("next edit", gate.commitAndPublish({ true }) { "next edit" })
    }

    @Test fun deferredStopClearAndSwitchRunInOrderAgainstPublishedTranscript() = runTest {
        val gate = TurnEditCommitGate(Any(), StandardTestDispatcher(testScheduler))
        val entered = CompletableDeferred<Unit>()
        val publish = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val send = launch {
            gate.commitAndPublish({ true }) {
                entered.complete(Unit)
                publish.await()
                events.add("publish")
            }
            events.add("released")
        }
        entered.await()
        listOf("stop", "clear", "switch").forEach { action ->
            assertTrue(gate.deferUntilPublished { events.add(action) })
        }
        publish.complete(Unit)
        send.join()
        assertEquals(listOf("publish", "stop", "clear", "switch", "released"), events)
    }
}
