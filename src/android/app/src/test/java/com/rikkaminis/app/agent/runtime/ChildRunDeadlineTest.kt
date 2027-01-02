package com.rikkaminis.app.agent.runtime

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ChildRunDeadlineTest {
    @Test fun internalExpiryRemainsVisibleToCancelledProviderCleanup() = runTest {
        val b = AgentExecutionBudget(0, 10, 1, 1, 1, 1, 1, 1, null) { testScheduler.currentTime }
        var interrupted = false
        try {
            ChildRunDeadline(b).within {
                try { delay(1000) } finally {
                    interrupted = currentCoroutineContext()[ChildOperationDeadline]?.expired == true
                }
            }
            fail("deadline must interrupt work")
        } catch (_: ChildRunDeadlineExceeded) { }
        assertTrue(interrupted)
        assertEquals(10L, testScheduler.currentTime)
    }
}
