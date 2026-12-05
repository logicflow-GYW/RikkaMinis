package com.rikkaminis.app.data.storage

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class SessionHistoryFilesTest {
    private val id = "11111111-1111-4111-8111-111111111111"
    private val other = "22222222-2222-4222-8222-222222222222"
    private fun root(): File = Files.createTempDirectory("owned-history").toFile().canonicalFile
    private fun fails(block: () -> Unit) { try { block(); fail("must refuse") } catch (_: IllegalArgumentException) { } catch (_: IllegalStateException) { } }
    @Test fun plainColdOwnedRootsProduceOnlyExplicitSidCommand() {
        val r = root(); File(r, "minis-sessions/$id/workspace").mkdirs()
        File(r, "media/2026/01/02/$id").mkdirs(); File(r, "browser_tabs").mkdirs(); File(r, "browser_tabs/$id.json").writeText("{}")
        val files = SessionHistoryFiles(r, File(r, ".l2s-backing")); val plan = files.plan(id)
        assertEquals(3, plan.roots.size); assertFalse(plan.managed)
        val command = files.guestCommand(plan)
        assertTrue(command.startsWith("/bin/busybox rm -rf -- "))
        assertFalse(command.contains(other)); assertFalse(command.contains("shared")); assertFalse(command.contains(".l2s-backing"))
    }
    @Test fun sidAliasInsideSameRootCannotDeleteAnotherSession() {
        val r = root(); val target = File(r, "minis-sessions/$other"); target.mkdirs()
        val sentinel = File(target, "keep"); sentinel.writeText("keep")
        Files.createSymbolicLink(File(r, "minis-sessions/$id").toPath(), target.toPath())
        fails { SessionHistoryFiles(r, File(r, ".l2s-backing")).plan(id) }
        assertEquals("keep", sentinel.readText())
    }
    @Test fun mediaDateOrSessionSymlinkAncestorAndUnexpectedLayoutRefused() {
        for (mode in listOf("year", "day", "session", "layout")) {
            val r = root(); val media = File(r, "media"); media.mkdirs()
            val outside = File(r, "shared"); outside.mkdirs(); File(outside, "keep").writeText("sentinel")
            when (mode) {
                "year" -> Files.createSymbolicLink(File(media, "2026").toPath(), outside.toPath())
                "day" -> { File(media, "2026/01").mkdirs(); Files.createSymbolicLink(File(media, "2026/01/02").toPath(), outside.toPath()) }
                "session" -> { File(media, "2026/01/02").mkdirs(); Files.createSymbolicLink(File(media, "2026/01/02/$id").toPath(), outside.toPath()) }
                else -> File(media, "unexpected").mkdirs()  // unrelated layout: skipped, not fatal
            }
            if (mode == "layout") {
                // A stray non-date directory must not poison every target.
                assertTrue(SessionHistoryFiles(r, File(r, ".l2s-backing")).plan(id).roots.isEmpty())
            } else {
                fails { SessionHistoryFiles(r, File(r, ".l2s-backing")).plan(id) }
            }
            assertEquals("sentinel", File(outside, "keep").readText())
        }
    }
    @Test fun managedChainOnlyQualifiesForExactlyItsBackingRoot() {
        val r = root(); val backing = File(r, ".l2s-backing"); backing.mkdirs()
        val workspace = File(r, "minis-sessions/$id/workspace"); workspace.mkdirs()
        val final = File(backing, ".l2s.test0001.0002"); final.writeText("body")
        val mid = File(backing, ".l2s.test0001")
        Files.createSymbolicLink(mid.toPath(), final.toPath().fileName)
        Files.createSymbolicLink(File(workspace, "link").toPath(), mid.toPath())
        assertTrue(SessionHistoryFiles(r, backing).plan(id).managed)
        fails { SessionHistoryFiles(r, File(r, "wrong-backing")).plan(id) }
        assertEquals("body", final.readText())
    }
    @Test fun brokenManagedChainIsUnknownNotPlainFileDeletion() {
        val r = root(); val workspace = File(r, "minis-sessions/$id/workspace"); workspace.mkdirs()
        Files.createSymbolicLink(File(workspace, "link").toPath(), File(r, ".l2s-backing/.l2s.bad0001").toPath())
        fails { SessionHistoryFiles(r, File(r, ".l2s-backing")).plan(id) }
    }
    @Test fun absentOwnedRootIsNotAuthorityToDeleteSharedOrMounts() {
        val r = root(); val sentinel = File(r, "shared/keep"); sentinel.parentFile!!.mkdirs(); sentinel.writeText("keep")
        val files = SessionHistoryFiles(r, File(r, ".l2s-backing")); val plan = files.plan(id)
        assertTrue(plan.roots.isEmpty()); assertEquals(":", files.guestCommand(plan)); assertEquals("keep", sentinel.readText())
    }
}
