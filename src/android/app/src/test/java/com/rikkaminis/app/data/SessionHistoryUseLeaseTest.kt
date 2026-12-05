package com.rikkaminis.app.data

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class SessionHistoryUseLeaseTest {
    @Test fun unattributedWorkerProtectsEverythingUntilItsExitIsKnown() {
        for (id in listOf(null, "", "broken")) {
            assertEquals("*", historyWorkerProtection(id, quiet = false, committed = false))
            assertNull(historyWorkerProtection(id, quiet = true, committed = false))
        }
    }

    @Test fun attributedWorkerProtectsOnlyItsSessionUntilCommitAndExit() {
        val id = "11111111-1111-4111-8111-111111111111"
        assertEquals(id, historyWorkerProtection(id, quiet = false, committed = true))
        assertEquals(id, historyWorkerProtection(id, quiet = true, committed = false))
        assertNull(historyWorkerProtection(id, quiet = true, committed = true))
    }

    @Test fun inFlightUseBlocksDeletionUntilLastUseEndsAndDoubleCloseIsHarmless() {
        val gate = SessionHistoryGate(Any())
        val first = gate.beginUse("a", "shell")!!
        val second = gate.beginUse("a", "download")!!
        assertNull(gate.acquire("a"))
        gate.acquire("b")!!.close()
        first.close(); first.close()
        assertNull("closing one owner twice must not release another owner", gate.acquire("a"))
        assertEquals("operation_in_flight", gate.reason("a"))
        second.close()
        assertNull(gate.reason("a"))
        gate.acquire("a")!!.close()
    }

    @Test fun deletionFirstRefusesNewUseAndCommittedIdsStayClosed() {
        val gate = SessionHistoryGate(Any())
        val lease = gate.acquire("a")!!
        assertNull(gate.beginUse("a", "pty"))
        gate.beginUse("b", "pty")!!.close()
        lease.close()
        gate.beginUse("a", "pty")!!.close()
        gate.committed("a")
        assertNull(gate.beginUse("a", "recovery"))
        gate.acquire("a")!!.close() // explicit residual retry remains possible
    }

    @Test fun cancellationBeforeJobBodyStillReleasesRegisteredDownload() = runBlocking {
        val gate = SessionHistoryGate(Any())
        val use = gate.beginUse("a", "download")!!
        val job = launch(start = CoroutineStart.LAZY) { error("must not run") }
        job.invokeOnCompletion { use.close() }
        assertNull(gate.acquire("a"))
        job.cancelAndJoin()
        gate.acquire("a")!!.close()
    }

    @Test fun suspendedUseReleasesAfterFailureAndDoesNotFreezeSession() = runBlocking {
        val gate = SessionHistoryGate(Any())
        val entered = CompletableDeferred<Unit>()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            val use = gate.beginUse("a", "shortcut")!!
            try { entered.complete(Unit); awaitCancellation() } finally { use.close() }
        }
        entered.await()
        assertNull(gate.acquire("a"))
        job.cancelAndJoin()
        gate.acquire("a")!!.close()
        gate.beginUse(null, "plain_terminal")!!.close()
        gate.acquire("b")!!.close()
    }
}
