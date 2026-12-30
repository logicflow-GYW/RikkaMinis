package com.rikkaminis.app.backup

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** UI and repository integration guards supplement the filesystem/network cases. */
class BackupReliabilityWiringTest {
    private fun source(path: String): String {
        var root: File? = File(System.getProperty("user.dir"))
        while (root != null) {
            val file = File(root, "src/android/app/src/main/java/com/rikkaminis/app/$path")
            if (file.exists()) return file.readText()
            root = root.parentFile
        }
        error("Source missing: $path")
    }

    @Test fun everyRestoreValidatesBeforeSnapshotAndValidationFailureReturns() {
        val screen = source("ui/settings/BackupSettingsScreen.kt")
        val region = screen.substringAfter("snapshotBeforeRestore@{").substringBefore("var restoredOk")
        assertTrue(region.indexOf("ConfigBackup.validatePayload(json)") in 0 until region.indexOf("ConfigBackup.writeSnapshotStreaming("))
        val validation = region.substringBefore("ConfigBackup.writeSnapshotStreaming(")
        assertTrue(validation.contains("return@snapshotBeforeRestore"))
        assertTrue(validation.contains("backupTaskOwner.release(token)"))
    }

    @Test fun fetchedOldCopyHasAnExactRestoreTargetAndAllRetainedRowsAreVisible() {
        val screen = source("ui/settings/BackupSettingsScreen.kt")
        assertTrue(screen.contains("autoBackupFiles.forEach { file ->"))
        assertFalse(screen.contains("autoBackupFiles.take("))
        val fetch = screen.substringAfter("onFetch = { entry ->").substringBefore("onDelete =")
        assertTrue(fetch.contains("autoBackupsExpanded = true"))
        assertTrue(fetch.contains("snapshotRestoreTarget = local"))
        assertTrue(screen.contains("snapshotRestoreTarget = file"))
    }

    @Test fun onlyTheRestoreSafetySnapshotMayPreserveAnUnreadableTaskSource() {
        val screen = source("ui/settings/BackupSettingsScreen.kt")
        val snapshot = screen.substringAfter("snapshotBeforeRestore@{").substringBefore("var restoredOk")
        assertTrue(snapshot.indexOf("ScheduledTasksStore.exportRestoreSnapshotDocument(context)") in
            0 until snapshot.indexOf("ConfigBackup.writeSnapshotStreaming("))
        assertTrue(snapshot.contains("scheduledTasks = taskSnapshot.document"))
        assertTrue(snapshot.contains("backup_snapshot_unreadable_tasks_preserved"))
        assertFalse(snapshot.contains("scheduledTasks = ScheduledTasksStore.exportDocument(context)"))
        val ordinaryExports = screen.substringAfter("var restoredOk")
        assertTrue(ordinaryExports.contains("scheduledTasks = ScheduledTasksStore.exportDocument(context)"))
    }

    @Test fun failedSkillFilesReachImportReportBeforeSuccessCountOrStaleCleanup() {
        val repo = source("data/repository/SkillRepository.kt")
            .substringAfter("fun importFromArchive(").substringBefore("private data class ZipEntryData")
        assertTrue(repo.contains("writeSkillArchiveFile(skillDir, relativePath, entry.data)"))
        val failure = repo.indexOf("throw java.io.IOException(\"skill files were not restored:")
        assertTrue(failure >= 0 && failure < repo.indexOf("deleteStaleSiblingFiles(skillDir"))
        val backup = source("backup/ConfigBackup.kt")
        val stage = backup.substringAfter("// -- Stage 5:").substringBefore("// -- Stage 6:")
        assertTrue(stage.contains("catch (t: Throwable)"))
        assertTrue(stage.contains("skipped.add(\"skill"))
        assertTrue(stage.indexOf("skillRepo.importFromArchive(") < stage.indexOf("skillsImported++"))
    }

    @Test fun chatSessionQueryUsesRequiredSourceAndCleanupWarningReachesUi() {
        val backup = source("backup/ConfigBackup.kt")
        assertTrue(backup.contains("readRequiredBackupSource(\"chat session list\")"))
        assertFalse(backup.contains("sessionsUpdatedSince(cutoff)\n            }.getOrDefault(emptyList())"))
        val screen = source("ui/settings/BackupSettingsScreen.kt")
        assertTrue(screen.contains("if (outcome.remoteCleanupFailed) add(context.getString(R.string.backup_remote_cleanup_incomplete))"))
    }
}
