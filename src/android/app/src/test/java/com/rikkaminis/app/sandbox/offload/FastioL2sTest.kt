package com.rikkaminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * PRoot `link2symlink` protection for the fastio write primitives
 * ([storage-reclaim-1201 A]).
 *
 * The shape being defended is the one measured on device 2026-12-01:
 *
 * ```
 *   <dir>/a -> <l2s>/.l2s.a0001          (host symlink, guest sees a hard link)
 *   <dir>/b -> <l2s>/.l2s.a0001
 *   <l2s>/.l2s.a0001 -> .l2s.a0001.0002  (the "intermediate")
 *   <l2s>/.l2s.a0001.0002                (the counted backing file)
 * ```
 *
 * Every fixture below BUILDS that shape with plain symlinks — no PRoot, no
 * device — because that is exactly what the host sees. Expectations are hard
 * literals; nothing is derived from the code under test.
 */
class FastioL2sTest {

    // ── fixtures ────────────────────────────────────────────────────────────

    /** Build one faked hard link chain and return (guestDir, linkName, backingDir). */
    private fun fixture(
        count: Int = 2,
        names: List<String> = listOf("a.bin", "b.bin"),
        payload: String = "payload",
    ): Triple<Path, List<Path>, Path> {
        val base = Files.createTempDirectory("fastio-l2s")
        val guest = Files.createDirectory(base.resolve("work"))
        val backing = Files.createDirectory(base.resolve(L2S_BACKING_SEGMENT))
        val final = backing.resolve("${L2S_LEAF_PREFIX}a.bin0001.${count.toString().padStart(4, '0')}")
        Files.write(final, payload.toByteArray())
        val intermediate = backing.resolve("${L2S_LEAF_PREFIX}a.bin0001")
        Files.createSymbolicLink(intermediate, final.fileName)
        val links = names.map { Files.createSymbolicLink(guest.resolve(it), intermediate) }
        return Triple(guest, links, backing)
    }

    private fun ordinaryTree(): Path {
        val root = Files.createTempDirectory("fastio-plain")
        Files.write(root.resolve("a.txt"), "abc".toByteArray())
        val sub = Files.createDirectory(root.resolve("sub"))
        Files.write(sub.resolve("b.txt"), "de".toByteArray())
        Files.createSymbolicLink(root.resolve("plain-link"), sub)
        return root
    }

    // ── name parsing (get_link_count() in link2symlink.c) ────────────────────

    @Test
    fun `the reference count is read from the same name shape PRoot writes`() {
        assertEquals(2, l2sLinkCount(".l2s.a.bin0001.0002"))
        assertEquals(12, l2sLinkCount(".l2s.x0001.0012"))
        assertEquals(123456789, l2sLinkCount(".l2s.x0001.123456789"))
        // PRoot's own rejections: not the prefix, too short, the four digits
        // before the last dot are not digits, count not 4..9 digits.
        assertNull(l2sLinkCount("a.bin0001.0002"))
        assertNull(l2sLinkCount(".l2s.a.0002"))
        assertNull(l2sLinkCount(".l2s.abcd.0002"))
        assertNull(l2sLinkCount(".l2s.a0001.002"))
        assertNull(l2sLinkCount(".l2s.a0001.0002x"))
        assertNull(l2sLinkCount(".l2s.a0001"))
    }

    @Test
    fun `a backing directory anywhere in the path is recognised`() {
        assertTrue(isInsideL2sBacking(Path.of("/data/files/alpine-rootfs/.l2s-backing/.l2s.a0001")))
        assertTrue(isInsideL2sBacking(Path.of(".l2s-backing/x")))
        assertFalse(isInsideL2sBacking(Path.of("/data/files/alpine-rootfs/usr/bin")))
        // A name that merely contains the string is not the directory.
        assertFalse(isInsideL2sBacking(Path.of("/x/my.l2s-backing.txt")))
    }

    // ── chain reading ───────────────────────────────────────────────────────

    @Test
    fun `an L2S chain is read as link, intermediate, counted final`() {
        val (_, links, backing) = fixture()
        val chain = readL2sLink(links[0])
        assertNotNull("an L2S link must be recognised", chain)
        assertEquals(backing.resolve("${L2S_LEAF_PREFIX}a.bin0001"), chain!!.target)
        assertEquals(backing.resolve("${L2S_LEAF_PREFIX}a.bin0001.0002"), chain.final)
        assertTrue("the final's name carries the count", chain.counted)
    }

