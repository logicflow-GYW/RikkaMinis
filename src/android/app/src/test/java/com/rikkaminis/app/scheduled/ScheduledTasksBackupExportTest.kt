package com.rikkaminis.app.scheduled

import android.content.ContextWrapper
import com.rikkaminis.app.backup.ConfigBackup
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ScheduledTasksBackupExportTest {
    private val goodTasks = """{"version":1,"globalEnabled":false,"tasks":[{"id":"restored","title":"known-good","prompt":"p","window":{"start":"07:00","end":"23:00"}}]}"""

    private fun context(dir: File) = object : ContextWrapper(null) {
        override fun getFilesDir(): File = dir
    }

    private fun recoveryBytes(document: JSONObject): ByteArray {
        assertFalse("raw recovery material must never pretend to be an empty task set", document.has("tasks"))
        val recovery = document.getJSONObject(ScheduledTasksStore.UNREADABLE_SOURCE_SNAPSHOT_KEY)
        assertEquals("minis-config/scheduled-tasks.json", recovery.getString("sourcePath"))
        assertEquals("base64", recovery.getString("encoding"))
        return Base64.getDecoder().decode(recovery.getString("bytes"))
    }

    @Test fun missingAndValidEmptySourcesExportButUnreadableAndFutureSourcesFail() = runBlocking {
        val dir = Files.createTempDirectory("tasks-backup").toFile()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = dir
        }
        val source = ScheduledTasksStore.fileFor(context)
        try {
            val absent = ScheduledTasksStore.exportDocument(context)
            assertEquals(0, absent.getJSONArray("tasks").length())
            assertFalse(source.exists())
            source.parentFile!!.mkdirs()
            for (raw in listOf("", "  ", """{"version":1,"globalEnabled":false,"tasks":[]}""")) {
                source.writeText(raw)
                val exported = ScheduledTasksStore.exportDocument(context)
                assertEquals(0, exported.getJSONArray("tasks").length())
                assertEquals(raw, source.readText())
            }
            for (raw in listOf("not json", """{"version":2,"tasks":[{"id":"future"}]}""")) {
                source.writeText(raw)
                try {
                    ScheduledTasksStore.exportDocument(context)
                    fail("unreadable source exported as empty tasks")
                } catch (e: IllegalStateException) {
                    assertTrue(e.message!!.contains("scheduled-tasks.json"))
                }
                assertEquals(raw, source.readText())
            }
            source.delete()
            source.mkdir() // Deterministic read failure even when tests run as root.
            try {
                ScheduledTasksStore.exportDocument(context)
                fail("read failure exported as empty tasks")
            } catch (_: IllegalStateException) { }
            assertTrue(source.isDirectory)
        } finally { dir.deleteRecursively() }
    }

    @Test fun readableRestoreSnapshotsKeepTheNormalTaskDocument() = runBlocking {
        val dir = Files.createTempDirectory("tasks-readable-snapshot").toFile()
        val context = context(dir)
        val source = ScheduledTasksStore.fileFor(context)
        try {
            val missing = ScheduledTasksStore.exportRestoreSnapshotDocument(context)
            assertFalse(missing.preservesUnreadableSource)
            assertEquals(0, missing.document.getJSONArray("tasks").length())
            source.parentFile!!.mkdirs()
            source.writeText(goodTasks)
            val snapshot = ScheduledTasksStore.exportRestoreSnapshotDocument(context)
            assertFalse(snapshot.preservesUnreadableSource)
            assertFalse(snapshot.document.has(ScheduledTasksStore.UNREADABLE_SOURCE_SNAPSHOT_KEY))
            assertEquals("restored", snapshot.document.getJSONArray("tasks").getJSONObject(0).getString("id"))
            assertEquals(goodTasks, source.readText())
        } finally { dir.deleteRecursively() }
    }

    @Test fun corruptAndFutureSourcesArePreservedInTheSameSnapshotBeforeGoodTasksCanRepairThem() = runBlocking {
        val dir = Files.createTempDirectory("tasks-repair-snapshot").toFile()
        val context = context(dir)
        val source = ScheduledTasksStore.fileFor(context)
        try {
            source.parentFile!!.mkdirs()
            val badSources = listOf(
                byteArrayOf(0x00, 0xff.toByte(), 0xc3.toByte(), 0x28, 0x0a),
                """{"version":2,"tasks":[{"id":"future","unknown":"keep me"}]}""".toByteArray(),
            )
            for (original in badSources) {
                source.writeBytes(original)
                try {
                    ScheduledTasksStore.exportDocument(context)
                    fail("ordinary backup must still reject an unreadable source")
                } catch (_: IllegalStateException) { }
                val taskSnapshot = ScheduledTasksStore.exportRestoreSnapshotDocument(context)
                assertTrue(taskSnapshot.preservesUnreadableSource)
                assertArrayEquals(original, recoveryBytes(taskSnapshot.document))
                assertArrayEquals(original, source.readBytes())
                val snapshot = ConfigBackup.writeSnapshotStreaming(File(dir, "snapshots")) { writer ->
                    writer.write(JSONObject().put("format", "openminis.config.backup")
                        .put("version", 1).put("scheduledTasks", taskSnapshot.document).toString())
                }
                val outcome = ScheduledTasksStore.importDocument(context, JSONObject(goodTasks))
                assertTrue("a saved safety snapshot must allow a good nonempty backup to repair the source", outcome.applied)
                assertEquals("restored", ScheduledTasksStore.exportDocument(context)
                    .getJSONArray("tasks").getJSONObject(0).getString("id"))
                assertArrayEquals(original, recoveryBytes(JSONObject(snapshot.readText()).getJSONObject("scheduledTasks")))
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun sourceReadFailureLeavesRollbackPointsUntouchedAndCannotReachImport() = runBlocking {
        val dir = Files.createTempDirectory("tasks-source-read-failure").toFile()
        val context = context(dir)
        val source = ScheduledTasksStore.fileFor(context)
        val snapshots = File(dir, "snapshots")
        try {
            val rollback = ConfigBackup.writeSnapshot(snapshots, "known old rollback")
            val before = snapshots.listFiles()!!.associate { it.name to it.readText() }
            source.mkdirs() // Deterministic unreadable source even when tests run as root.
            var imported = false
            try {
                val taskSnapshot = ScheduledTasksStore.exportRestoreSnapshotDocument(context)
                ConfigBackup.writeSnapshotStreaming(snapshots) { it.write(taskSnapshot.document.toString()) }
                imported = ScheduledTasksStore.importDocument(context, JSONObject(goodTasks)).applied
                fail("source bytes could not be preserved")
            } catch (_: IOException) { }
            assertFalse(imported)
            assertTrue(source.isDirectory)
            assertEquals(before, snapshots.listFiles()!!.associate { it.name to it.readText() })
            assertEquals(listOf(rollback), ConfigBackup.listSnapshots(snapshots))
        } finally { dir.deleteRecursively() }
    }

    @Test fun failedSnapshotWriteKeepsTheOriginalSourceAndExistingRollback() = runBlocking {
        val dir = Files.createTempDirectory("tasks-snapshot-write-failure").toFile()
        val context = context(dir)
        val source = ScheduledTasksStore.fileFor(context)
        val snapshots = File(dir, "snapshots")
        try {
            source.parentFile!!.mkdirs()
            val original = "corrupt but salvageable task source".toByteArray()
            source.writeBytes(original)
            val rollback = ConfigBackup.writeSnapshot(snapshots, "known old rollback")
            val before = snapshots.listFiles()!!.associate { it.name to it.readText() }
            var imported = false
            try {
                val taskSnapshot = ScheduledTasksStore.exportRestoreSnapshotDocument(context)
                ConfigBackup.writeSnapshotStreaming(snapshots) {
                    it.write(taskSnapshot.document.toString())
                    throw IOException("injected full disk")
                }
                imported = ScheduledTasksStore.importDocument(context, JSONObject(goodTasks)).applied
                fail("snapshot write failure must abort the restore")
            } catch (_: IOException) { }
            assertFalse(imported)
            assertArrayEquals(original, source.readBytes())
            assertEquals(before, snapshots.listFiles()!!.associate { it.name to it.readText() })
            assertEquals(listOf(rollback), ConfigBackup.listSnapshots(snapshots))
        } finally { dir.deleteRecursively() }
    }

    @Test fun rawRecoveryEnvelopeCannotBeImportedAsEmptyOrFabricatedTasks() = runBlocking {
        val dir = Files.createTempDirectory("tasks-raw-envelope").toFile()
        val context = context(dir)
        val source = ScheduledTasksStore.fileFor(context)
        try {
            source.parentFile!!.mkdirs()
            source.writeText("unreadable original")
            val envelope = ScheduledTasksStore.exportRestoreSnapshotDocument(context).document
            source.writeText(goodTasks)
            for (payload in listOf(envelope, JSONObject(envelope.toString())
                .put("tasks", JSONObject(goodTasks).getJSONArray("tasks")))) {
                val outcome = ScheduledTasksStore.importDocument(context, payload)
                assertFalse(outcome.applied)
                assertTrue(outcome.notice!!.contains("manual recovery"))
                assertEquals(goodTasks, source.readText())
            }
        } finally { dir.deleteRecursively() }
    }
}
