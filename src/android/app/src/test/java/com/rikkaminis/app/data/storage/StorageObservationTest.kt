package com.rikkaminis.app.data.storage

import com.rikkaminis.app.sandbox.RootfsUsageScanner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [storage-reclaim-observation-1201 B] JVM tests for the two observation edges:
 * the refresh generation / single flight, and the low-space hysteresis latch.
 *
 * The cases that matter are the ones a single happy-path test cannot see:
 *  - a scan that started BEFORE a cleanup must not publish over the later one;
 *  - a second caller must not start a second walk;
 *  - an unreadable reading must not be mistaken for "recovered";
 *  - a refused notification must stay owed.
 */
class StorageObservationTest {

    private val gib = 1024L * 1024 * 1024

    private fun inventory(bytes: Long, at: Long) = StorageInventory(
        domains = listOf(
            StorageDomainReading(StorageDomain.CONTAINER, bytes, StorageDomainStatus.MEASURED),
        ),
        mounts = emptyList(),
        sampledAt = at,
        freeBytes = 10L * gib,
        totalBytes = 64L * gib,
    )

    // ── generation / single flight ─────────────────────────────────────────

    @Test
    fun aFreshPublishedSampleIsReusedWithoutWalkingAgain() = runBlocking {
        StorageRefreshGeneration.resetForTest(0L)
        val coordinator = StorageSnapshotCoordinator()
        var walks = 0
        val scan: suspend (Long) -> StorageInventory = {
            walks += 1
            inventory(1_000L, 100L)
        }

        val first = coordinator.refresh(maxAgeMs = 60_000L, force = false, now = 100L, scan = scan)
        val second = coordinator.refresh(maxAgeMs = 60_000L, force = false, now = 101L, scan = scan)

        assertEquals(RefreshOutcome.PUBLISHED, first.outcome)
        assertEquals(RefreshOutcome.COALESCED, second.outcome)
        assertEquals("the second call must not walk the tree again", 1, walks)
        assertEquals(1L, coordinator.scanCount())
        assertNotNull(second.inventory)
    }

    @Test
    fun aLateScanFromBeforeACleanupIsDropped() = runBlocking {
        StorageRefreshGeneration.resetForTest(0L)
        val coordinator = StorageSnapshotCoordinator()
        coordinator.seedForTest(inventory(9_000L, 10L), at = 10L)

        // The scan runs "slowly": a cleanup bumps the generation while it walks.
        val result = coordinator.refresh(maxAgeMs = 1_000L, force = true, now = 20L) {
            StorageRefreshGeneration.bump() // the cleanup lands mid-scan
            inventory(1L, 20L)              // the pre-clean number
        }

        assertEquals(
            "a walk that saw a generation change must not publish",
            RefreshOutcome.SUPERSEDED,
            result.outcome,
        )
        assertEquals(
            "the older (labelled) sample survives instead of a pre-clean one",
            9_000L,
            coordinator.published()!!.domains[0].bytes,
        )
    }

    @Test
    fun thePostCleanRefreshPublishesTheNewNumber() = runBlocking {
        StorageRefreshGeneration.resetForTest(0L)
        val coordinator = StorageSnapshotCoordinator()
        coordinator.seedForTest(inventory(9_000L, 10L), at = 10L)
        StorageRefreshGeneration.bump() // cleanup

        val result = coordinator.refresh(maxAgeMs = 60_000L, force = false, now = 20L) {
            inventory(400L, 20L)
        }

        assertEquals(RefreshOutcome.PUBLISHED, result.outcome)
        assertEquals(400L, coordinator.published()!!.domains[0].bytes)
        assertFalse("the published sample is current again", coordinator.isStale())
    }

    @Test
    fun invalidationMarksThePublishedSampleStale() = runBlocking {
        StorageRefreshGeneration.resetForTest(0L)
        val coordinator = StorageSnapshotCoordinator()
        coordinator.refresh(maxAgeMs = 60_000L, force = false, now = 10L) { inventory(5L, 10L) }
        assertFalse(coordinator.isStale())
        StorageRefreshGeneration.bump()
        assertTrue("the page must be able to label it stale", coordinator.isStale())
        assertEquals("the number itself stays readable", 5L, coordinator.published()!!.domains[0].bytes)
    }

    @Test
    fun forceAlwaysRescans() = runBlocking {
        StorageRefreshGeneration.resetForTest(0L)
        val coordinator = StorageSnapshotCoordinator()
        var walks = 0
        repeat(2) {
            coordinator.refresh(maxAgeMs = 60_000L, force = true, now = 10L) {
                walks += 1
                inventory(5L, 10L)
            }
        }
        assertEquals(2, walks)
    }

    // ── low space hysteresis ───────────────────────────────────────────────

    @Test
    fun theFloorIsInclusiveAndFiresOnce() {
        val latch = LowSpaceLatch()
        val atFloor = latch.observe(2L * gib, now = 1_000L)
        assertEquals(LowSpaceState.LOW, atFloor.state)
        assertTrue("exactly 2 GiB is LOW and must notify", atFloor.notifyNow)

        val stillLow = latch.observe(2L * gib - 1, now = 1_030L)
        assertEquals(LowSpaceState.LOW, stillLow.state)
        assertFalse("the same crossing must not re-notify on the next heartbeat", stillLow.notifyNow)
    }

    @Test
    fun theBandKeepsThePreviousStateAndNeverFires() {
        val latch = LowSpaceLatch()
        latch.observe(2L * gib, now = 1_000L) // LOW
        val inBand = latch.observe(2L * gib + gib / 2, now = 2_000L)
        assertEquals(
            "2.5 GiB sits inside the 2–3 GiB band: it neither recovers nor re-arms",
            LowSpaceState.LOW,
            inBand.state,
        )
        assertFalse(inBand.notifyNow)
        assertFalse(inBand.recoveredNow)
    }