    @Test
    fun `a plain symlink and a plain file are not L2S`() {
        val root = ordinaryTree()
        assertNull(readL2sLink(root.resolve("plain-link")))
        assertNull(readL2sLink(root.resolve("a.txt")))
        // A dangling symlink pointing at an ordinary missing name: still not L2S.
        val dangling = Files.createSymbolicLink(root.resolve("dangling"), root.resolve("nope"))
        assertNull(readL2sLink(dangling))
    }

    @Test
    fun `a broken L2S chain is still recognised`() {
        // The state a half-run host unlink leaves: the link survives, the
        // backing file is gone. "Cannot prove it is fine" must not read as fine.
        val base = Files.createTempDirectory("fastio-l2s-broken")
        val guest = Files.createDirectory(base.resolve("work"))
        val backing = Files.createDirectory(base.resolve(L2S_BACKING_SEGMENT))
        val intermediate = backing.resolve("${L2S_LEAF_PREFIX}a.bin0001")
        Files.createSymbolicLink(intermediate, Path.of(".l2s.a.bin0001.0002")) // final never created
        val link = Files.createSymbolicLink(guest.resolve("a.bin"), intermediate)
        val chain = readL2sLink(link)
        assertNotNull(chain)
        assertFalse("no counted final was reachable", chain!!.counted)
    }

    // ── tree scan ───────────────────────────────────────────────────────────

    @Test
    fun `a tree carrying an L2S link is found, an ordinary tree is not`() {
        val (guest, _, _) = fixture()
        val hit = L2sScan()
        scanForL2sLinks(guest, 1_000, hit)
        assertEquals(2, hit.links.size)
        assertTrue(hit.found)
        assertFalse(hit.inconclusive)

        val plain = L2sScan()
        scanForL2sLinks(ordinaryTree(), 1_000, plain)
        assertFalse("a plain symlink must not be flagged", plain.found)
        assertFalse(plain.inconclusive)
        assertTrue(plain.visited > 0)
    }

    @Test
    fun `a scan that runs out of budget is inconclusive, not clean`() {
        val root = Files.createTempDirectory("fastio-l2s-budget")
        Files.write(root.resolve("a.txt"), "a".toByteArray())
        Files.write(root.resolve("b.txt"), "b".toByteArray())
        val scan = L2sScan()
        scanForL2sLinks(root, 1, scan)
        assertTrue(scan.truncated)
        assertFalse(scan.found)
        assertTrue("absence of hits proves nothing when the walk stopped", scan.inconclusive)
        assertTrue(scan.describe().contains("could not be fully checked"))
    }

    @Test
    fun `an unreadable entry makes the scan inconclusive`() {
        val scan = L2sScan()
        scan.errors.add("/x/y: Permission denied")
        assertTrue(scan.inconclusive)
    }

    // ── the decision point ──────────────────────────────────────────────────

    @Test
    fun `the ordinary tree keeps the fast path`() {
        val root = ordinaryTree()
        assertNull(firstL2sTree(listOf("/var/minis/workspace/plain" to root)))
        // A regular file costs no walk at all — the common `rm file` / `cp file`.
        assertNull(firstL2sTree(listOf("/var/minis/workspace/plain/a.txt" to root.resolve("a.txt"))))
        // A missing path is not this check's business.
        assertNull(firstL2sTree(listOf("/x/missing" to root.resolve("missing"))))
    }

    @Test
    fun `an L2S tree is refused with a message naming the link and the remedy`() {
        val (guest, links, _) = fixture()
        val detail = firstL2sTree(listOf("/var/minis/workspace/work" to guest))
        assertNotNull(detail)
        assertTrue(detail!!.contains(links[0].toString()))
        assertTrue("the remedy must be named", detail.contains("inside the shell"))
        assertTrue("the consequence must be named", detail.contains("orphan"))
    }

    @Test
    fun `a single L2S file is refused without walking anything`() {
        val (_, links, _) = fixture()
        val detail = firstL2sTree(listOf("/var/minis/workspace/work/a.bin" to links[0]))
        assertNotNull(detail)
        assertTrue(detail!!.contains("faked hard link"))
    }

