package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.DurableQueuedInputEntity
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.UUID

/** One persistence operation, under contextQueuePersistenceMutex. Never sweep a directory:
 * a candidate must be our own new copy or the exact file recorded for a removed input. */
internal class PendingQueueAttachments(private val filesDir: File, private val sessionId: String) {
    private val relative = "minis-sessions/$sessionId/attachments/pending"
    private val directory = File(filesDir, relative)
    private val created = mutableSetOf<File>()

    private fun safeDirectory() = sessionId.isNotBlank() && sessionId != "." && sessionId != ".." &&
        '/' !in sessionId && '\\' !in sessionId && directory.canonicalFile == File(filesDir.canonicalFile, relative)

    private fun destination(promptId: String, attachmentId: String) =
        File(directory, UUID.nameUUIDFromBytes((promptId + attachmentId).toByteArray()).toString())

    fun stage(promptId: String, attachmentId: String, name: String, open: () -> InputStream?): File {
        check(safeDirectory() && (directory.isDirectory || directory.mkdirs()))
        val target = destination(promptId, attachmentId)
        if (Files.isRegularFile(target.toPath(), NOFOLLOW_LINKS)) return target
        val temporary = File.createTempFile(target.name, ".tmp", directory)
        try {
            open()?.use { input ->
                temporary.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 8 * 1024)
                    output.fd.sync()
                }
            } ?: error("Cannot save attachment $name")
            check(temporary.renameTo(target)) { "Cannot commit attachment $name" }
            created += target
            return target
        } finally {
            runCatching { temporary.delete() }
        }
    }

    /** Missing/unreadable metadata only disables reclamation. The Room operation still runs,
     * and if it fails or is cancelled, no staged file is unlinked. */
    suspend fun remove(
        ids: List<String>,
        rows: suspend () -> Collection<DurableQueuedInputEntity>,
        deleteRows: suspend () -> Unit,
        livePaths: () -> Sequence<String>,
    ) {
        val snapshot = try {
            if (directory.isDirectory) rows() else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        deleteRows()
        if (snapshot != null) runCatching { recycle(snapshot, ids.toSet(), livePaths()) }
    }

    /** A thrown save may have committed before cancellation: consult Room again, not the
     * pre-save snapshot. Never roll back a file that predated this operation. */
    suspend fun rollback(rows: suspend () -> Collection<DurableQueuedInputEntity>, livePaths: () -> Sequence<String>) {
        if (created.isNotEmpty()) runCatching { recycle(rows(), emptySet(), livePaths()) }
    }

    private fun recycle(rows: Collection<DurableQueuedInputEntity>, removed: Set<String>, live: Sequence<String>) {
        if (!safeDirectory()) return
        val candidates = if (removed.isEmpty()) created else mutableSetOf<File>()
        val protected = mutableSetOf<File>()
        for (row in rows) {
            check(row.sessionId == sessionId)
            val items = JSONObject(row.payloadJson).getJSONArray("attachments")
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                val file = File(URI(item.getString("uri")))
                if (row.id !in removed) protected += file.canonicalFile
                else if (file == destination(row.id, item.getString("id"))) candidates += file
            }
        }
        if (candidates.isEmpty()) return
        live.forEach { protected += File(it).canonicalFile }
        candidates.forEach { file ->
            if (Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.canonicalFile !in protected) file.delete()
        }
    }
}
