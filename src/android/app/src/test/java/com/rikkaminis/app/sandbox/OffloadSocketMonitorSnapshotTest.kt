package com.rikkaminis.app.sandbox

import java.io.FileDescriptor
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real monitor methods with a scheduling seam only in the collection's read boundary.
 * No Android socket, global exception handler, production hook or synthetic monitor loop.
 */
class OffloadSocketMonitorSnapshotTest {
    /** Both paths retain the JDK's actual get/iterator implementation. The old
     * Kotlin size==1 -> get(0) path pauses AFTER size; native iteration pauses
     * AFTER capturing its immutable array. forget() then runs on the test thread.
     */
    private class SnapshotGate(private val count: Int) : CopyOnWriteArrayList<Any>() {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val armed = AtomicBoolean(true)
        private fun pauseAtSnapshot(observed: Int) {
            if (observed == count && Thread.currentThread().name == "native-offload-monitor" &&
                armed.compareAndSet(true, false)
            ) {
                reached.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "test did not release snapshot" }
            }
        }
        override val size: Int
            get() = super.size.also { pauseAtSnapshot(it) }
        override fun iterator(): MutableIterator<Any> {
            val snapshot = super.iterator()
            pauseAtSnapshot(super.size)
            return snapshot
        }
    }

    private fun installGate(monitor: OffloadSocketMonitor, gate: SnapshotGate) {
        OffloadSocketMonitor::class.java.getDeclaredField("entries").apply {
            isAccessible = true
            set(monitor, gate)
        }
    }
    private fun worker(monitor: OffloadSocketMonitor): Thread? =
        OffloadSocketMonitor::class.java.getDeclaredField("thread").run {
            isAccessible = true
            get(monitor) as Thread?
        }
    private fun await(latch: CountDownLatch, message: String) =
        assertTrue(message, latch.await(5, TimeUnit.SECONDS))
    private fun complete(context: OffloadCallContext) {
        assertTrue(context.beginWork())
        assertTrue(context.handlerFinished())
        assertTrue(context.beginResponse())
        assertTrue(context.complete())
    }

    @Test
    fun singleConnectionCompletionBetweenSnapshotAndVisitDoesNotCrashActualMonitor() {
        val visitedOrFailed = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val visits = AtomicInteger()
        val context = OffloadCallContext(120101, null)
        val monitor = OffloadSocketMonitor(pollMillis = 1, probe = {
            visits.incrementAndGet()
            visitedOrFailed.countDown()
            false
        })
        val gate = SnapshotGate(1)
        installGate(monitor, gate)
        monitor.start()
        val thread = checkNotNull(worker(monitor))
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
            failure.set(error)
            visitedOrFailed.countDown()
        }
        try {
            monitor.watch(FileDescriptor(), context)
            await(gate.reached, "the ACTUAL monitor reached its snapshot boundary")
            complete(context)
            monitor.forget(context)
            assertEquals(0, monitor.watchedCount())
            gate.release.countDown()
            await(visitedOrFailed, "the snapshot must be visited or report its uncaught failure")
            assertNull("actual monitor must not crash after the sole entry is forgotten", failure.get())
            assertTrue("native snapshot still visits its captured entry, not a skipped loop", visits.get() > 0)
            assertTrue("monitor survives the legal single-entry interleaving", thread.isAlive)
            assertFalse("a completed reply is not cancelled by a stale snapshot", context.isCancelled)
        } finally {
            gate.release.countDown()
            monitor.stop()
        }
    }

    @Test
    fun emptyMonitorRemainsLiveAndStartIsIdempotent() {
        val cancelled = CountDownLatch(1)
        val monitor = OffloadSocketMonitor(pollMillis = 1, probe = { false })
        val context = OffloadCallContext(120102, null)
        context.addCancellationListener { cancelled.countDown() }
        monitor.start()
        val first = worker(monitor)
        try {
            monitor.start()
            assertSame("repeated start must not replace or add a monitor", first, worker(monitor))
            assertEquals(0, monitor.watchedCount())
            monitor.watch(FileDescriptor(), context)
            await(cancelled, "an initially empty loop must observe a later socket HUP")
            assertTrue(context.isCancelled)
            assertTrue(checkNotNull(first).isAlive)
        } finally {
            monitor.stop()
        }
    }

    @Test
    fun twoConnectionSnapshotAllowsForgetAndANewWatch() {
        val gate = SnapshotGate(2)
        val firstFd = FileDescriptor()
        val secondFd = FileDescriptor()
        val thirdFd = FileDescriptor()
        val activeSnapshot = AtomicBoolean(false)
        val secondCancelled = CountDownLatch(1)
        val thirdCancelled = CountDownLatch(1)
        val first = OffloadCallContext(120103, null)
        val second = OffloadCallContext(120104, null)
        val third = OffloadCallContext(120105, null)
        second.addCancellationListener { secondCancelled.countDown() }
        third.addCancellationListener { thirdCancelled.countDown() }
        val monitor = OffloadSocketMonitor(pollMillis = 1, probe = { fd ->
            !activeSnapshot.get() || fd === firstFd
        })
        installGate(monitor, gate)
        monitor.start()
        try {
            monitor.watch(firstFd, first)
            monitor.watch(secondFd, second)
            await(gate.reached, "the two-connection snapshot was captured")
            complete(first)
            monitor.forget(first)
            monitor.watch(thirdFd, third)
            activeSnapshot.set(true)
            gate.release.countDown()
            await(secondCancelled, "the second captured socket still gets checked")
            await(thirdCancelled, "a newly watched socket gets checked in the next snapshot")
            assertFalse(first.isCancelled)
            assertEquals(2, monitor.watchedCount())
        } finally {
            gate.release.countDown()
            monitor.stop()
        }
    }

    @Test
    fun slowLiveProbeDoesNotBlockForgetOrWatchAndDoesNotCancel() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val changed = CountDownLatch(1)
        val deadCancelled = CountDownLatch(1)
        val slowFd = FileDescriptor()
        val live = OffloadCallContext(120106, null)
        val dead = OffloadCallContext(120107, null)
        dead.addCancellationListener { deadCancelled.countDown() }
        val monitor = OffloadSocketMonitor(pollMillis = 1, probe = { fd ->
            if (fd === slowFd) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                true
            } else false
        })
        monitor.start()
        var writer: Thread? = null
        try {
            monitor.watch(slowFd, live)
            await(entered, "slow live probe entered")
            assertFalse("simply slow is not disconnected", live.isCancelled)
            writer = Thread {
                monitor.forget(live)
                monitor.watch(FileDescriptor(), dead)
                changed.countDown()
            }.apply { start() }
            await(changed, "probe must run outside the writer lock")
            assertFalse("forget is not cancellation", live.isCancelled)
            release.countDown()
            await(deadCancelled, "monitor resumes after the slow live probe")
            assertFalse(live.isCancelled)
        } finally {
            release.countDown()
            writer?.join(5_000)
            monitor.stop()
        }
    }

    @Test
    fun shutdownDuringProbeCancelsOnceAndStopIsIdempotent() {
        val entered = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val release = CountDownLatch(1)
        val notifications = AtomicInteger()
        val context = OffloadCallContext(120108, null)
        context.addCancellationListener {
            notifications.incrementAndGet()
            cancelled.countDown()
            release.countDown()
        }
        val monitor = OffloadSocketMonitor(pollMillis = 1, probe = {
            entered.countDown()
            // Only this injected blocking probe can be interrupted by stop;
            // the real Android poll is non-blocking and is not emulated here.
            try { release.await(5, TimeUnit.SECONDS) } catch (_: InterruptedException) { }
            true
        })
        monitor.start()
        val thread = checkNotNull(worker(monitor))
        val failure = AtomicReference<Throwable?>()
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> failure.set(error) }
        try {
            monitor.watch(FileDescriptor(), context)
            await(entered, "stop races a real in-progress monitor iteration")
            monitor.stop()
            await(cancelled, "shutdown must propagate cancellation")
            monitor.stop()
            assertEquals(1, notifications.get())
            assertEquals(0, monitor.watchedCount())
            assertFalse("the monitor exits after shutdown", thread.isAlive)
            assertNull("shutdown must not leak an injected probe failure", failure.get())
            val late = OffloadCallContext(120109, null)
            monitor.watch(FileDescriptor(), late)
            assertTrue(late.isCancelled)
            assertEquals(0, monitor.watchedCount())
        } finally {
            release.countDown()
            monitor.stop()
        }
    }

    @Test
    fun nullDescriptorIsNotADeadSocketAndCompletedRequestIsNotCancelled() {
        val checked = CountDownLatch(1)
        val probes = AtomicInteger()
        val unknown = OffloadCallContext(120110, null)
        val completed = OffloadCallContext(120111, null)
        complete(completed)
        val monitor = OffloadSocketMonitor(pollMillis = 1, probe = {
            probes.incrementAndGet()
            checked.countDown()
            false
        })
        monitor.start()
        try {
            monitor.watch(null, unknown)
            monitor.watch(FileDescriptor(), completed)
            await(checked, "the monitor checks the real descriptor")
            assertFalse(unknown.isCancelled)
            assertFalse(completed.isCancelled)
            assertTrue(probes.get() > 0)
        } finally {
            monitor.stop()
        }
        assertTrue("shutdown still cancels an uncompleted null-fd request", unknown.isCancelled)
        assertFalse(completed.isCancelled)
    }
}
