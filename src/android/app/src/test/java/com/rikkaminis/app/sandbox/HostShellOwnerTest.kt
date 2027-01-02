package com.rikkaminis.app.sandbox

import org.junit.Assert.*
import org.junit.Test

class HostShellOwnerTest {
    @Test fun capturedOwnerCannotFollowAReplacementProcessOrRunEvenWhenPidIsReused() {
        val originalProcess = Any()
        var process = originalProcess
        var run = "original"
        val owner = HostShellOwner("session", run) { process === originalProcess && run == "original" }
        assertTrue(owner.isCurrent())
        run = "new"
        assertFalse(owner.isCurrent())
        run = "original"
        process = Any() // Same numeric PID does not give a replacement Process the old lease.
        assertFalse(owner.isCurrent())
        assertEquals("session", owner.sessionId)
        assertEquals("original", owner.runId)
    }
}
