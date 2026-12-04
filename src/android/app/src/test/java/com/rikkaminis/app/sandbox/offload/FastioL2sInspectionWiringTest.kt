package com.rikkaminis.app.sandbox.offload

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Source wiring complements (never replaces) executable I/O failure tests. */
class FastioL2sInspectionWiringTest {
    private fun source(name: String = "FastioL2s.kt"): String {
        val relative = "src/android/app/src/main/java/com/rikkaminis/app/sandbox/offload/$name"
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            val file = File(dir, relative)
            if (file.isFile) return file.readText()
            dir = dir.parentFile
        }
        error("missing $relative")
    }

    @Test fun allDecisionConsumersRetainUnknown() {
        val code = source().lines().filterNot {
            it.trimStart().startsWith("//") || it.trimStart().startsWith("*")
        }.joinToString("\n")
        val scan = code.substringAfter("internal fun scanForL2sLinks(").substringBefore("internal fun firstL2sTree(")
        assertTrue(scan.contains("is L2sInspection.Unknown -> out.errors.add(result.reason)"))
        val first = code.substringAfter("internal fun firstL2sTree(").substringBefore("private fun unknownRefusal(")
        assertTrue(first.contains("state is L2sInspection.Unknown) return unknownRefusal("))
        assertTrue(first.contains("scanForL2sLinks(path, maxEntries, scan, inspect)"))
        val target = code.substringAfter("internal fun l2sTargetRefusal(").substringBefore("internal fun l2sLinkNameRefusal(")
        assertTrue(target.contains("state is L2sInspection.Unknown) return unknownRefusal("))
        assertFalse(first.contains("Files.exists("))
        assertFalse(target.contains("Files.exists("))
    }

    @Test fun legacyEngineEntryCannotTreatUnknownAsNull() {
        val code = source().substringAfter("internal fun readL2sLink(").substringBefore("internal class L2sScan")
        assertTrue(code.contains("is L2sInspection.Unknown -> throw IOException(result.reason)"))
        for (name in listOf("FastioCopy.kt", "FastioTar.kt", "FastioOffloadHandler.kt")) {
            assertTrue("$name must still use the shared reader", source(name).contains("readL2sLink(file)"))
        }
    }

    /**
     * [S-01] The handler's single top-level target check answers for ONE name.
     * A recursive `--force` merge replaces every same-named leaf under an
     * existing target directory, so the engine's own replacement point has to
     * ask for itself — before the unlink, not after it.
     */
    @Test fun everyReplacementPointAsksForItsOwnTarget() {
        val code = source("FastioCopy.kt").lines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .joinToString("\n")
        val block = code.substringAfter("override fun visitFile(")
            .substringBefore("override fun visitFileFailed(")
        val ask = block.indexOf("l2sTargetRefusal(target.toString(), target, inspectTarget)")
        assertTrue("copyTree's replacement point must classify the target it replaces", ask >= 0)
        val unlink = block.indexOf("Files.delete(target)")
        assertTrue("copyTree must still unlink the target", unlink >= 0)
        assertTrue("the answer must be consulted BEFORE the unlink", ask < unlink)
        assertTrue(
            "a refusal must return without touching the target",
            block.substring(ask, unlink).contains("return FileVisitResult.CONTINUE"),
        )
        // The seam has to reach the engine, or the UNKNOWN arm is untestable and
        // every caller silently gets the NIO default.
        assertTrue(
            "copyTree must accept the observation seam",
            code.contains("inspectTarget: (Path) -> L2sInspection = { inspectL2sEntry(it) }"),
        )
    }
}
