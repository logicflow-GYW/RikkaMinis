package com.rikkaminis.app.backup

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackupReliabilityTest {
    private val valid = """{"format":"openminis.config.backup","version":1,"fields":{}}"""

    @Test fun invalidDocumentsAreRejectedBeforeRollbackRotation() = runBlocking {
        val dir = Files.createTempDirectory("backup-rollback").toFile()
        try {
            val rollback = ConfigBackup.writeSnapshot(dir, valid)
            for (payload in listOf("{}", valid.dropLast(1), valid + " junk",
                valid.replace("\"version\":1", "\"version\":2"))) {
                val before = dir.listFiles()!!.associate { it.name to it.readText() }
                try {
                    ConfigBackup.validatePayload(payload)
                    ConfigBackup.writeSnapshotStreaming(dir) { it.write(valid) }
                    fail("invalid payload accepted")
                } catch (_: ConfigBackup.InvalidBackupException) { }
                assertEquals(before, dir.listFiles()!!.associate { it.name to it.readText() })
                assertEquals(listOf(rollback), ConfigBackup.listSnapshots(dir))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun preflightAndImporterShareVersionAndSizePolicy() {
        assertEquals(1, BackupPayload.parse(valid).getInt("version"))
        assertEquals("openminis.config.backup", BackupPayload.parse("""{"format":"openminis.config.backup"}""").getString("format"))
        for (version in listOf("0", "-1", "2", "1.5", "null", "\"1\"")) {
            assertThrows(IllegalArgumentException::class.java) {
                BackupPayload.parse(valid.replace("\"version\":1", "\"version\":$version"))
            }
        }
        val unicode = valid.dropLast(1) + ",\"label\":\"中文😀\"}"
        val bytes = unicode.toByteArray(Charsets.UTF_8).size.toLong()
        assertEquals(bytes, BackupPayload.utf8Length(unicode))
        BackupPayload.parse(unicode, bytes)
        assertThrows(IllegalArgumentException::class.java) { BackupPayload.parse(unicode, bytes - 1) }
    }

    @Test fun emptyChatListSucceedsAndQueryFailureAbortsExport() = runBlocking {
        assertEquals(emptyList<String>(), readRequiredBackupSource("chat session list") { emptyList<String>() })
        var serialized = false
        try {
            readRequiredBackupSource<List<String>>("chat session list") { throw IOException("injected query failure") }
            serialized = true
            fail("query failure became empty history")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("chat session list"))
            assertEquals("injected query failure", e.cause!!.message)
        }
        assertFalse(serialized)
        val cancellation = CancellationException("cancelled")
        try {
            readRequiredBackupSource<Unit>("chat session list") { throw cancellation }
            fail("cancellation swallowed")
        } catch (e: CancellationException) { assertSame(cancellation, e) }
    }

    @Test fun skillScriptParentConflictFailsWithPathAndLeavesExistingFiles() {
        val dir = Files.createTempDirectory("skill-conflict").toFile()
        try {
            File(dir, "scripts").writeText("existing ordinary file")
            File(dir, "old.txt").writeText("keep until complete extraction")
            val error = assertThrows(IOException::class.java) {
                writeSkillArchiveFile(dir, "scripts/run.sh", "echo test".toByteArray())
            }
            assertTrue(error.message!!.contains("scripts/run.sh"))
            assertEquals("existing ordinary file", File(dir, "scripts").readText())
            assertEquals("keep until complete extraction", File(dir, "old.txt").readText())
            File(dir, "scripts").delete()
            writeSkillArchiveFile(dir, "scripts/run.sh", "echo test".toByteArray())
            assertEquals("echo test", File(dir, "scripts/run.sh").readText())
            assertThrows(IOException::class.java) {
                writeSkillArchiveFile(dir, "../escape.txt", byteArrayOf(1))
            }
        } finally { dir.deleteRecursively() }
    }
}