    @Test
    fun `the backing store itself is refused outright`() {
        val (_, _, backing) = fixture()
        val detail = firstL2sTree(listOf("/data/rootfs/.l2s-backing" to backing))
        assertNotNull(detail)
        assertTrue(detail!!.contains("backing store"))
    }

    @Test
    fun `an inconclusive tree is refused rather than assumed clean`() {
        val root = Files.createTempDirectory("fastio-l2s-inconclusive")
        Files.write(root.resolve("a.txt"), "a".toByteArray())
        val detail = firstL2sTree(listOf("/w" to root), maxEntries = 1)
        assertNotNull("a tree that cannot be fully checked must not pass", detail)
        assertTrue(detail!!.contains("cannot be shown to be free"))
    }

    @Test
    fun `overwriting an L2S link is refused, overwriting an ordinary name is not`() {
        val (guest, links, _) = fixture()
        val detail = l2sTargetRefusal("/var/minis/workspace/work/a.bin", links[0])
        assertNotNull(detail)
        assertTrue(detail!!.contains("replacing"))

        val root = ordinaryTree()
        assertNull(l2sTargetRefusal("/w/a.txt", root.resolve("a.txt")))
        assertNull(l2sTargetRefusal("/w/plain-link", root.resolve("plain-link")))
        assertNull("a missing target has nothing to orphan", l2sTargetRefusal("/w/none", root.resolve("none")))
    }

    // ── archive members ─────────────────────────────────────────────────────

    @Test
    fun `a tar member linking into the backing store is refused`() {
        assertNotNull(l2sLinkNameRefusal("/data/files/alpine-rootfs/.l2s-backing/.l2s.a.bin0001"))
        assertNotNull(l2sLinkNameRefusal(".l2s-backing/.l2s.x"))
        // Ordinary link targets, including relative and absolute ones, are fine.
        assertNull(l2sLinkNameRefusal("sub/b.txt"))
        assertNull(l2sLinkNameRefusal("/etc/hostname"))
        assertNull(l2sLinkNameRefusal("../sibling"))
        assertNull(l2sLinkNameRefusal(""))
    }

    @Test
    fun `tar extraction refuses an archive whose symlink points into the backing store`() {
        val dest = Files.createTempDirectory("fastio-l2s-extract")
        val member = TarMember(
            name = "planted",
            type = '2',
            size = 0L,
            mode = 0b111_101_101,
            mtimeSeconds = 0L,
            linkName = "/data/files/alpine-rootfs/.l2s-backing/.l2s.a.bin0001",
        )
        val refusal = tarEntryTarget(dest, member)
        assertTrue("must be refused before anything is written", refusal is TarRefusal.BackingStore)

        val ordinary = TarMember("ok", '2', 0L, 0b111_101_101, 0L, "target.txt")
        assertNull("an ordinary symlink member is untouched by this rule", tarEntryTarget(dest, ordinary))
    }

    @Test
    fun `tar creation refuses to store an L2S link`() {
        val (guest, links, _) = fixture()
        Files.write(guest.resolve("plain.txt"), "ok".toByteArray())
        val out = TarCreateOutcome()
        val sink = java.io.ByteArrayOutputStream()
        tarCreate(sink, listOf(guest to guest.fileName.toString()), 1_000, out)

        assertTrue(
            "the per-entry guard must refuse the link itself",
            out.errors.any { it.contains("faked hard link") },
        )
        assertEquals("the ordinary file still made it", 1L, out.files)
        assertEquals("no symlink member was emitted", 0L, out.symlinks)
        assertTrue("the original link is untouched", Files.isSymbolicLink(links[0]))
        // The archive must not name the link at all.
        val members = java.io.ByteArrayInputStream(sink.toByteArray()).let { stream ->
            val reader = TarReader(stream, 64L * 1024 * 1024)
            val names = ArrayList<String>()
            while (true) {
                val m = reader.next() ?: break
                names.add(m.name)
                reader.skipData()
            }
            names
        }
        assertTrue(members.toString(), members.any { it.endsWith("plain.txt") })
        assertFalse("the L2S link must not be a member", members.any { it.endsWith("a.bin") })
    }

    // ── the engines' per-entry race guard ───────────────────────────────────

