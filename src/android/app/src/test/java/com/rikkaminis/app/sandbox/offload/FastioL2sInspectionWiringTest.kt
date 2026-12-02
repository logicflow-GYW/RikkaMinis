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
}
