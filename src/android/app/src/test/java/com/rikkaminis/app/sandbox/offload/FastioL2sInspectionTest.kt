package com.rikkaminis.app.sandbox.offload

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Isolated NIO observations; these tests never inspect the application's store. */
class FastioL2sInspectionTest {
    private fun attrs(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)

    private fun link(): Path {
        val dir = Files.createTempDirectory("l2s-inspection-")
        return Files.createSymbolicLink(dir.resolve("face"), Path.of("ordinary-missing"))
    }

    @Test fun ordinaryFileIsCleanWithoutReadingLink() {
        val file = Files.write(Files.createTempDirectory("l2s-file-").resolve("plain"), byteArrayOf(1))
        val state = inspectL2sEntry(file, readLink = { error("a regular file is not a link") })
        assertTrue(state is L2sInspection.Clean)
        assertTrue((state as L2sInspection.Clean).attributes!!.isRegularFile)
    }

    @Test fun ordinaryDanglingLinkIsCleanAndRetained() {
        val face = link()
        assertTrue(inspectL2sEntry(face) is L2sInspection.Clean)
        assertNull(firstL2sTree(listOf("/w/face" to face)))
        assertNull(l2sTargetRefusal("/w/face", face))
        assertTrue(Files.isSymbolicLink(face))
    }

    @Test fun missingNameIsCleanOnlyAfterExplicitNoSuchFile() {
        val path = Path.of("synthetic-missing")
        val state = inspectL2sEntry(path, readAttributes = { throw NoSuchFileException(it.toString()) })
        assertTrue(state is L2sInspection.Clean)
        assertNull((state as L2sInspection.Clean).attributes)
    }

    @Test fun attributeReadFailureIsUnknown() {
        val state = inspectL2sEntry(Path.of("synthetic-denied"), readAttributes = { throw AccessDeniedException(it.toString()) })
        assertTrue(state is L2sInspection.Unknown)
        assertTrue((state as L2sInspection.Unknown).reason.contains("attributes"))
    }

    @Test fun knownSymlinkReadFailureIsUnknown() {
        val face = link()
        val state = inspectL2sEntry(face, readLink = { throw IOException("injected link read failure") })
        assertTrue(state is L2sInspection.Unknown)
        assertTrue(Files.isSymbolicLink(face))
    }

    @Test fun knownSymlinkDisappearanceDuringReadIsUnknown() {
        val face = link()
        val state = inspectL2sEntry(face, readLink = { throw NoSuchFileException(it.toString()) })
        assertTrue(state is L2sInspection.Unknown)
    }

    @Test fun currentBrokenAndOldColocatedLayoutsRemainManaged() {
        val dir = Files.createTempDirectory("l2s-layouts-")
        val current = Files.createSymbolicLink(dir.resolve("current"), Path.of(".l2s-backing/not-a-prefix"))
        val old = Files.createSymbolicLink(dir.resolve("old"), Path.of(".l2s.legacy0001"))
        for (face in listOf(current, old)) {
            val state = inspectL2sEntry(face)
            assertTrue(state is L2sInspection.Managed)
            assertFalse((state as L2sInspection.Managed).chain.counted)
            assertNotNull(firstL2sTree(listOf("/w/face" to face)))
        }
    }

    @Test fun secondHopReadFailureCannotDowngradeManaged() {
        val face = link()
        var reads = 0
        val state = inspectL2sEntry(face, readLink = {
            reads++
            if (reads == 1) Path.of(".l2s.broken0001") else throw AccessDeniedException(it.toString())
        })
        assertTrue(state is L2sInspection.Managed)
        assertFalse((state as L2sInspection.Managed).chain.counted)
        assertEquals(2, reads)
    }

    @Test fun topLevelUnknownRefusesBothDecisions() {
        val face = link()
        val observe: (Path) -> L2sInspection = { path ->
            inspectL2sEntry(path, readLink = { throw IOException("cannot inspect") })
        }
        val tree = firstL2sTree(listOf("/w/face" to face), inspect = observe)
        val overwrite = l2sTargetRefusal("/w/face", face, inspect = observe)
        assertNotNull(tree)
        assertNotNull(overwrite)
        assertTrue(tree!!.contains("could not be fully checked"))
        assertTrue(overwrite!!.contains("inside the shell"))
    }

    @Test fun nestedReadFailureMakesScanInconclusiveAndRefusesTree() {
        val face = link()
        val observe: (Path) -> L2sInspection = { path ->
            inspectL2sEntry(path, readLink = { throw IOException("cannot inspect") })
        }
        val scan = L2sScan()
        scanForL2sLinks(face.parent, 100, scan, observe)
        assertFalse(scan.found)
        assertTrue(scan.inconclusive)
        assertEquals(1, scan.errors.size)
        assertNotNull(firstL2sTree(listOf("/w" to face.parent), inspect = observe))
    }

    @Test fun rootAttributeFailureMakesScanInconclusive() {
        val scan = L2sScan()
        val observe: (Path) -> L2sInspection = { path ->
            inspectL2sEntry(path, readAttributes = { throw AccessDeniedException(it.toString()) })
        }
        scanForL2sLinks(Path.of("synthetic-denied"), 100, scan, observe)
        assertTrue(scan.inconclusive)
        assertEquals(0L, scan.visited)
    }

    @Test fun walkerSymlinkChangingTypeIsNotCleanEvidence() {
        val face = link()
        val plain = Files.write(face.parent.resolve("plain"), byteArrayOf(1))
        val observe: (Path) -> L2sInspection = { path ->
            if (path == face) L2sInspection.Clean(attrs(plain)) else inspectL2sEntry(path)
        }
        val scan = L2sScan()
        scanForL2sLinks(face.parent, 100, scan, observe)
        assertTrue(scan.inconclusive)
        assertTrue(scan.errors.single().contains("changed"))
    }

    @Test fun legacyReaderThrowsOnUnknownInsteadOfReturningNull() {
        val face = link()
        try {
            readL2sLink(face, inspect = { L2sInspection.Unknown("injected unknown") })
            fail("an engine must not proceed from an unknown observation")
        } catch (expected: IOException) {
            assertTrue(expected.message!!.contains("injected unknown"))
        }
        assertTrue(Files.isSymbolicLink(face))
    }

    @Test fun repeatedUnknownRequestsRemainRefusedAndDoNotMutate() {
        val face = link()
        val target = Files.readSymbolicLink(face)
        repeat(2) {
            assertNotNull(firstL2sTree(listOf("/w/face" to face), inspect = { L2sInspection.Unknown("denied") }))
        }
        assertEquals(target, Files.readSymbolicLink(face))
    }

    @Test fun budgetExhaustionIsStillInconclusive() {
        val face = link()
        val scan = L2sScan()
        scanForL2sLinks(face.parent, 1, scan)
        assertTrue(scan.inconclusive)
        assertTrue(scan.truncated)
        assertNotNull(firstL2sTree(listOf("/w" to face.parent), 1))
    }
}
