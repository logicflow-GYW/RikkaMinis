package com.rikkaminis.app.data

import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SessionHistoryPolicyTest {
    private val now = 1_800_000_000_000L
    private val cutoff = now - 604_800_000L
    private fun row(activity: Long = cutoff - 1) = SessionHistoryMetadata(
        "11111111-1111-4111-8111-111111111111", "old", 1, activity, null, null, 0, false)

    @Test fun strictlyOlderByOneMillisecondIsEligible() { assertNull(SessionHistoryPolicy.protection(row(), now)) }
    @Test fun equalBoundaryRemainsLocked() { assertEquals("recent_activity", SessionHistoryPolicy.protection(row(cutoff), now)) }
    @Test fun oneMillisecondNewerRemainsLocked() { assertEquals("recent_activity", SessionHistoryPolicy.protection(row(cutoff + 1), now)) }
    @Test fun newMessageProtectsOldSessionMetadata() { assertEquals("recent_activity", SessionHistoryPolicy.protection(row().copy(messageActivity = now - 1000), now)) }
    @Test fun editRenameModelAndCompactTouchRelock() {
        for (r in listOf(row().copy(updatedAt = now - 1000), row().copy(compactActivity = now - 1000), row().copy(messageActivity = now - 1000)))
            assertEquals("recent_activity", SessionHistoryPolicy.protection(r, now))
    }
    @Test fun pinnedIsPermanentEvenForAncientRows() { assertEquals("pinned", SessionHistoryPolicy.protection(row().copy(pinned = true), now)) }
    @Test fun shortcutIsProtectedAndOrdinaryCopiesAreNot() {
        assertEquals("referenced_by_shortcut", SessionHistoryPolicy.protection(row().copy(shortcutReference = true), now))
        assertNull(SessionHistoryPolicy.protection(row(), now))
    }
    @Test fun invalidAndFutureTimesCannotBecomeZeroAge() {
        for (r in listOf(row().copy(createdAt = 0), row().copy(updatedAt = -1), row().copy(messageActivity = now + 1), row().copy(invalidTimes = true)))
            assertEquals("invalid_or_future_time", SessionHistoryPolicy.protection(r, now))
    }
    @Test fun timezoneDoesNotChangeRollingMilliseconds() {
        val old = java.util.TimeZone.getDefault()
        try { for (zone in listOf("UTC", "Asia/Singapore", "America/New_York")) {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone(zone))
            assertNull(SessionHistoryPolicy.protection(row(), now))
        } } finally { java.util.TimeZone.setDefault(old) }
    }
    @Test fun batchClockBackwardsAndForwardJumpAreRejected() {
        assertFalse(SessionHistoryClock(now, 1000).unchanged(now - 1, 1001))
        assertFalse(SessionHistoryClock(now, 1000).unchanged(now + 5000, 1001))
        assertTrue(SessionHistoryClock(now, 1000).unchanged(now + 5000, 6000))
    }
    @Test fun fullUuidExplicitIdsOnlyAndDeduplicated() {
        val id = row().id
        assertEquals(listOf(id), SessionHistoryPolicy.ids("$id,$id"))
        for (s in listOf("", "$id,", ",$id", "*", "../$id", id.take(8), " $id")) {
            try { SessionHistoryPolicy.ids(s); fail(s) } catch (_: IllegalArgumentException) { }
        }
    }
    @Test fun keysetCovers237IdenticalTimestamps() {
        val rows = (1..237).map { row().copy(id = UUID(0, it.toLong()).toString()) }
        var cursor: SessionHistoryPolicy.Cursor? = null
        val seen = arrayListOf<String>()
        do {
            val page = SessionHistoryPolicy.page(rows.reversed(), cursor, 100).take(100)
            if (page.isEmpty()) break
            seen.addAll(page.map { it.id })
            cursor = page.last().let { SessionHistoryPolicy.Cursor(it.lockActivity, it.id) }
            assertEquals(cursor, SessionHistoryPolicy.Cursor.decode(cursor.encode()))
        } while (seen.size < 237)
        assertEquals(237, seen.size); assertEquals(237, seen.toSet().size)
    }
    @Test fun cursorIsPositionNotSnapshotOrAuthority() {
        val first = row().copy(id = UUID(0, 1).toString())
        val second = first.copy(id = UUID(0, 2).toString())
        val cursor = SessionHistoryPolicy.Cursor(first.lockActivity, first.id)
        assertEquals(listOf(second), SessionHistoryPolicy.page(listOf(first, second), cursor, 100))
        assertEquals(listOf(second.copy(updatedAt = now)), SessionHistoryPolicy.page(listOf(second.copy(updatedAt = now)), cursor, 100))
    }
    /**
     * Usability property, not just safety: an owner that STARTED (VM opened, a
     * shell ran, a browser bound) must not freeze its session for the rest of
     * the process. The green commit before this one kept an owners ledger that
     * only grew, so every session ever opened — and, via `unknownOwner`, every
     * session after any plain terminal — answered "skipped" forever.
     */
    @Test fun startedOwnersDoNotFreezeTheSessionAfterTheyAreGone() {
        val gate = SessionHistoryGate(Any())
        for (kind in listOf("vm_owner", "shell_owner", "pty_owner", "browser_owner", "headless_owner")) {
            assertTrue(kind, gate.admit("a", kind))
        }
        assertTrue(gate.admit(null, "pty_owner"))
        val lease = gate.acquire("a") ?: fail("a session whose owners are gone must be acquirable") as Nothing
        lease.close()
    }

    @Test fun leaseIsPerSessionAndRefusedOnlyWhileHeld() {
        val gate = SessionHistoryGate(Any())
        val a = gate.acquire("a")!!
        assertFalse(gate.admit("a", "open")); assertNull(gate.acquire("a"))
        gate.acquire("b")!!.close()
        a.close(); assertTrue(gate.admit("a", "open"))
    }
    @Test fun deletionBeforeEveryOwnerBlocksNewEntry() {
        for (kind in listOf("open", "headless", "shell", "pty", "browser", "download", "recovery")) {
            val gate = SessionHistoryGate(Any()); val lease = gate.acquire("a")!!
            assertFalse(kind, gate.admit("a", kind)); assertTrue(gate.admit("b", kind))
            lease.close(); assertTrue(gate.admit("a", kind))
        }
    }
    @Test fun unboundTerminalNeitherBlocksTargetsNorResurrectsCommitted() {
        val gate = SessionHistoryGate(Any())
        assertTrue(gate.admit(null, "pty"))
        val lease = gate.acquire("a")!!; lease.close()
        assertTrue(gate.admit("a", "open"))
        gate.committed("b"); assertFalse(gate.admit("b", "open"))
    }
    @Test fun deterministicTwoThreadAdmissionHasNoCheckCreateGap() {
        val monitor = Any(); val gate = SessionHistoryGate(monitor)
        val acquired = CountDownLatch(1); val tested = CountDownLatch(1)
        val t = Thread { val lease = gate.acquire("a")!!; acquired.countDown(); assertTrue(tested.await(3, TimeUnit.SECONDS)); lease.close() }
        t.start(); assertTrue(acquired.await(3, TimeUnit.SECONDS)); assertFalse(gate.admit("a", "open")); tested.countDown(); t.join()
    }
    @Test fun committedIdCannotReopenButExplicitResidualRetryCanAcquire() {
        val gate = SessionHistoryGate(Any()); gate.committed("a"); assertFalse(gate.admit("a", "open"))
        gate.acquire("a")!!.close()
    }
}

