package com.rikkaminis.app.ui.chat

import kotlinx.coroutines.Job
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundDispatchTest {
    @Test fun `each form of foreground ownership refuses background input`() {
        val reasons = listOf(
            "session_editing", "session_has_attachments", "session_has_pastes", "session_has_draft",
            "session_busy", "session_has_queue", "session_compacting", "session_awaiting_resume",
        )
        for (n in -1 until reasons.size) {
            assertEquals(reasons.getOrNull(n), backgroundBusyReason(
                editing = n == 0, attachments = n == 1, pastes = n == 2, draft = n == 3,
                streaming = n == 4, queued = n == 5, compacting = n == 6, resumable = n == 7,
            ))
        }
    }

    @Test fun `another run cannot donate an answer or be cancelled through a stale token`() = runBlocking {
        val seen = mutableListOf<String>()
        val request = BackgroundDispatch("d2") { seen += it }
        val job = Job()
        request.attach(job)
        request.persistedUser("u2")
        request.enterRun("r2")
        request.answered("r1", "late-a1")
        request.enterRun("drain")
        request.answered("drain", "a3")
        assertNull(request.assistantMessageId)
        assertFalse(request.owns(Any(), true))
        assertFalse(request.owns(request, false))
        assertTrue(request.owns(request, true))
        job.complete()
        assertEquals("Error", request.await())
        assertFalse(request.owns(request, true))
        assertEquals(listOf("Error"), seen)
    }

    @Test fun `timeout leaves live work alone and late success settles once`() = runBlocking {
        val seen = mutableListOf<String>()
        val request = BackgroundDispatch("d") { seen += it }
        val job = Job()
        request.attach(job)
        assertNull(withTimeoutOrNull(1) { request.await() })
        assertTrue(job.isActive)
        request.persistedUser("u")
        request.enterRun("r")
        request.answered("r", "a")
        job.complete()
        request.finish("Cancelled")
        assertEquals("Completed", request.await())
        assertEquals(listOf("Completed"), seen)
        assertEquals("a", request.assistantMessageId)
    }

    @Test fun `early cancellation and budget pause both outrank any recorded answer`() = runBlocking {
        val cancelled = BackgroundDispatch("old") {}
        cancelled.attach(Job().also { it.cancel() })
        assertEquals("Cancelled", cancelled.await())
        val paused = BackgroundDispatch("paused") {}
        val job = Job()
        paused.attach(job)
        paused.persistedUser("u")
        paused.enterRun("run")
        paused.answered("run", "a")
        paused.paused("run_budget_turns")
        job.complete()
        assertEquals("Paused", paused.await())
        assertEquals("run_budget_turns", paused.pauseReason)
    }

    @Test fun `cancelled generation stays unresolved until both its job and durable stop ack finish`() = runBlocking {
        val updates = mutableListOf<String>()
        val request = BackgroundDispatch("d", generation = 7, isChild = true) { updates += it }
        val job = Job()
        request.attach(job)
        request.requireStopAcknowledgement()
        job.cancel()
        assertTrue(updates.isEmpty())
        assertNull(withTimeoutOrNull(1) { request.await() })
        request.acknowledgeStop()
        request.acknowledgeStop()
        assertEquals("Cancelled", request.await())
        assertEquals(listOf("Cancelled"), updates)
        assertEquals(7L, request.generation)
    }

    @Test fun `durable ack alone cannot terminate a still running child`() = runBlocking {
        val updates = mutableListOf<String>()
        val request = BackgroundDispatch("d") { updates += it }
        val job = Job()
        request.attach(job)
        request.requireStopAcknowledgement()
        request.acknowledgeStop()
        assertTrue(updates.isEmpty())
        assertTrue(job.isActive)
        job.cancel()
        assertEquals("Cancelled", request.await())
        assertEquals(listOf("Cancelled"), updates)
    }

    @Test fun `failed durable ack resolves an ended job as unknown exactly once`() = runBlocking {
        val updates = mutableListOf<String>()
        val request = BackgroundDispatch("d", generation = 7, isChild = true) { updates += it }
        val job = Job()
        request.attach(job)
        request.persistedUser("user")
        request.enterRun("run")
        request.requireStopAcknowledgement()
        job.cancel()
        assertTrue(updates.isEmpty())
        request.failStopAcknowledgement()
        request.failStopAcknowledgement()
        request.acknowledgeStop()
        request.finish("Cancelled")
        assertEquals("Unknown", request.await())
        assertEquals(listOf("Unknown"), updates)
        assertEquals("d", request.id)
        assertEquals(7L, request.generation)
        assertEquals("user", request.userMessageId)
        assertEquals("run", request.runId)
    }

    @Test fun `late clear chat acknowledgement cannot replace an unknown stop result`() = runBlocking {
        val updates = mutableListOf<String>()
        val request = BackgroundDispatch("d") { updates += it }
        val job = Job()
        request.attach(job)
        request.requireStopAcknowledgement()
        request.failStopAcknowledgement()
        assertEquals("Unknown", request.await())
        assertTrue(job.isActive)
        // A later conversation-clear transaction is not allowed to retroactively
        // label the original unconfirmed stop as a proved cancellation.
        request.acknowledgeStop()
        job.cancel()
        assertEquals(listOf("Unknown"), updates)
    }

    @Test fun `turn bookkeeping and durable ack still wait for actual attached job completion`() = runBlocking {
        val updates = mutableListOf<String>()
        val request = BackgroundDispatch("d") { updates += it }
        val job = Job()
        request.attach(job)
        request.persistedUser("user")
        request.enterRun("run")
        request.answered("run", "answer")
        request.requireStopAcknowledgement()
        request.finishTurn(null)
        request.acknowledgeStop()
        assertTrue(job.isActive)
        assertTrue(updates.isEmpty())
        job.complete()
        assertEquals("Cancelled", request.await())
        assertEquals(listOf("Cancelled"), updates)
    }

    @Test fun `job error during stop cannot bypass durable acknowledgement`() = runBlocking {
        val updates = mutableListOf<String>()
        val request = BackgroundDispatch("d") { updates += it }
        val job = Job()
        request.attach(job)
        request.requireStopAcknowledgement()
        job.completeExceptionally(IllegalStateException("worker ended"))
        assertTrue(updates.isEmpty())
        request.failStopAcknowledgement()
        assertEquals("Unknown", request.await())
        assertEquals(listOf("Unknown"), updates)
    }

    @Test fun `false or throwing durable clears preserve their recovery history and still try every context`() = runBlocking {
        val attempted = mutableListOf<String>()
        val discarded = mutableListOf<String>()
        val cleared = clearStoppedContexts(listOf("replacement", "database-failure", "owned"),
            clearOwned = {
                attempted += it
                when (it) {
                    "replacement" -> false
                    "database-failure" -> throw IllegalStateException("database unavailable")
                    else -> true
                }
            },
            discardHistory = { discarded += it },
        )
        assertFalse(cleared)
        assertEquals(listOf("replacement", "database-failure", "owned"), attempted)
        assertEquals(listOf("owned"), discarded)
    }

    @Test fun `blocked clear releases a cancelled waiter as unknown after failed acknowledgement`() = runBlocking {
        val updates = mutableListOf<String>()
        val request = BackgroundDispatch("d") { updates += it }
        val job = Job()
        request.attach(job)
        request.requireStopAcknowledgement()
        val durable = CompletableDeferred<Boolean>()
        val discarded = mutableListOf<String>()
        val clearing = async(start = CoroutineStart.UNDISPATCHED) {
            val cleared = clearStoppedContexts(listOf("context"), { durable.await() }, { discarded += it })
            if (cleared) request.acknowledgeStop() else request.failStopAcknowledgement()
        }
        job.cancel()
        assertTrue(updates.isEmpty())
        durable.complete(false)
        clearing.await()
        assertTrue(discarded.isEmpty())
        assertEquals("Unknown", request.await())
        assertEquals(listOf("Unknown"), updates)
    }

    @Test fun `successful clears discard only after confirmation and acknowledge cancellation`() = runBlocking {
        val operations = mutableListOf<String>()
        val request = BackgroundDispatch("d") {}
        val job = Job()
        request.attach(job)
        request.requireStopAcknowledgement()
        val cleared = clearStoppedContexts(listOf("one", "two"),
            clearOwned = { operations += "clear:$it"; true },
            discardHistory = { operations += "discard:$it" },
        )
        assertTrue(cleared)
        assertEquals(listOf("clear:one", "discard:one", "clear:two", "discard:two"), operations)
        request.acknowledgeStop()
        job.cancel()
        assertEquals("Cancelled", request.await())
    }
}