    @Test
    fun `copying a tree leaves an L2S link behind and reports it`() {
        val (guest, links, _) = fixture()
        Files.write(guest.resolve("plain.txt"), "ok".toByteArray())
        val out = CopyOutcome()
        copyTree(guest, guest.parent.resolve("copy"), force = false, out = out)

        assertEquals("only the ordinary file is copied", 1L, out.files)
        assertTrue(
            "the refusal has to reach the caller",
            out.errors.any { it.contains("faked hard link") },
        )
        assertFalse(
            "a copy of an L2S link would die with the original, so none may exist",
            Files.exists(guest.parent.resolve("copy/a.bin"), LinkOption.NOFOLLOW_LINKS),
        )
        assertTrue("the original link is untouched", Files.isSymbolicLink(links[0]))
    }

    @Test
    fun `deleting a tree leaves L2S links in place, deletes the rest and says so`() {
        val (guest, links, _) = fixture()
        Files.write(guest.resolve("plain.txt"), "abc".toByteArray())
        val sub = Files.createDirectory(guest.resolve("sub"))
        Files.write(sub.resolve("n.txt"), "n".toByteArray())
        val totals = WalkTotals()

        deleteTree(guest, totals)

        assertEquals("both links were refused", 2L, totals.refusedLinks)
        assertTrue(Files.isSymbolicLink(links[0]))
        assertTrue(Files.isSymbolicLink(links[1]))
        assertFalse("the ordinary file is gone", Files.exists(guest.resolve("plain.txt")))
        assertFalse(Files.exists(sub.resolve("n.txt")))
        assertTrue(
            "the refusal must be visible as an error, not a silent partial",
            totals.errors.any { it.contains("faked hard link") },
        )
        // The directories that still hold a refused link cannot be removed.
        assertTrue(Files.exists(guest))
    }

    @Test
    fun `tar extraction refuses to replace an existing L2S link`() {
        val (guest, links, _) = fixture()
        // An archive holding a plain regular file whose member name is `a.bin`
        // — packing the file itself, so the member is exactly that name.
        val src = Files.createDirectory(guest.parent.resolve("src"))
        Files.write(src.resolve("a.bin"), "new".toByteArray())
        val archive = java.io.ByteArrayOutputStream()
        tarCreate(archive, listOf(src.resolve("a.bin") to "a.bin"), 100L, TarCreateOutcome())

        // Extracting it with --force onto the existing L2S link would unlink
        // that name host-side, i.e. orphan its backing file.
        val dest = Files.createDirectory(guest.parent.resolve("dest"))
        Files.createSymbolicLink(dest.resolve("a.bin"), Files.readSymbolicLink(links[0]))
        val out = TarExtractOutcome()
        tarExtract(java.io.ByteArrayInputStream(archive.toByteArray()), dest, true, 100L, out)

        assertTrue(
            "the overwrite must be refused with a reason: ${out.errors}",
            out.errors.any { it.contains("faked hard link") },
        )
        assertEquals("nothing may be written over the link", 0L, out.files)
        assertTrue("the link is still there", Files.isSymbolicLink(dest.resolve("a.bin")))
        // And an ordinary existing file is still replaced, as before.
        val dest2 = Files.createDirectory(guest.parent.resolve("dest2"))
        Files.write(dest2.resolve("a.bin"), "old".toByteArray())
        val out2 = TarExtractOutcome()
        tarExtract(java.io.ByteArrayInputStream(archive.toByteArray()), dest2, true, 100L, out2)
        assertTrue(out2.errors.toString(), out2.errors.isEmpty())
        assertEquals("new", String(Files.readAllBytes(dest2.resolve("a.bin"))))
    }

    @Test
    fun `a tree of ordinary symlinks is still deleted and copied as before`() {
        val base = Files.createTempDirectory("fastio-plain-case")
        val root = Files.createDirectory(base.resolve("tree"))
        Files.write(root.resolve("a.txt"), "abc".toByteArray())
        val sub = Files.createDirectory(root.resolve("sub"))
        Files.write(sub.resolve("b.txt"), "de".toByteArray())
        Files.createSymbolicLink(root.resolve("plain-link"), sub)
        val out = CopyOutcome()
        copyTree(root, base.resolve("copy-plain"), force = false, out = out)
        assertTrue(out.errors.toString(), out.errors.isEmpty())
        assertTrue(Files.isSymbolicLink(base.resolve("copy-plain/plain-link")))

        val totals = WalkTotals()
        deleteTree(root, totals)
        assertEquals(0L, totals.refusedLinks)
        assertTrue(totals.errors.isEmpty())
        assertFalse(Files.exists(root))
    }
}
