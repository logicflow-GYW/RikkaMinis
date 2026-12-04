package com.rikkaminis.app.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [gpt62-badge-atomic-1204] The revision gate must not be a "check, unlock,
 * write" pair: that shape is exactly the race it was introduced to close.
 */
class SessionBadgeRevisionTest {

    @Test
    fun aStaleSnapshotIsRefused() {
        val snapshot = SessionBadgeRevision.current()
        assertEquals("current", SessionBadgeRevision.ifCurrent(snapshot) { "current" })
        SessionBadgeRevision.bump()
        assertNull(SessionBadgeRevision.ifCurrent(snapshot) { "stale write applied" })
    }

    @Test
    fun aBumpCannotLandBetweenTheCheckAndTheWrite() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bumpFinished = CountDownLatch(1)
        val holder = thread(name = "revision-gate-holder") {
            SessionBadgeRevision.withLock {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        try {
            assertTrue("gate holder did not enter", entered.await(2, TimeUnit.SECONDS))
            val bumper = thread(name = "revision-gate-bump") {
                SessionBadgeRevision.bump()
                bumpFinished.countDown()
            }
            // If bump is inside the same lock as the gate, it must still be
            // waiting while the holder is inside the critical section.
            assertFalse(
                "bump completed while the revision gate was held",
                bumpFinished.await(250, TimeUnit.MILLISECONDS),
            )
            release.countDown()
            assertTrue("bump did not resume after release", bumpFinished.await(2, TimeUnit.SECONDS))
            bumper.join(2_000)
        } finally {
            release.countDown()
            holder.join(2_000)
        }
    }
}
