package com.rikkaminis.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * [l2s-guest-tmp-delegation] The pure half of the guest-temp sweep's routing.
 *
 * These tests pin the three things that decide whether a 60 s sweep orphans a
 * backing file: which route an entry takes, whether its host path maps to a
 * guest path at all, and whether the generated shell command is safe to splice
 * into `/bin/sh -c`.
 */
class GuestTmpDelegationTest {

    private fun linkTo(dir: Path, name: String, target: String): Path =
        Files.createSymbolicLink(dir.resolve(name), Path.of(target))

    private fun scanOf(root: Path, maxEntries: Long = 10_000L): com.rikkaminis.app.sandbox.offload.L2sScan {
        val scan = com.rikkaminis.app.sandbox.offload.L2sScan()
        com.rikkaminis.app.sandbox.offload.scanForL2sLinks(root, maxEntries, scan)
        return scan
    }

    // ── routing ────────────────────────────────────────────────────────────

    @Test
    fun ordinaryTreeKeepsTheCheapHostUnlink() {
        val dir = Files.createTempDirectory("tmp-route-plain")
        Files.write(dir.resolve("a.log"), byteArrayOf(1, 2, 3))
        Files.createDirectory(dir.resolve("sub"))
        Files.write(dir.resolve("sub/b.txt"), byteArrayOf(4))
        assertEquals(GuestTmpRoute.HOST_UNLINK, internalGuestTmpRoute(scanOf(dir)))
    }

    @Test
    fun aChainAnywhereInTheTreeForcesPRootDelegation() {
        val dir = Files.createTempDirectory("tmp-route-chain")
        Files.createDirectory(dir.resolve("nested"))
        // A current-layout managed chain, dangling on purpose: a half-run unlink
        // leaves exactly this, and it still carries a count PRoot must decrement.
        linkTo(dir.resolve("nested"), "face", ".l2s-backing/.l2s.a.bin0001")
        assertEquals(GuestTmpRoute.PRoot_DELEGATE, internalGuestTmpRoute(scanOf(dir)))
    }

    @Test
    fun anOldColocatedChainAlsoForcesDelegation() {
        val dir = Files.createTempDirectory("tmp-route-legacy")
        linkTo(dir, "face", ".l2s.legacy0001")
        assertEquals(GuestTmpRoute.PRoot_DELEGATE, internalGuestTmpRoute(scanOf(dir)))
    }

    @Test
    fun anOrdinarySymlinkAloneDoesNotForceDelegation() {
        val dir = Files.createTempDirectory("tmp-route-plain-link")
        linkTo(dir, "link", "/etc/hostname")
        assertEquals(GuestTmpRoute.HOST_UNLINK, internalGuestTmpRoute(scanOf(dir)))
    }

    @Test
    fun aTruncatedWalkDelegatesInsteadOfLeaking() {
        // The deletion decision was already made by the age gate; truncation
        // only means the cheap host path cannot be proven safe. PRoot's rm is
        // correct for both shapes, so this must NOT become a permanent keep.
        val dir = Files.createTempDirectory("tmp-route-truncated")
        repeat(5) { Files.write(dir.resolve("f$it"), byteArrayOf(1)) }
        val scan = scanOf(dir, maxEntries = 2L)
        assertTrue(scan.truncated)
        assertTrue(scan.errors.isEmpty())
        assertEquals(GuestTmpRoute.PRoot_DELEGATE, internalGuestTmpRoute(scan))
    }

    @Test
    fun aReadErrorIsNeverEvidenceOfClean() {
        val scan = com.rikkaminis.app.sandbox.offload.L2sScan()
        scan.errors.add("synthetic: cannot read attributes")
        assertEquals(GuestTmpRoute.KEEP_UNKNOWN, internalGuestTmpRoute(scan))
    }

    @Test
    fun anUnreadableSubdirectoryKeepsTheWholeEntry() {
        // A link whose target cannot be read is UNKNOWN, not CLEAN: the sweep
        // must not fall back to a host unlink on a tree it could not observe.
        val dir = Files.createTempDirectory("tmp-route-unreadable")
        linkTo(dir, "face", ".l2s-backing/.l2s.a.bin0001")
        val scan = com.rikkaminis.app.sandbox.offload.L2sScan()
        com.rikkaminis.app.sandbox.offload.scanForL2sLinks(dir, 10_000L, scan) { path ->
            com.rikkaminis.app.sandbox.offload.inspectL2sEntry(
                path,
                readLink = { throw java.io.IOException("injected") },
            )
        }
        assertEquals(GuestTmpRoute.KEEP_UNKNOWN, internalGuestTmpRoute(scan))
    }

    // ── host → guest mapping ───────────────────────────────────────────────

    @Test
    fun aPathInsideTheRootfsMapsToItsGuestAbsolutePath() {
        val rootfs = Files.createTempDirectory("rootfs-map")
        val target = rootfs.resolve("tmp/build")
        Files.createDirectories(target)
        assertEquals("/tmp/build", guestTmpGuestPath(rootfs.toFile(), target))
    }

    @Test
    fun theRootfsItselfIsNotADelegatableTarget() {
        val rootfs = Files.createTempDirectory("rootfs-self")
        assertNull("deleting the rootfs root would be catastrophic", guestTmpGuestPath(rootfs.toFile(), rootfs))
    }

    @Test
    fun aPathOutsideTheRootfsIsRefused() {
        val rootfs = Files.createTempDirectory("rootfs-guard")
        val outside = Files.createTempDirectory("rootfs-elsewhere")
        assertNull(guestTmpGuestPath(rootfs.toFile(), outside.resolve("tmp")))
        // A sibling whose name merely PREFIXES the rootfs must not pass either.
        assertNull(guestTmpGuestPath(rootfs.toFile(), Path.of(rootfs.toString() + "-evil")))
    }

    @Test
    fun aDotDotEscapeIsRefusedAfterNormalization() {
        val rootfs = Files.createTempDirectory("rootfs-dotdot")
        val escaping = rootfs.resolve("tmp/../../etc")
        assertNull(guestTmpGuestPath(rootfs.toFile(), escaping))
    }

    // ── command generation ─────────────────────────────────────────────────

    @Test
    fun emptyListSpawnsNothing() {
        assertNull(guestTmpRmCommand(emptyList()))
    }

    @Test
    fun eachPathIsSingleQuotedAndOptionParsingIsTerminated() {
        val cmd = guestTmpRmCommand(listOf("/tmp/a", "/tmp/-rf"))
        assertEquals("/bin/rm -rf -- '/tmp/a' '/tmp/-rf'", cmd)
    }

    @Test
    fun anEmbeddedQuoteCannotBreakOutOfTheArgument() {
        val quoted = shellSingleQuote("/tmp/it's")
        assertEquals("'/tmp/it'\\''s'", quoted)
        val cmd = guestTmpRmCommand(listOf("/tmp/it's; rm -rf /"))
        assertNotNull(cmd)
        // The hostile name must stay inside ONE quoted run: the bare `;` that
        // would start a second command has to be inside quotes, never between
        // two arguments. Asserting on quoting only — the `--` terminator is
        // eachPathIsSingleQuotedAndOptionParsingIsTerminated's job, and mixing
        // them made one mutation redden both tests for different reasons.
        assertTrue("must stay quoted: $cmd", cmd!!.contains("'/tmp/it'\\''s; rm -rf /'"))
        assertFalse("no unquoted separator may survive: $cmd", cmd.contains(" / "))
    }
}
