package com.rikkaminis.app.sandbox.offload

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path

/**
 * [S-01] UNKNOWN arm: an existing target whose classification cannot be read is
 * NOT evidence of "ordinary". Fail-closed means the replacement is refused.
 *
 * Kept apart from [FastioCopyL2sTargetTest] because it drives the observation
 * seam, which only exists in the fixed engine — the baseline contrast run
 * compiles the sibling file against the unfixed blob.
 */
class FastioCopyL2sUnknownTargetTest {

    private fun tree(name: String): Triple<Path, Path, Path> {
        val base = Files.createTempDirectory(name)
        val src = Files.createDirectory(base.resolve("src"))
        Files.write(src.resolve("a.txt"), "replacement".toByteArray())
        val dst = Files.createDirectory(base.resolve("dst"))
        Files.write(dst.resolve("a.txt"), "old".toByteArray())
        return Triple(base, src, dst)
    }

    @Test
    fun `a nested target that cannot be inspected is refused instead of assumed clean`() {
        val (_, src, dst) = tree("fastio-cp-l2s-unknown")
        val out = CopyOutcome()

        copyTree(src, dst, force = true, out = out) { path ->
            inspectL2sEntry(path, readAttributes = { throw AccessDeniedException(it.toString()) })
        }

        assertTrue("an unreadable target must not be overwritten: ${out.errors}", out.errors.isNotEmpty())
        assertTrue(
            "the message must say the check was inconclusive: ${out.errors}",
            out.errors.any { it.contains("cannot be shown to be free") },
        )
        assertEquals(0L, out.overwritten)
        assertEquals(0L, out.files)
        assertEquals("old", String(Files.readAllBytes(dst.resolve("a.txt"))))
    }

    @Test
    fun `a link whose target cannot be read is refused too`() {
        val (_, src, dst) = tree("fastio-cp-l2s-unknown-link")
        Files.delete(dst.resolve("a.txt"))
        Files.createSymbolicLink(dst.resolve("a.txt"), dst.resolve("missing-target"))
        val out = CopyOutcome()

        copyTree(src, dst, force = true, out = out) { path ->
            inspectL2sEntry(path, readLink = { throw AccessDeniedException(it.toString()) })
        }

        assertTrue("an unreadable link must not be unlinked: ${out.errors}", out.errors.isNotEmpty())
        assertEquals(0L, out.overwritten)
        assertTrue(Files.isSymbolicLink(dst.resolve("a.txt")))
    }

    @Test
    fun `the same seam reports clean for an ordinary target and the copy proceeds`() {
        val (_, src, dst) = tree("fastio-cp-l2s-observed")
        val out = CopyOutcome()

        copyTree(src, dst, force = true, out = out) { path -> inspectL2sEntry(path) }

        assertTrue("an ordinary target must still be replaced: ${out.errors}", out.errors.isEmpty())
        assertEquals(1L, out.overwritten)
        assertEquals("replacement", String(Files.readAllBytes(dst.resolve("a.txt"))))
    }
}
