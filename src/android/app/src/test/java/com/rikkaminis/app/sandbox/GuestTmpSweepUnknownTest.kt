package com.rikkaminis.app.sandbox

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [guest-tmp-unknown-retention] The guest `/tmp` sweep must tell three states
 * apart: ACTIVE, provably EXPIRED, and UNKNOWN.
 *
 * Background (fixed main `2fa64b2`, [GuestTmpSweepPlan.kt] +
 * `ExecutionCoordinator.sweepGuestTmpDir`): the activity probe is bounded by
 * `GUEST_TMP_ACTIVITY_MAX_DEPTH` / `GUEST_TMP_ACTIVITY_MAX_ENTRIES`, and its
 * two-state result — "newest mtime seen, 0 if nothing seen" — was read as
 * "nothing recent". Hitting either bound therefore looked exactly like a quiet,
 * aged tree and the entry was reaped whole, even when a live writer sat one
 * level past the frontier. Read failures took the same path.
 *
 * Every arm below is a real directory tree on disk driven through the production
 * predicates ([internalGuestTmpDecideCandidate], [internalGuestTmpProbeActivity],
 * [internalGuestTmpActivityVerdict]) and the production deleter
 * ([internalGuestTmpDeleteTreeNoFollow]). The last arms pin the two states that
 * must NOT move: the host helper's number view, and the old "aged + untouched →
 * still reclaimed" behaviour.
 */
class GuestTmpSweepUnknownTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val hour = 60 * 60 * 1000L
    private val now = 1_700_000_000_000L
    private val stale = now - 5 * hour
    private val young = now - 60_000L

    // ── helpers ─────────────────────────────────────────────────────────

    private fun dir(name: String): File = tmp.newFolder(name)

    private fun write(parent: File, rel: String, mtime: Long): File {
        val f = File(parent, rel)
        f.parentFile?.mkdirs()
        f.writeText("x")
        assertTrue("could not set mtime on $rel", f.setLastModified(mtime))
        return f
    }

    /** Age every directory AFTER its children exist: creating a child moves the parent's mtime. */
    private fun ageDirs(root: File, mtime: Long) {
        root.walkBottomUp().filter { it.isDirectory }.forEach { it.setLastModified(mtime) }
    }

    private fun decide(
        entry: File,
        symlink: Boolean = false,
        maxDepth: Int = GUEST_TMP_ACTIVITY_MAX_DEPTH,
        maxEntries: Int = GUEST_TMP_ACTIVITY_MAX_ENTRIES,
    ): GuestTmpCandidateDecision =
        internalGuestTmpDecideCandidate(entry, symlink, now, hour, maxDepth, maxEntries)

    /** The two lines the coordinator runs after a DELETE verdict, so "kept" is observable on disk. */
    private fun applyDelete(entry: File, symlink: Boolean) {
        if (symlink) Files.deleteIfExists(entry.toPath()) else internalGuestTmpDeleteTreeNoFollow(entry.toPath())
    }

    // ── 1. the state that must keep deleting ────────────────────────────

    @Test
    fun `a shallow aged tree with nothing fresh inside is still deleted`() {
        val root = dir("cold")
        write(root, "leftover.bin", stale)
        write(root, "sub/other.bin", stale)
        ageDirs(root, stale)

        val decision = decide(root)
        assertEquals(GuestTmpReclaim.DELETE, decision.reclaim)
        assertTrue("a complete walk reports no reason to keep", decision.unknownReasons.isEmpty())

        applyDelete(root, symlink = false)
        assertFalse("the positive control has to actually remove the tree", root.exists())
    }

    @Test
    fun `an empty aged directory is deleted`() {
        val root = dir("empty")
        ageDirs(root, stale)
        assertEquals(GuestTmpReclaim.DELETE, decide(root).reclaim)
    }

    @Test
    fun `a fresh write inside the top levels keeps the tree alive`() {
        val root = dir("live")
        write(root, "work.log", young)
        ageDirs(root, stale)

        val decision = decide(root)
        assertEquals(GuestTmpReclaim.KEEP, decision.reclaim)
        assertTrue(
            "an observed write is proof of life, not an unknown",
            decision.unknownReasons.isEmpty(),
        )
    }

    @Test
    fun `a top-level pin keeps the tree alive`() {
        val root = dir("pinned")
        write(root, "scratch.bin", stale)
        write(root, GUEST_TMP_KEEP_MARKER, stale)
        ageDirs(root, stale)
        assertEquals(GuestTmpReclaim.KEEP, decide(root).reclaim)
    }

    // ── 2. the three "I stopped looking" shapes ─────────────────────────

    @Test
    fun `a fresh write past the depth bound keeps the entry`() {
        // root/a/b/c/d/file: `d` sits at the depth budget, so its children are
        // never opened. Pre-fix the probe answered "nothing recent" (all it saw
        // was aged) and the whole tree went.
        val root = dir("deep")
        write(root, "a/b/c/d/file.txt", young)
        ageDirs(root, stale)

        val probe = internalGuestTmpProbeActivity(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES)
        assertEquals(
            "the frontier itself is the reason, not a read error",
            setOf(GuestTmpActivityUnknown.DEPTH_BOUND),
            probe.unknownReasons,
        )
        assertFalse("nothing below the bound was observed", internalGuestTmpLooksLive(probe.newestActivityMs, now, hour))

        val decision = decide(root)
        assertEquals(GuestTmpReclaim.KEEP, decision.reclaim)
        assertEquals(setOf(GuestTmpActivityUnknown.DEPTH_BOUND), decision.unknownReasons)
        assertTrue("kept means present on disk", root.exists())
    }

    @Test
    fun `a fresh write past the depth bound is still only an unknown - not an active verdict`() {
        val root = dir("deep-verdict")
        write(root, "a/b/c/d/file.txt", young)
        ageDirs(root, stale)
        val probe = internalGuestTmpProbeActivity(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES)
        assertEquals(
            "UNKNOWN keeps it, but calling it ACTIVE would hide a broken probe",
            GuestTmpActivityVerdict.UNKNOWN,
            internalGuestTmpActivityVerdict(probe, now, hour),
        )
    }

    @Test
    fun `a tree wider than the directory budget keeps the entry`() {
        val root = dir("wide")
        for (i in 0 until 6) write(root, "d$i/leaf.bin", stale)
        ageDirs(root, stale)

        // Budget of 2: root + d0 are opened, five siblings stay unread.
        val probe = internalGuestTmpProbeActivity(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, 2)
        assertTrue(
            "running out of budget while directories are queued is a reason to keep",
            probe.unknownReasons.contains(GuestTmpActivityUnknown.ENTRY_BUDGET),
        )
        assertEquals(GuestTmpReclaim.KEEP, decide(root, maxEntries = 2).reclaim)

        // Same tree with enough budget is provably idle and still reclaimed.
        assertEquals(GuestTmpReclaim.DELETE, decide(root, maxEntries = 64).reclaim)
    }

    @Test
    fun `a tree wider than the real budget keeps the entry`() {
        val root = dir("wide-real")
        // One directory per index, all inside the real 1024 budget minus the
        // root itself, so the walk runs out with siblings still queued.
        val count = GUEST_TMP_ACTIVITY_MAX_ENTRIES + 4
        for (i in 0 until count) {
            File(root, "d$i").mkdirs()
        }
        write(root, "d$count/leaf.bin", stale)
        ageDirs(root, stale)

        val probe = internalGuestTmpProbeActivity(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES)
        assertTrue(probe.unknownReasons.contains(GuestTmpActivityUnknown.ENTRY_BUDGET))
        assertEquals(GuestTmpReclaim.KEEP, decide(root).reclaim)
    }

    @Test
    fun `a budget that lands exactly on the last directory is complete`() {
        // root + a + b == 3 directories, all empty. A budget of exactly 3 must
        // NOT be read as "over budget": the queue is empty, nothing is unseen.
        val root = dir("exact")
        File(root, "a").mkdirs()
        File(root, "b").mkdirs()
        ageDirs(root, stale)

        val exact = internalGuestTmpProbeActivity(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, 3)
        assertTrue("3 directories, 3 opened, nothing left behind", exact.complete)
        assertEquals(3, countDirs(root) - 0)
        assertEquals(GuestTmpReclaim.DELETE, decide(root, maxEntries = 3).reclaim)

        val oneShort = internalGuestTmpProbeActivity(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, 2)
        assertTrue(oneShort.unknownReasons.contains(GuestTmpActivityUnknown.ENTRY_BUDGET))
        assertEquals(GuestTmpReclaim.KEEP, decide(root, maxEntries = 2).reclaim)
    }

    @Test
    fun `a directory whose contents cannot be listed keeps the entry`() {
        // A real directory on disk, but listing it answers null — the shape of an
        // EACCES / IO error on the device. It exists, so its own mtime is an
        // ordinary aged timestamp: pre-fix the probe saw nothing recent and the
        // tree was deleted with its contents never examined.
        val root = dir("unlistable")
        write(root, "inner/stale.bin", stale)
        ageDirs(root, stale)
        assertTrue(root.exists())

        val unlistable = object : File(root.absolutePath) {
            override fun listFiles(): Array<File>? = null
        }

        val probe = internalGuestTmpProbeActivity(unlistable, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES)
        assertEquals(setOf(GuestTmpActivityUnknown.READ_FAILURE), probe.unknownReasons)

        val decision = internalGuestTmpDecideCandidate(unlistable, false, now, hour)
        assertEquals(GuestTmpReclaim.KEEP, decision.reclaim)
        assertEquals(setOf(GuestTmpActivityUnknown.READ_FAILURE), decision.unknownReasons)
        assertTrue("kept means present on disk", root.exists())
    }

    @Test
    fun `a child whose type cannot be read makes the walk incomplete`() {
        // Real directory, but the listing hands back a name that is not there —
        // the shape of an entry removed (or made unreadable) between the listing
        // and the lstat. The child's kind is unproven, so the subtree under the
        // entry cannot be called idle.
        val root = dir("ghost-child")
        write(root, "inner/stale.bin", stale)
        ageDirs(root, stale)

        val ghostListing = object : File(root.absolutePath) {
            override fun listFiles(): Array<File>? = arrayOf(File(this, "vanished"))
        }

        val probe = internalGuestTmpProbeActivity(ghostListing, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES)
        assertEquals(setOf(GuestTmpActivityUnknown.READ_FAILURE), probe.unknownReasons)
        assertFalse(probe.complete)

        val decision = internalGuestTmpDecideCandidate(ghostListing, false, now, hour)
        assertEquals(GuestTmpReclaim.KEEP, decision.reclaim)
        assertEquals(setOf(GuestTmpActivityUnknown.READ_FAILURE), decision.unknownReasons)
    }

    @Test
    fun `an entry whose type cannot be read keeps the entry`() {
        val ghost = File(dir("gone"), "vanished")
        val decision = decide(ghost)
        assertEquals(GuestTmpReclaim.KEEP, decision.reclaim)
        assertEquals(
            "an unprovable kind of entry is not a regular file we may unlink",
            setOf(GuestTmpActivityUnknown.READ_FAILURE),
            decision.unknownReasons,
        )
    }

    // ── 3. the guards that must not move ────────────────────────────────

    @Test
    fun `a symlink is deleted as a link and its target survives`() {
        val outside = dir("outside")
        write(outside, "keep.bin", stale)
        ageDirs(outside, stale)

        val root = dir("linker")
        val link = File(root, "escape")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        ageDirs(root, stale)

        val decision = internalGuestTmpDecideCandidate(link, true, now, hour)
        assertEquals("the link itself is the entry; a link has no contents to be live", GuestTmpReclaim.DELETE, decision.reclaim)
        applyDelete(link, symlink = true)

        assertFalse("the link is gone", Files.exists(link.toPath()))
        assertTrue("the target is untouched", File(outside, "keep.bin").exists())
    }

    @Test
    fun `the tally counts kept entries per reason without growing per entry`() {
        val tally = GuestTmpSweepTally()
        assertEquals(0, tally.keptUnknown)
        assertEquals("", tally.unknownBreakdown())
        assertEquals("nothing kept means nothing to log", "", tally.summary())

        tally.recordKeptUnknown(setOf(GuestTmpActivityUnknown.DEPTH_BOUND))
        tally.recordKeptUnknown(setOf(GuestTmpActivityUnknown.DEPTH_BOUND, GuestTmpActivityUnknown.READ_FAILURE))
        tally.recordKeptUnknown(setOf(GuestTmpActivityUnknown.READ_FAILURE))

        assertEquals(3, tally.keptUnknown)
        assertEquals("DEPTH_BOUND=2, READ_FAILURE=2", tally.unknownBreakdown())
        assertEquals("3 (DEPTH_BOUND=2, READ_FAILURE=2)", tally.summary())
    }

    @Test
    fun `a persistent keep is announced once, not every tick`() {
        // The condition producing this line does not go away on its own, and the
        // sweep runs every 60 s: repeating it would bury the removal lines.
        assertTrue("first occurrence logs", internalGuestTmpShouldLogKept(null, "3 (DEPTH_BOUND=3)"))
        assertFalse(
            "same numbers on the next tick stay quiet",
            internalGuestTmpShouldLogKept("3 (DEPTH_BOUND=3)", "3 (DEPTH_BOUND=3)"),
        )
        assertTrue(
            "a change is news again",
            internalGuestTmpShouldLogKept("3 (DEPTH_BOUND=3)", "5 (DEPTH_BOUND=4, READ_FAILURE=1)"),
        )
        assertFalse(
            "nothing kept is not a line",
            internalGuestTmpShouldLogKept(null, ""),
        )
        assertTrue(
            "after a clean sweep the next occurrence is announced again",
            internalGuestTmpShouldLogKept(null, "1 (READ_FAILURE=1)"),
        )
    }

    // ── 4. the two states that must not move ────────────────────────────

    @Test
    fun `the host helper still reads the same number`() {
        val root = dir("number-view")
        write(root, "src/app.kt", stale)
        write(root, ".git/index", young)
        ageDirs(root, stale)

        val probe = internalGuestTmpProbeActivity(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES)
        assertEquals(
            "the host half decides on this number; it must not shift",
            probe.newestActivityMs,
            internalGuestTmpNewestActivityMs(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES),
        )
        assertTrue(internalGuestTmpLooksLive(probe.newestActivityMs, now, hour))
    }

    @Test
    fun `the documented depth reading is unchanged`() {
        val fourLevels = dir("four")
        write(fourLevels, "a/b/c/file", young)
        ageDirs(fourLevels, stale)
        val four = internalGuestTmpProbeActivity(fourLevels, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES)
        assertTrue("four components below the entry are still seen", internalGuestTmpLooksLive(four.newestActivityMs, now, hour))
        assertTrue("...and that walk was complete", four.complete)

        val fiveLevels = dir("five")
        write(fiveLevels, "a/b/c/d/file", young)
        ageDirs(fiveLevels, stale)
        assertEquals(
            "five levels down still reads as 'not live' — the number did not move",
            false,
            internalGuestTmpLooksLive(
                internalGuestTmpNewestActivityMs(fiveLevels, GUEST_TMP_ACTIVITY_MAX_DEPTH, GUEST_TMP_ACTIVITY_MAX_ENTRIES),
                now,
                hour,
            ),
        )
    }

    @Test
    fun `a zero budget proves nothing`() {
        val root = dir("zero")
        write(root, "leftover.bin", stale)
        ageDirs(root, stale)
        val probe = internalGuestTmpProbeActivity(root, GUEST_TMP_ACTIVITY_MAX_DEPTH, 0)
        assertEquals(0L, probe.newestActivityMs)
        assertEquals(setOf(GuestTmpActivityUnknown.ENTRY_BUDGET), probe.unknownReasons)
        assertEquals(GuestTmpReclaim.KEEP, decide(root, maxEntries = 0).reclaim)
    }

    @Test
    fun `every decision is one of the three states`() {
        // No arm may return "kept" with no reason and no observed write: that
        // shape would be the old blindness wearing the new name.
        val cold = dir("state-cold")
        write(cold, "a.bin", stale)
        ageDirs(cold, stale)
        val coldDecision = decide(cold)
        assertEquals(GuestTmpReclaim.DELETE, coldDecision.reclaim)
        assertNotNull(coldDecision.unknownReasons)
        assertNull(
            "a DELETE verdict must never carry an unknown reason",
            coldDecision.unknownReasons.firstOrNull(),
        )
    }

    private fun countDirs(root: File): Int = root.walkTopDown().count { it.isDirectory }
}
