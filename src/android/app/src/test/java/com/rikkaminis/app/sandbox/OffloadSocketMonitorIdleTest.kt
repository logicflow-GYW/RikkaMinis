package com.rikkaminis.app.sandbox

import java.io.FileDescriptor
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OffloadSocketMonitorIdleTest {
    // As in OffloadSocketMonitorSnapshotTest, observe the real worker, not a test loop.
    private fun worker(monitor: OffloadSocketMonitor): Thread =
        OffloadSocketMonitor::class.java.getDeclaredField("thread").run {
            isAccessible = true
            get(monitor) as Thread
        }

    private fun awaitState(thread: Thread, state: Thread.State) {
        val start = System.nanoTime()
        while (thread.state != state && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5)) {
            Thread.sleep(1)
        }
        assertEquals(state, thread.state)
    }

    @Test
    fun idleHasNoTimerAndFirstWatchWakesAfterStartupAndLastForget() {
        // Much longer than the test deadline: a successful probe must be event-driven.
        val live = FileDescriptor()
        val checked = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val monitor = OffloadSocketMonitor(pollMillis = 60_000) { fd ->
            if (fd === live) checked.countDown()
            fd === live
        }
        val first = OffloadCallContext(1, null)
        val next = OffloadCallContext(2, null)
        next.addCancellationListener { cancelled.countDown() }
        monitor.start()
        val thread = worker(monitor)
        try {
            awaitState(thread, Thread.State.WAITING)
            monitor.watch(live, first)
            assertTrue(checked.await(5, TimeUnit.SECONDS))
            awaitState(thread, Thread.State.TIMED_WAITING)
            monitor.forget(first)
            awaitState(thread, Thread.State.WAITING)
            monitor.watch(FileDescriptor(), next)
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            monitor.forget(next)
            awaitState(thread, Thread.State.WAITING)
        } finally {
            monitor.stop()
        }
        assertFalse(thread.isAlive)
        assertFalse(first.isCancelled)
        assertTrue(next.isCancelled)
    }

    @Test
    fun emptyThenWatchDuringProbeDoesNotLoseTheWakeup() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val slow = FileDescriptor()
        val monitor = OffloadSocketMonitor(pollMillis = 60_000) { fd ->
            if (fd === slow) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            fd === slow
        }
        val old = OffloadCallContext(3, null)
        val fresh = OffloadCallContext(4, null)
        fresh.addCancellationListener { cancelled.countDown() }
        monitor.start()
        try {
            monitor.watch(slow, old)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            monitor.forget(old)
            monitor.watch(FileDescriptor(), fresh)
            release.countDown()
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertFalse(old.isCancelled)
        } finally {
            release.countDown()
            monitor.stop()
        }
    }

    @Test
    fun aLiveConnectionIsStillPolledUntilHangupAfterRestart() {
        val probes = AtomicInteger()
        val cancelled = CountDownLatch(1)
        val monitor = OffloadSocketMonitor(pollMillis = 10) { probes.incrementAndGet() < 3 }
        val context = OffloadCallContext(5, null)
        context.addCancellationListener { cancelled.countDown() }
        monitor.start()
        monitor.stop()
        monitor.start()
        try {
            monitor.watch(FileDescriptor(), context)
            assertTrue(cancelled.await(5, TimeUnit.SECONDS))
            assertTrue(probes.get() >= 3)
            assertTrue(context.isCancelled)
        } finally {
            monitor.stop()
        }
    }
}