    @Test
    fun theRearmLineIsInclusiveAndReportsRecovery() {
        val latch = LowSpaceLatch()
        latch.observe(1L * gib, now = 1_000L)
        val recovered = latch.observe(3L * gib, now = 2_000L)
        assertEquals(LowSpaceState.NORMAL, recovered.state)
        assertTrue("exactly 3 GiB re-arms", recovered.recoveredNow)
        assertFalse(recovered.notifyNow)
    }

    @Test
    fun crossingBackDownNotifiesAgainAfterARecovery() {
        val latch = LowSpaceLatch()
        latch.observe(1L * gib, now = 1_000L)      // fires
        latch.observe(4L * gib, now = 2_000L)      // re-arms
        val again = latch.observe(1L * gib, now = 3_000L)
        assertTrue("a new crossing is a new reminder", again.notifyNow)
    }

    @Test
    fun anUnreadableReadingIsUnknownAndNeverRecovers() {
        val latch = LowSpaceLatch()
        latch.observe(1L * gib, now = 1_000L) // LOW + notified
        val unreadable = latch.observe(null, now = 2_000L)
        assertEquals(LowSpaceState.UNKNOWN, unreadable.state)
        assertNull(unreadable.freeBytes)
        assertFalse(unreadable.recoveredNow)
        assertTrue("the latch must still remember the user was told", latch.currentNotified)

        val backLow = latch.observe(1L * gib, now = 3_000L)
        assertFalse("an unreadable beat must not cause a duplicate reminder", backLow.notifyNow)
    }

    @Test
    fun aRefusedNotificationStaysOwedButIsThrottled() {
        val latch = LowSpaceLatch(retryMs = 60_000L)
        val first = latch.observe(1L * gib, now = 1_000_000L)
        assertTrue(first.notifyNow)
        latch.markNotDelivered() // the channel was disabled

        val tooSoon = latch.observe(1L * gib, now = 1_000_000L + 30_000L)
        assertFalse("a 30 s heartbeat must not hammer a refused post", tooSoon.notifyNow)

        val later = latch.observe(1L * gib, now = 1_000_000L + 61_000L)
        assertTrue("the reminder is still owed once the retry window passes", later.notifyNow)
    }

    @Test
    fun aRestoredLatchDoesNotRenotifyOnColdStart() {
        val latch = LowSpaceLatch()
        latch.restore(lowLatched = true, now = 5_000L)
        val beat = latch.observe(500L * 1024 * 1024, now = 5_030L)
        assertEquals(LowSpaceState.LOW, beat.state)
        assertFalse("a device that was already told must not be re-told after a restart", beat.notifyNow)
    }

    @Test
    fun restoringWithoutALatchLeavesTheNextCrossingFree() {
        val latch = LowSpaceLatch()
        latch.restore(lowLatched = false)
        val beat = latch.observe(1L * gib, now = 10L)
        assertTrue(beat.notifyNow)
    }

    // ── the budget's view of the inventory ─────────────────────────────────

    @Test
    fun aPartialInventoryMarksTheBudgetSamplePartial() {
        val partial = StorageInventory(
            domains = listOf(
                StorageDomainReading(StorageDomain.CONTAINER, 7L * gib, StorageDomainStatus.PARTIAL),
                StorageDomainReading(StorageDomain.SESSIONS, 1L * gib, StorageDomainStatus.MEASURED),
            ),
            mounts = emptyList(),
            sampledAt = 42L,
            freeBytes = 3L * gib,
            totalBytes = 64L * gib,
        )
        val usage = StorageBudget.usageOf(partial)
        assertTrue("a floor must be reported as a floor", usage.partial)
        assertEquals(8L * gib, usage.appBytes)
        assertEquals(7L * gib, usage.shellBytes)
        assertEquals(42L, usage.sampledAt)

        val line = StorageBudget.promptLineForTest(usage)
        assertTrue("the prompt must mark a floor with a trailing +", line.contains("+ used by this app"))
    }

    @Test
    fun aCompleteInventoryIsNotMarkedPartial() {
        val complete = StorageInventory(
            domains = listOf(
                StorageDomainReading(StorageDomain.CONTAINER, 2L * gib, StorageDomainStatus.MEASURED),
            ),
            mounts = emptyList(),
            sampledAt = 1L,
            freeBytes = 5L * gib,
            totalBytes = 64L * gib,
        )
        assertFalse(StorageBudget.usageOf(complete).partial)
        assertFalse(StorageBudget.promptLineForTest(StorageBudget.usageOf(complete)).contains("+ used"))
    }

    @Test
    fun theOverBudgetAdviceNoLongerRecommendsHostSideFastioDelete() {
        val usage = StorageBudget.Usage(
            appBytes = 9L * gib,
            shellBytes = 7L * gib,
            freeBytes = 2L * gib,
            totalBytes = 64L * gib,
            sampledAt = 1L,
        )
        val line = StorageBudget.promptLineForTest(usage)
        assertTrue(line.contains("OVER the"))
        assertFalse(
            "host-side fastio rm bypasses PRoot's link bookkeeping — the advice must not name it",
            line.contains("minis-fastio rm"),
        )
        assertTrue("the safe action is deleting inside the sandbox", line.contains("INSIDE the sandbox"))
    }

    @Test
    fun theScannerReportsWhyItStopped() {
        val stat = RootfsUsageScanner.Stat { null }
        val report = RootfsUsageScanner.ScanSession(
            RootfsUsageScanner.Limits(maxEntries = 1),
        ).scan(java.io.File("/"), stat)
        // Nothing readable + a budget of 1: the walk must not claim completeness.
        assertFalse(report.complete)
    }
}
