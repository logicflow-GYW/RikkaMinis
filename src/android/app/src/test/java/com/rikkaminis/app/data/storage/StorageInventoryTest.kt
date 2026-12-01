package com.rikkaminis.app.data.storage

import com.rikkaminis.app.sandbox.RootfsUsageScanner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes

/**
 * [storage-reclaim-observation-1201 B] JVM tests for the ONE app-occupancy model.
 *
 * What is pinned, and why each arm exists:
 *  - **No double counting.** A hard link reachable from two domains counts once;
 *    the `.l2s-backing` child is reported but never added to the total again.
 *  - **No fake zero.** A domain that exists but cannot be read is UNKNOWN; a
 *    domain whose read was cut short is PARTIAL; only a genuinely absent root is
 *    ABSENT (a true 0).
 *  - **Mounts are listed, never summed.** Their bytes are not the app's.
 *
 * Expected values are literals, never derived from the code under test, so a
 * mutation cannot masquerade as a pass.
 */
class StorageInventoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val gib = 1024L * 1024 * 1024

    /** NIO stat: NOFOLLOW_LINKS + logical size; dedupe key = (fileKey hash). */
    private fun nioStat(): RootfsUsageScanner.Stat = RootfsUsageScanner.Stat { path ->
        val p: Path = Paths.get(path)
        try {
            val attrs = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            RootfsUsageScanner.Node(
                dedupeKey = attrs.fileKey()?.hashCode()?.toLong(),
                bytes = attrs.size(),
                isDirectory = attrs.isDirectory,
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun writeBytes(file: File, count: Int): File {
        file.parentFile?.mkdirs()
        file.writeBytes(ByteArray(count) { 0x61 })
        return file
    }

    private fun roots(filesDir: File, cacheDir: File = File(filesDir, "cache")) = StorageRoots(
        container = File(filesDir, "alpine-rootfs"),
        sessions = File(filesDir, "minis-sessions"),
        media = File(filesDir, "media"),
        databases = File(filesDir, "databases"),
        shared = File(filesDir, "minis-global"),
        logs = File(filesDir, "logs"),
        cache = cacheDir,
        filesDir = filesDir,
    )

    // ── domains ────────────────────────────────────────────────────────────

    @Test
    fun everyDomainIsReportedAndTheResidualCoversTheRest() {
        val files = tmp.newFolder("files")
        writeBytes(File(files, "alpine-rootfs/usr/lib/big"), 3_000)
        writeBytes(File(files, "minis-sessions/s1/workspace/w"), 700)
        writeBytes(File(files, "media/2026/12/01/s1/m.jpg"), 300)
        writeBytes(File(files, "minis-global/shared/x"), 200)
        writeBytes(File(files, "logs/today.log"), 100)
        writeBytes(File(files, "cache/c1"), 50)
        // Not claimed by any named domain → must land in OTHER.
        writeBytes(File(files, "minis-config/mounted-folders.json"), 40)

        val inv = StorageInventoryCollector.collect(roots(files), nioStat(), now = 1L)

        assertEquals(3_000L, inv.domain(StorageDomain.CONTAINER)!!.bytes)
        // Sessions + media + database folded into one row: 700 + 300.
        assertEquals(1_000L, inv.domain(StorageDomain.SESSIONS)!!.bytes)
        assertEquals(200L, inv.domain(StorageDomain.SHARED)!!.bytes)
        assertEquals(100L, inv.domain(StorageDomain.LOGS)!!.bytes)
        assertEquals(50L, inv.domain(StorageDomain.CACHE)!!.bytes)
        assertEquals(40L, inv.domain(StorageDomain.OTHER)!!.bytes)
        assertTrue(inv.complete)
        assertEquals(3_000L + 1_000 + 200 + 100 + 50 + 40, inv.measuredBytes)
    }

    @Test
    fun anAbsentRootIsATrueZeroNotAnUnknown() {
        val files = tmp.newFolder("files")
        writeBytes(File(files, "logs/a.log"), 10)

        val inv = StorageInventoryCollector.collect(roots(files), nioStat())

        val container = inv.domain(StorageDomain.CONTAINER)!!
        assertEquals(StorageDomainStatus.ABSENT, container.status)
        assertEquals(0L, container.bytes)
        assertNotNull("an absent root is a real 0", container.displayableBytes)
        // The app still reads as complete: nothing was unreadable.
        assertTrue(inv.complete)
    }

    @Test
    fun anUnreadableRootIsUnknownNotZero() {
        val files = tmp.newFolder("files")
        writeBytes(File(files, "minis-global/shared/x"), 5)
        // Root exists (so it is not ABSENT) but every stat fails.
        File(files, "logs").mkdirs()
        writeBytes(File(files, "logs/a.log"), 10)
        val failing = RootfsUsageScanner.Stat { path ->
            if (path.contains("logs")) null else nioStat().stat(path)
        }

        val inv = StorageInventoryCollector.collect(roots(files), failing)

        val logs = inv.domain(StorageDomain.LOGS)!!
        assertEquals(StorageDomainStatus.UNKNOWN, logs.status)
        assertEquals("unknown must not be displayable as a number", null, logs.displayableBytes)
        assertFalse("one unknown domain makes the inventory incomplete", inv.complete)
        assertEquals(listOf(StorageDomain.LOGS), inv.incompleteDomains)
    }

    @Test
    fun aTruncatedWalkIsPartialAndSaysSo() {
        val files = tmp.newFolder("files")
        repeat(5) { writeBytes(File(files, "minis-global/shared/f$it"), 100) }

        val inv = StorageInventoryCollector.collect(
            roots(files),
            nioStat(),
            limits = RootfsUsageScanner.Limits(maxEntries = 2),
        )

        val shared = inv.domain(StorageDomain.SHARED)!!
        assertEquals(StorageDomainStatus.PARTIAL, shared.status)
        assertTrue("partial still shows the bytes it did read", shared.bytes > 0L)
        assertTrue(shared.truncated)
        assertFalse(inv.complete)
    }

    // ── no double counting ─────────────────────────────────────────────────

    @Test
    fun aHardLinkReachableFromTwoDomainsCountsOnce() {
        val files = tmp.newFolder("files")
        val shared = writeBytes(File(files, "minis-global/shared/blob"), 4_000)
        // Same inode, second name in a DIFFERENT domain.
        File(files, "logs").mkdirs()
        Files.createLink(File(files, "logs/blob-link").toPath(), shared.toPath())

        val inv = StorageInventoryCollector.collect(roots(files), nioStat())

        val sharedBytes = inv.domain(StorageDomain.SHARED)!!.bytes
        val logsBytes = inv.domain(StorageDomain.LOGS)!!.bytes
        assertEquals(
            "the shared inode must be attributed exactly once across domains",
            4_000L,
            sharedBytes + logsBytes,
        )
    }

    @Test
    fun theL2sChildIsReportedButNeverAddedAgain() {
        val files = tmp.newFolder("files")
        writeBytes(File(files, "alpine-rootfs/usr/lib/big"), 1_000)
        // NOTE: the real carrier names are `.l2s.<name><n>.<n>`, but PRoot's
        // link2symlink extension HIDES `.l2s.*` entries from readdir inside a
        // `.l2s-backing` directory — so a sandbox-local fixture with that exact
        // name reads as an empty directory. The inventory keys on the DIRECTORY,
        // not the carrier naming, so a plain file name exercises the same arm
        // and behaves identically on CI (where no PRoot is involved).
        writeBytes(File(files, "alpine-rootfs/.l2s-backing/carrier.bin"), 500)

        val inv = StorageInventoryCollector.collect(roots(files), nioStat())

        val container = inv.domain(StorageDomain.CONTAINER)!!
        assertEquals("container total still includes the backing", 1_500L, container.bytes)
        assertNotNull("the backing is surfaced as its own sub-row", inv.l2sBacking)
        assertEquals(500L, inv.l2sBacking!!.bytes)
        assertTrue(inv.l2sBacking!!.countedInsideParent)
        assertEquals(
            "the rendered rows are what the page sums, so the child must be IN it",
            7,
            inv.allRows.size,
        )
        assertEquals(
            "measuredBytes must not add the child twice",
            1_500L,
            inv.measuredBytes,
        )
    }

    @Test
    fun theL2sReviewFlagNeedsTheFloorAndTheContainer() {
        val files = tmp.newFolder("files")
        writeBytes(File(files, "alpine-rootfs/usr/lib/big"), 1_000)
        val small = StorageInventoryCollector.collect(roots(files), nioStat())
        assertNull("no backing dir → no sub-row", small.l2sBacking)
        assertFalse(small.l2sNeedsReview())

        // A backing row at/over the floor flips the flag; one byte under does not.
        val atFloor = small.copy(
            l2sBacking = StorageDomainReading(
                domain = StorageDomain.CONTAINER,
                bytes = L2S_REVIEW_FLOOR_BYTES,
                status = StorageDomainStatus.MEASURED,
                countedInsideParent = true,
                subItemKey = ".l2s-backing",
            ),
        )
        assertTrue(atFloor.l2sNeedsReview())
        val under = atFloor.copy(
            l2sBacking = atFloor.l2sBacking!!.copy(bytes = L2S_REVIEW_FLOOR_BYTES - 1),
        )
        assertFalse("the floor is inclusive — one byte under must not fire", under.l2sNeedsReview())
    }

    // ── mounts ─────────────────────────────────────────────────────────────

    @Test
    fun mountsAreListedAndNeverAddedToTheTotal() {
        val files = tmp.newFolder("files")
        writeBytes(File(files, "logs/a.log"), 10)
        val mount = StorageMountReading(
            id = "m1",
            name = "SD card",
            hostPath = "/storage/emulated/0/Vault",
            writable = true,
            notMeasuredReason = "external",
        )

        val inv = StorageInventoryCollector.collect(
            roots(files),
            nioStat(),
            mounts = listOf(mount),
        )

        assertEquals(1, inv.mounts.size)
        assertEquals("external", inv.mounts[0].notMeasuredReason)
        assertEquals(
            "a mount must never contribute bytes to the app total",
            10L,
            inv.measuredBytes,
        )
    }

    // ── status degradation when folding ────────────────────────────────────

    @Test
    fun foldingDegradesToTheWorstArm() {
        val ok = StorageDomainReading(
            domain = StorageDomain.SESSIONS,
            bytes = 100,
            status = StorageDomainStatus.MEASURED,
        )
        val partialReport = RootfsUsageScanner.Report(
            totalBytes = 50,
            entries = emptyList(),
            statFailures = 2,
            visitedEntries = 7,
        )
        val folded = StorageInventoryCollector.foldInto(ok, listOf(partialReport))
        assertEquals(StorageDomainStatus.PARTIAL, folded.status)
        assertEquals(150L, folded.bytes)
        assertEquals(2, folded.statFailures)

        val unknownReport = RootfsUsageScanner.Report(
            totalBytes = 0,
            entries = emptyList(),
            unreadableDirs = 3,
            visitedEntries = 0,
        )
        val worse = StorageInventoryCollector.foldInto(folded, listOf(unknownReport))
        assertEquals(
            "UNKNOWN outranks PARTIAL — an unread tree must not be averaged away",
            StorageDomainStatus.UNKNOWN,
            worse.status,
        )
    }

    @Test
    fun anAbsentMemberDoesNotDegradeAMeasuredRow() {
        // A row folds several roots (sessions + media + database). The database
        // directory may simply not exist yet — that is a true zero and must not
        // make the whole row read as "absent" or "unreadable".
        val ok = StorageDomainReading(
            domain = StorageDomain.SESSIONS,
            bytes = 100,
            status = StorageDomainStatus.MEASURED,
        )
        val absent = RootfsUsageScanner.Report(0L, emptyList(), missingRoot = true)
        val folded = StorageInventoryCollector.foldInto(ok, listOf(absent))
        assertEquals(StorageDomainStatus.MEASURED, folded.status)
        assertEquals(100L, folded.bytes)
        assertNotNull("a measured row must stay displayable", folded.displayableBytes)

        // But a row where EVERY member is absent is genuinely absent.
        val allAbsent = StorageDomainReading(
            domain = StorageDomain.SESSIONS,
            bytes = 0,
            status = StorageDomainStatus.ABSENT,
        )
        assertEquals(
            StorageDomainStatus.ABSENT,
            StorageInventoryCollector.foldInto(allAbsent, listOf(absent)).status,
        )
    }

    @Test
    fun theLowSpaceSignalDoesNotDependOnTheAppBudget() {
        // The acceptance case from the task book: app 8 GiB, partition 462.5 GiB,
        // 64 MiB free. The app is far UNDER its own budget
        // (max(6 GiB, 462.5/20 = 23.1 GiB) = 23.1 GiB) yet the DEVICE is nearly
        // full — so the low-space reminder must fire without any budget verdict.
        val partitionTotal = (462.5 * 1024 * 1024 * 1024).toLong()
        val usage = StorageBudget.Usage(
            appBytes = 8L * gib,
            shellBytes = 6L * gib,
            freeBytes = 64L * 1024 * 1024,
            totalBytes = partitionTotal,
            sampledAt = 1L,
        )
        assertFalse("the app is well under its own soft budget", usage.overBudget)
        assertEquals(
            "the soft budget must scale with the partition, not the 6 GiB floor",
            partitionTotal / 20,
            usage.thresholdBytes,
        )

        val latch = LowSpaceLatch()
        val beat = latch.observe(usage.freeBytes, now = 1_000L)
        assertEquals("the device signal fires on its own", LowSpaceState.LOW, beat.state)
        assertTrue(beat.notifyNow)
    }

    @Test
    fun aHistoricalLargeCarrierIsVisibleAndANormalPostCleanSampleIsNot() = runBlocking {
        // "历史占用回放使容器大载体可见、清后正常样本不提示历史容量": a sample
        // taken while the container was large must still show the carrier, and a
        // post-clean sample must not inherit that capacity.
        StorageRefreshGeneration.resetForTest(0L)
        val coordinator = StorageSnapshotCoordinator()
        val big = StorageInventory(
            domains = listOf(
                StorageDomainReading(StorageDomain.CONTAINER, 6L * gib, StorageDomainStatus.MEASURED),
            ),
            mounts = emptyList(),
            sampledAt = 100L,
            freeBytes = 20L * gib,
            totalBytes = 64L * gib,
            l2sBacking = StorageDomainReading(
                domain = StorageDomain.CONTAINER,
                bytes = 4L * gib,
                status = StorageDomainStatus.MEASURED,
                countedInsideParent = true,
                subItemKey = ".l2s-backing",
            ),
        )
        coordinator.refresh(maxAgeMs = 0L, force = true, now = 100L) { big }
        assertTrue("the historical carrier is visible and flagged", coordinator.published()!!.l2sNeedsReview())
        assertEquals(6L * gib, coordinator.published()!!.measuredBytes)

        // Cleanup → generation bump → fresh sample.
        StorageRefreshGeneration.bump()
        val after = StorageInventory(
            domains = listOf(
                StorageDomainReading(StorageDomain.CONTAINER, 2L * gib, StorageDomainStatus.MEASURED),
            ),
            mounts = emptyList(),
            sampledAt = 200L,
            freeBytes = 24L * gib,
            totalBytes = 64L * gib,
            l2sBacking = StorageDomainReading(
                domain = StorageDomain.CONTAINER,
                bytes = 200L * 1024 * 1024,
                status = StorageDomainStatus.MEASURED,
                countedInsideParent = true,
                subItemKey = ".l2s-backing",
            ),
        )
        val res = coordinator.refresh(maxAgeMs = 0L, force = false, now = 200L) { after }
        assertEquals(RefreshOutcome.PUBLISHED, res.outcome)
        val published = coordinator.published()!!
        assertEquals("the post-clean number is the new one", 2L * gib, published.measuredBytes)
        assertFalse("a normal post-clean sample must not keep flagging the old carrier", published.l2sNeedsReview())
    }

    @Test
    fun aMissingRootReportsItselfAsMissing() {
        val report = RootfsUsageScanner.scan(File(tmp.root, "nope"), nioStat())
        assertTrue(report.missingRoot)
        assertEquals(StorageDomainStatus.ABSENT, StorageInventoryCollector.statusOf(report))
    }
}
