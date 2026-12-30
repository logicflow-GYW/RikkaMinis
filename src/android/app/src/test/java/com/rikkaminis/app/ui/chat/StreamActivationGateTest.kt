package com.rikkaminis.app.ui.chat

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamActivationGateTest {
    @Test
    fun `stop while queued prevents activation after the slot arrives`() {
        val lock = Any()
        val slotAcquired = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        var streaming = true
        var activations = 0
        try {
            val attempt = synchronized(lock) {
                val queued = executor.submit<Boolean> {
                    slotAcquired.countDown()
                    activateStreamClaim(lock, claimStillOwned = {
                        assertTrue(Thread.holdsLock(lock))
                        streaming
                    }) { activations++ }
                }
                assertTrue(slotAcquired.await(5, TimeUnit.SECONDS))
                // cancelStream owns this monitor while settling the queued run.
                streaming = false
                queued
            }
            assertFalse(attempt.get(5, TimeUnit.SECONDS))
            assertEquals(0, activations)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `activation finishes before a concurrent stop can settle it`() {
        val lock = Any()
        val activationEntered = CountDownLatch(1)
        val stopAttempted = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val events = mutableListOf<String>()
        try {
            val activation = executor.submit<Boolean> {
                activateStreamClaim(lock, claimStillOwned = {
                    assertTrue("claim check must share the Stop monitor", Thread.holdsLock(lock))
                    true
                }) {
                    activationEntered.countDown()
                    assertTrue(stopAttempted.await(5, TimeUnit.SECONDS))
                    assertTrue("Stop cannot split the check from activation", Thread.holdsLock(lock))
                    events.add("active")
                }
            }
            assertTrue(activationEntered.await(5, TimeUnit.SECONDS))
            val stop = executor.submit {
                stopAttempted.countDown()
                synchronized(lock) { events.add("cancelled") }
            }
            assertTrue(activation.get(5, TimeUnit.SECONDS))
            stop.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("active", "cancelled"), events)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `a fresh claim can activate after the stopped claim was rejected`() {
        val lock = Any()
        val stoppedToken = Any()
        var currentToken = stoppedToken
        var streaming = false
        var activations = 0
        assertFalse(activateStreamClaim(lock, { streaming && currentToken === stoppedToken }) { activations++ })
        val nextToken = Any()
        synchronized(lock) {
            currentToken = nextToken
            streaming = true
        }
        assertFalse(activateStreamClaim(lock, { streaming && currentToken === stoppedToken }) { activations++ })
        assertTrue(activateStreamClaim(lock, { streaming && currentToken === nextToken }) { activations++ })
        assertEquals(1, activations)
    }

    @Test
    fun `all five slot owners activate through the same claim gate`() {
        val sites = listOf(
            Triple("ChatViewModel.kt", "fun sendMessage(", "activateClaimedStream(sendEpoch, claimToken)"),
            Triple("ChatViewModel.kt", "fun resume()", "activateClaimedStream(sendEpoch, claimToken)"),
            Triple("ChatRetryOps.kt", "internal fun ChatViewModel.retryLast()", "activateClaimedStream(sendEpoch, claimToken)"),
            Triple("ChatQueueInterruption.kt", "internal fun ChatViewModel.resumeQueueAfterCancel()", "activateClaimedStream(launchEpoch, claimToken)"),
            Triple("ChatTurnPersistence.kt", "internal suspend fun ChatViewModel.runRerunStreamTail(", "activateClaimedStream(sendEpoch, claimToken)"),
        )
        for ((file, declaration, call) in sites) {
            val body = ChatSourceSlices.function(file, declaration)
            val acquire = body.indexOf("val slotRunId = SessionConcurrencyManager.acquireSlot(activeSessionId)")
            val activate = body.indexOf(call)
            assertTrue("$file must recheck after acquiring the concurrency slot", acquire >= 0 && activate > acquire)
            assertTrue("$file must keep activation inside slot-owning try/finally",
                body.substring(acquire, activate).contains("try {") &&
                    body.substring(activate).contains("SessionConcurrencyManager.releaseSlot(activeSessionId, slotRunId)"))
            assertFalse("$file may not bypass the gate", body.contains("SessionActivityTracker.setActive("))
        }
        val helper = ChatSourceSlices.function("ChatTurnPersistence.kt", "internal suspend fun ChatViewModel.activateClaimedStream(")
        assertTrue(helper.contains("val streamContext = coroutineContext"))
        assertTrue(helper.contains("lock = _isStreaming"))
        assertTrue(helper.contains("streamContext[Job]?.isActive != false"))
        assertTrue(helper.contains("streamClaimStillOwned("))
        assertTrue(helper.contains("SessionActivityTracker.setActive("))
        assertTrue(helper.contains("if (!activated) throw CancellationException("))
    }
}