class SessionHistoryCleanupTest {
    private val id = "11111111-1111-4111-8111-111111111111"
    private val now = 1_800_000_000_000L
    private class FakePorts(val id: String) : SessionHistoryCleanup.Ports {
        var row: SessionHistoryMetadata? = SessionHistoryMetadata(id, "old", 1, 2, null, null, 1, false)
        var busy: String? = null
        var deletes = 0; var fileCalls = 0; var invalidations = 0
        var failFiles = false; var failCleanup = false; var unsafe = false
        var beforeDelete: () -> Unit = {}
        override fun acquire(id: String) = AutoCloseable { }
        override suspend fun metadata(id: String) = row
        override suspend fun protection(id: String) = busy
        override fun prepareFiles(id: String): Any { if (unsafe) error("unknown"); return id }
        override suspend fun deleteDatabase(id: String, invocationTime: Long): String? {
            beforeDelete(); val current = row ?: return "already_absent"
            SessionHistoryPolicy.protection(current, invocationTime)?.let { return it }
            deletes++; row = null; return null
        }
        override fun databaseCommitted(id: String) { }
        override suspend fun deleteFiles(plan: Any): Boolean { fileCalls++; return !failFiles }
        override suspend fun cleanup(id: String) = mapOf("hook" to !failCleanup)
        override fun invalidate() { invalidations++ }
    }
    private fun rig(): Triple<FakePorts, SessionHistoryReceipts, SessionHistoryCleanup> {
        val p = FakePorts(id); val receipts = SessionHistoryReceipts(Files.createTempDirectory("history-receipts").toFile())
        return Triple(p, receipts, SessionHistoryCleanup(p, receipts, { now }, { 100L }))
    }
    @Test fun normalColdDeletionActuallyRunsAllStages() = runBlocking {
        val (p, receipts, cleaner) = rig(); val r = cleaner.run(listOf(id), false) { false }.single()
        assertEquals("deleted", r.status); assertTrue(r.dbDeleted); assertEquals(1, p.deletes)
        assertEquals(1, p.fileCalls); assertEquals(1, p.invalidations); assertEquals("done", receipts.read(id)?.stage)
    }
    @Test fun dryRunAndPreCancelledDoNotDeleteOrWriteReceipts() = runBlocking {
        val (p, receipts, cleaner) = rig()
        assertEquals("eligible", cleaner.run(listOf(id), true) { false }.single().status)
        assertEquals("skipped", cleaner.run(listOf(id), false) { true }.single().status)
        assertEquals(0, p.deletes); assertEquals(0, p.fileCalls); assertNull(receipts.read(id))
    }
    @Test fun previewThenMessageOrPinChangeIsRecheckedInsideTransaction() = runBlocking {
        for (pin in listOf(false, true)) {
            val (p, _, cleaner) = rig(); p.beforeDelete = { p.row = p.row!!.copy(updatedAt = now - 1, pinned = pin) }
            assertEquals("skipped", cleaner.run(listOf(id), false) { false }.single().status)
            assertEquals(0, p.deletes); assertEquals(0, p.fileCalls)
        }
    }
    @Test fun unsafeFilesRejectBeforeDeletingDatabase() = runBlocking {
        val (p, _, cleaner) = rig(); p.unsafe = true
        assertEquals("unsafe_files", cleaner.run(listOf(id), false) { false }.single().reason)
        assertEquals(0, p.deletes)
    }
    @Test fun dbCommittedFilesFailureIsPartialAndDurableRetryConverges() = runBlocking {
        val (p, receipts, cleaner) = rig(); p.failFiles = true
        val first = cleaner.run(listOf(id), false) { false }.single()
        assertEquals("partial", first.status); assertTrue(first.dbDeleted)
        assertTrue(receipts.read(id)!!.dbDeleted)
        p.failFiles = false
        assertEquals("deleted", cleaner.run(listOf(id), false) { false }.single().status)
        assertEquals(1, p.deletes); assertEquals(2, p.fileCalls)
        assertEquals("already_absent", cleaner.run(listOf(id), false) { false }.single().status)
    }
    @Test fun hookFailureIsNotMaskedByFilesSuccess() = runBlocking {
        val (p, _, cleaner) = rig(); p.failCleanup = true
        val r = cleaner.run(listOf(id), false) { false }.single()
        assertEquals("partial", r.status); assertEquals("partial", r.sessionCleanup); assertEquals("deleted", r.files)
    }
    @Test fun arbitraryAbsentUuidCannotCleanOrphanFiles() = runBlocking {
        val (p, _, cleaner) = rig(); p.row = null
        assertEquals("already_absent", cleaner.run(listOf(id), false) { false }.single().status)
        assertEquals(0, p.fileCalls)
    }
    @Test fun restartReadsCommittedIntentWithoutAnyInMemoryAuthority() = runBlocking {
        val (p, receipts, _) = rig(); p.row = null
        receipts.write(SessionHistoryReceipts.Receipt(id, "committed", true, "not_started", "not_started", now))
        val restarted = SessionHistoryCleanup(p, receipts, { now }, { 100 })
        assertEquals("deleted", restarted.run(listOf(id), false) { false }.single().status)
        assertEquals(0, p.deletes); assertEquals(1, p.fileCalls)
    }
    @Test fun runtimeBusyProtectionPreservesRows() = runBlocking {
        for (reason in listOf("calling_session", "resident_or_foreground", "draft", "running_or_queued", "pending_stream_or_recovery")) {
            val (p, _, cleaner) = rig(); p.busy = reason
            assertEquals(reason, cleaner.run(listOf(id), false) { false }.single().reason); assertEquals(0, p.deletes)
        }
    }
}
