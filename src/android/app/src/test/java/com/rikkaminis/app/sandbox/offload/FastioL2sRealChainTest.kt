package com.rikkaminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

/**
 * L1 — the detector run against REAL PRoot chains, and the performance the
 * fast path keeps on an ordinary tree.
 *
 * The chains are produced by `probe/real_l2s_chain.py` (a guest `ln`), which
 * writes the host-side strings it observed into
 * `evidence/real-l2s-strings.json`. This test replays those exact strings
 * through the production predicates, so the hand-built fixture in
 * [FastioL2sTest] is anchored to something measured rather than to a reading
 * of `link2symlink.c`.
 *
 * Skipped (not failed) when the evidence file or a writable guest directory is
 * absent, so a plain JVM run stays hermetic.
 */
class FastioL2sRealChainTest {

    private fun evidence(): File? =
        System.getProperty("l2s.evidence")?.let { File(it, "real-l2s-strings.json") }
            ?.takeIf { it.isFile }

    private fun readJsonArray(file: File, key: String): List<String> {
        val text = file.readText()
        val start = text.indexOf("\"$key\"")
        if (start < 0) return emptyList()
        val open = text.indexOf('[', start)
        val close = text.indexOf(']', open)
        if (open < 0 || close < 0) return emptyList()
        return Regex("\"([^\"]*)\"").findAll(text.substring(open, close)).map { it.groupValues[1] }.toList()
    }

    @Test
    fun `the host-side link target a real guest ln produced is recognised as L2S`() {
        val file = evidence() ?: return
        val targets = readJsonArray(file, "link_targets")
        Assume.assumeTrue("no real-chain evidence", targets.isNotEmpty())
        for (target in targets) {
            val name = target.substringAfterLast('/')
            assertTrue("'$target' must be a backing leaf", isL2sBackingLeafName(name))
            assertTrue("'$target' must sit inside the backing store", isInsideL2sBacking(Paths.get(target)))
        }
        val counted = readJsonArray(file, "counted_names")
        assertEquals("the real chain has one counted final", 1, counted.size)
        assertEquals("two guest names means count 2", 2, l2sLinkCount(counted[0]))
        val intermediate = readJsonArray(file, "intermediate_names")
        assertNull("the intermediate's own name carries no count", l2sLinkCount(intermediate[0]))
    }

    @Test
    fun `a symlink holding a real backing target is refused, an ordinary one is not`() {
        val file = evidence() ?: return
        val targets = readJsonArray(file, "link_targets")
        Assume.assumeTrue("no real-chain evidence", targets.isNotEmpty())

        val dir = Files.createTempDirectory("fastio-l2s-real")
        val link = Files.createSymbolicLink(dir.resolve("a.bin"), Paths.get(targets[0]))
        val chain = readL2sLink(link)
        assertNotNull("the production detector must recognise a real target string", chain)
        assertTrue(chain!!.target.toString().endsWith(".l2s.a.bin0006"))
        assertNotNull("and must refuse deleting that name", firstL2sTree(listOf("/w/a.bin" to link)))
        assertNotNull("and must refuse overwriting it", l2sTargetRefusal("/w/a.bin", link))

        val ordinary = Files.createSymbolicLink(dir.resolve("plain"), Paths.get("/etc/hostname"))
        assertNull(readL2sLink(ordinary))
        assertNull(l2sTargetRefusal("/w/plain", ordinary))
    }

    // ── the fast path's retained benefit ───────────────────────────────────

    @Test
    fun `a plain tree keeps the fast path and the check costs a fraction of the copy`() {
        val dir = Files.createTempDirectory("fastio-plain-perf")
        repeat(2_000) { i -> Files.write(dir.resolve("f$i.bin"), ByteArray(256) { (i % 251).toByte() }) }
        Files.createSymbolicLink(dir.resolve("link"), dir.resolve("f0.bin"))

        assertNull("nothing to refuse here", firstL2sTree(listOf("/w" to dir)))

        val t0 = System.nanoTime()
        val scan = L2sScan()
        scanForL2sLinks(dir, L2S_SCAN_MAX_ENTRIES, scan)
        val scanMs = (System.nanoTime() - t0) / 1_000_000.0

        val t1 = System.nanoTime()
        val out = CopyOutcome()
        copyTree(dir, dir.resolveSibling(dir.fileName.toString() + "-copy"), force = false, out = out)
        val copyMs = (System.nanoTime() - t1) / 1_000_000.0

        println(
            "PLAIN-2000 scan=${"%.1f".format(scanMs)}ms copy=${"%.1f".format(copyMs)}ms " +
                "ratio=${"%.3f".format(scanMs / copyMs)} visited=${scan.visited}",
        )
        // 2 000 files + the symlink + the root directory: every entry is
        // charged exactly once (the scan charges dirs too, so a tree cannot
        // hide an unbounded subtree behind one cheap visit).
        assertEquals(2_002L, scan.visited)
        assertEquals(2_001L, out.files)
        // The check must stay a small fraction of the work it protects; a
        // regression that made detection as expensive as the operation itself
        // would erase the reason the fast path exists.
        assertTrue(
            "detection took ${"%.1f".format(scanMs)}ms vs copy ${"%.1f".format(copyMs)}ms",
            scanMs < copyMs,
        )
    }
}
