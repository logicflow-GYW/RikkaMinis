package com.rikkaminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * [S-01] A recursive `--force` merge replaces EVERY same-named leaf under the
 * existing target directory, so the handler's single top-level target check
 * cannot cover it. Each replacement point asks for itself.
 *
 * Fixtures are real NIO trees on a temp directory, driven through the
 * production [copyTree] and the production [inspectL2sEntry] /
 * [l2sTargetRefusal] helpers — no PRoot is involved, so these pin source-level
 * behaviour only (the backing-file reference count that a host unlink skips is
 * NOT measured here).
 */
class FastioCopyL2sTargetTest {

    /** A two-hop PRoot chain: face -> intermediate -> counted final. */
    private fun managedFace(dir: Path, leaf: String = "a.txt"): Path {
        val backing = Files.createDirectories(dir.resolve(L2S_BACKING_SEGMENT))
        val final = backing.resolve("${L2S_LEAF_PREFIX}$leaf" + "0001.0002")
        Files.write(final, "old bytes".toByteArray())
        val intermediate = backing.resolve("${L2S_LEAF_PREFIX}$leaf" + "0001")
        Files.createSymbolicLink(intermediate, final.fileName)
        return Files.createSymbolicLink(dir.resolve(leaf), intermediate)
    }

    @Test
    fun `a nested managed target is refused and nothing is replaced`() {
        val base = Files.createTempDirectory("fastio-cp-l2s-nested")
        val src = Files.createDirectory(base.resolve("src"))
        Files.write(src.resolve("a.txt"), "replacement".toByteArray())
        val dst = Files.createDirectory(base.resolve("dst"))
        val face = managedFace(dst)
        val backingFinal = dst.resolve(L2S_BACKING_SEGMENT).resolve("${L2S_LEAF_PREFIX}a.txt" + "0001.0002")
        val out = CopyOutcome()

        copyTree(src, dst, force = true, out = out)

        assertTrue("the refusal has to reach the caller: ${out.errors}", out.errors.isNotEmpty())
        assertTrue(
            "the reason must name the orphaned backing file: ${out.errors}",
            out.errors.any { it.contains("orphan") },
        )
        assertEquals("nothing may be replaced", 0L, out.overwritten)
        assertEquals("nothing may be written", 0L, out.files)
        assertTrue("the face must survive as a link", Files.isSymbolicLink(face))
        assertEquals("old bytes", String(Files.readAllBytes(dst.resolve("a.txt"))))
        assertTrue("the backing file must still be there", Files.exists(backingFinal, LinkOption.NOFOLLOW_LINKS))
    }

    @Test
    fun `an ordinary nested target is still replaced`() {
        val base = Files.createTempDirectory("fastio-cp-l2s-control")
        val src = Files.createDirectory(base.resolve("src"))
        Files.write(src.resolve("a.txt"), "replacement".toByteArray())
        val dst = Files.createDirectory(base.resolve("dst"))
        Files.write(dst.resolve("a.txt"), "old".toByteArray())
        val out = CopyOutcome()

        copyTree(src, dst, force = true, out = out)

        assertTrue("the ordinary merge must not be refused: ${out.errors}", out.errors.isEmpty())
        assertEquals(1L, out.overwritten)
        assertEquals(1L, out.files)
        assertEquals("replacement", String(Files.readAllBytes(dst.resolve("a.txt"))))
    }

    @Test
    fun `an ordinary symlink nested target is replaced, not refused`() {
        val base = Files.createTempDirectory("fastio-cp-plain-link")
        val src = Files.createDirectory(base.resolve("src"))
        Files.write(src.resolve("a.txt"), "replacement".toByteArray())
        val dst = Files.createDirectory(base.resolve("dst"))
        Files.write(dst.resolve("elsewhere.txt"), "x".toByteArray())
        Files.createSymbolicLink(dst.resolve("a.txt"), dst.resolve("elsewhere.txt"))
        val out = CopyOutcome()

        copyTree(src, dst, force = true, out = out)

        assertTrue("a plain link is not PRoot bookkeeping: ${out.errors}", out.errors.isEmpty())
        assertFalse(Files.isSymbolicLink(dst.resolve("a.txt")))
        assertEquals("replacement", String(Files.readAllBytes(dst.resolve("a.txt"))))
    }

    @Test
    fun `without force an existing nested target is still reported and left alone`() {
        val base = Files.createTempDirectory("fastio-cp-l2s-noforce")
        val src = Files.createDirectory(base.resolve("src"))
        Files.write(src.resolve("a.txt"), "replacement".toByteArray())
        val dst = Files.createDirectory(base.resolve("dst"))
        val face = managedFace(dst)
        val out = CopyOutcome()

        copyTree(src, dst, force = false, out = out)

        assertEquals(1, out.errors.size)
        assertTrue(out.errors[0].endsWith("already exists"))
        assertTrue(Files.isSymbolicLink(face))
    }

    @Test
    fun `a top-level managed target is refused by the engine as well as by the handler`() {
        val base = Files.createTempDirectory("fastio-cp-l2s-top")
        val src = Files.write(base.resolve("a.txt"), "replacement".toByteArray())
        val face = managedFace(base, leaf = "victim.txt")
        val out = CopyOutcome()

        copyTree(src, face, force = true, out = out)

        assertTrue("the engine must not unlink a managed face: ${out.errors}", out.errors.isNotEmpty())
        assertTrue(Files.isSymbolicLink(face))
        assertEquals("old bytes", String(Files.readAllBytes(face)))
    }

    /**
     * The cross-device `mv` fallback is the same engine with `force = true`, so
     * it inherits the guard — but it must also keep the semantics that made the
     * refusal safe: the source is NOT deleted when the copy reported errors.
     */
    @Test
    fun `a cross-device move that hits a nested managed target keeps both trees`() {
        val base = Files.createTempDirectory("fastio-mv-l2s-nested")
        val src = Files.createDirectory(base.resolve("src"))
        Files.write(src.resolve("a.txt"), "replacement".toByteArray())
        val dst = Files.createDirectory(base.resolve("dst"))
        val face = managedFace(dst)
        val out = MoveOutcome()

        copyDeleteFallback(src, dst, force = true, out = out)

        assertEquals("copy+delete", out.method)
        assertTrue("the move must report the refusal: ${out.errors}", out.errors.isNotEmpty())
        assertTrue(
            "the source must survive a failed move: ${out.errors}",
            Files.exists(src.resolve("a.txt"), LinkOption.NOFOLLOW_LINKS),
        )
        assertTrue("the face must survive as a link", Files.isSymbolicLink(face))
        assertEquals("old bytes", String(Files.readAllBytes(dst.resolve("a.txt"))))
    }
}
