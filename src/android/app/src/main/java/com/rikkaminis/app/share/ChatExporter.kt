package com.rikkaminis.app.share

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.rikkaminis.app.data.AnthropicReplayPublicProjection
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.provider.openai.stripOrphanThinkClosers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Streaming chat export — T-export-optimize (b443b54d).
 *
 * Previously [SessionListScreen.exportSession] loaded every [MessageEntity]
 * for a session at once, built the full JSON / TXT payload as a single
 * [String] in memory, and handed that to [Intent.EXTRA_TEXT]. Hundreds of
 * messages caused jank, ghosting and OOM crashes.
 *
 * This exporter:
 *   - paginates the session via [ChatRepository.loadMessagePageRaw] in
 *     batches of [BATCH_SIZE], releasing each batch after it's written;
 *   - streams the serialized output into `cacheDir/export-staging/<uuid>/`
 *     using a [BufferedWriter] so peak memory stays bounded;
 *   - wraps the staged transcript + a `session.json` metadata sidecar in
 *     a single [ZipOutputStream]-built archive;
 *   - creates a fresh `.zip` in `cacheDir/shared/` (already declared in
 *     `file_provider_paths.xml`), where it can be handed out via
 *     [FileProvider];
 *   - cleans the staging directory on success and failure.
 *
 * Runs on [Dispatchers.IO]; [progress] is a [StateFlow] so a future UI
 * (progress overlay) can subscribe without re-architecting the call site.
 */
object ChatExporter {

    private const val BATCH_SIZE = 50
    private const val LOG_CATEGORY = "ChatExporter"

    sealed interface Progress {
        data object Idle : Progress
        data class Running(val done: Int, val total: Int) : Progress
        data class Done(val zipUri: Uri, val summary: Summary) : Progress
        data class Failed(val throwable: Throwable) : Progress
    }

    /**
     * Lightweight summary of a finished export. Populated as we stream so
     * the multi-select / "ready to share" UI can render a key-value preview
     * without re-reading the payload.
     */
    data class Summary(
        val format: String,              // "json" | "text"
        val messageCount: Int,
        val firstCreatedAt: Long?,       // ms, or null if empty
        val lastCreatedAt: Long?,
        val imageAttachments: Int,
        val videoAttachments: Int,
        val estimatedBytes: Long,
    )

    private val _progress = MutableStateFlow<Progress>(Progress.Idle)
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    /**
     * Stream-export [session] in [format] (`"json"` | `"text"`) and return
     * a content [Uri] pointing at the zipped archive, suitable for
     * [Intent.ACTION_SEND]. Throws on failure; caller's coroutine scope
     * decides how to surface it. [Progress] is published to [progress] as
     * batches are written.
     */
    suspend fun exportToZip(
        context: Context,
        session: ChatSessionEntity,
        repository: ChatRepository,
        format: String,
    ): Pair<Uri, Summary> = withContext(Dispatchers.IO) {
        val isJson = format == "json"
        val ext = if (isJson) "json" else "txt"
        val stagingRoot = File(context.cacheDir, "export-staging")
        val workDir = File(stagingRoot, UUID.randomUUID().toString())
        if (!workDir.mkdirs() && !workDir.isDirectory) {
            throw IllegalStateException("export-staging mkdir failed: ${workDir.absolutePath}")
        }

        try {
            val transcriptFile = File(workDir, "messages.$ext")
            val summary = streamTranscript(repository, session, isJson, transcriptFile)

            val metaFile = File(workDir, "session.json")
            writeSessionMeta(metaFile, session, summary)

            // Build zip under shared/ so FileProvider can hand it out.
            val sharedDir = File(context.cacheDir, "shared").apply { mkdirs() }
            // [da1024-G] Nothing else ever deletes cacheDir/shared/: the zip
            // carries a full transcript, so prune entries older than the same
            // 24h TTL cache/share/ uses before staging the new one.
            com.rikkaminis.app.ui.components.pruneShareDir(sharedDir)
            withNewExportZip(sharedDir, session) { zipFile ->
                ZipOutputStream(FileOutputStream(zipFile).buffered()).use { zos ->
                    zipFileEntry(zos, "messages.$ext", transcriptFile)
                    zipFileEntry(zos, "session.json", metaFile)
                }

                ensureActive()
                val authority = "${context.packageName}.fileprovider"
                val uri = FileProvider.getUriForFile(context, authority, zipFile)
                _progress.value = Progress.Done(uri, summary)
                AppLogger.info(LOG_CATEGORY, "exportToZip ok: ${zipFile.absolutePath} (${zipFile.length()} bytes, ${summary.messageCount} msgs)")
                uri to summary
            }
        } catch (t: Throwable) {
            _progress.value = Progress.Failed(t)
            AppLogger.error(LOG_CATEGORY, "exportToZip failed: ${t.message}")
            throw t
        } finally {
            // Always clean staging — the zip itself lives under shared/.
            runCatching { workDir.deleteRecursively() }
        }
    }

    // FileProvider grants access by path, not by inode. Reserve a unique path
    // atomically: a receiver may open an earlier URI after another export.
    internal fun <T> withNewExportZip(
        sharedDir: File,
        session: ChatSessionEntity,
        writeAndPublish: (File) -> T,
    ): T {
        val unsafe = Regex("[^A-Za-z0-9_-]+")
        val safeTitle = session.title.orEmpty().replace(unsafe, "_").take(64).ifEmpty { "conversation" }
        val shortId = session.id.take(8).replace(unsafe, "_")
        val zipFile = File.createTempFile("$safeTitle-$shortId-", ".zip", sharedDir)
        return try {
            writeAndPublish(zipFile)
        } catch (t: Throwable) {
            // Includes a failed URI hand-off after the stream has closed.
            runCatching { zipFile.delete() }
            throw t
        }
    }

    private suspend fun streamTranscript(
        repository: ChatRepository,
        session: ChatSessionEntity,
        isJson: Boolean,
        out: File,
    ): Summary {
        val total = repository.messageCount(session.id)
        var done = 0
        var first: Long? = null
        var last: Long? = null
        var images = 0
        var videos = 0
        var bytes = 0L

        _progress.value = Progress.Running(0, total)

        BufferedWriter(OutputStreamWriter(FileOutputStream(out), Charsets.UTF_8)).use { writer ->
            if (isJson) {
                // Stream a hand-rolled JSON array — `[ {…}, {…}, … ]` —
                // so we never materialize the whole list at once.
                writer.write("[")
                var firstEntry = true
                forEachBatch(repository, session.id, total) { batch ->
                    for (msg in batch) {
                        if (!firstEntry) writer.write(",")
                        firstEntry = false
                        val obj = JSONObject().apply {
                            put("id", msg.id)
                            put("role", msg.role)
                            // content is a nested raw parts string, not public text.
                            put("content", AnthropicReplayPublicProjection.partsJson(msg.partsJson))
                            put("created_at", msg.createdAt)
                        }
                        val rendered = obj.toString()
                        writer.write(rendered)
                        bytes += rendered.length.toLong()
                        if (first == null) first = msg.createdAt
                        last = msg.createdAt
                        val (img, vid) = countAttachments(msg.partsJson)
                        images += img
                        videos += vid
                        done += 1
                    }
                    writer.flush()
                    _progress.value = Progress.Running(done, total)
                }
                writer.write("]")
            } else {
                writer.write(session.title ?: "Conversation")
                writer.write("\n\n")
                forEachBatch(repository, session.id, total) { batch ->
                    for (msg in batch) {
                        val role = if (msg.role == "user") "You" else "Assistant"
                        val text = extractPlainText(msg.partsJson, msg.role)
                        writer.write(role)
                        writer.write(": ")
                        writer.write(text)
                        writer.write("\n\n")
                        bytes += text.length.toLong() + role.length + 4
                        if (first == null) first = msg.createdAt
                        last = msg.createdAt
                        val (img, vid) = countAttachments(msg.partsJson)
                        images += img
                        videos += vid
                        done += 1
                    }
                    writer.flush()
                    _progress.value = Progress.Running(done, total)
                }
            }
        }

        return Summary(
            format = if (isJson) "json" else "text",
            messageCount = done,
            firstCreatedAt = first,
            lastCreatedAt = last,
            imageAttachments = images,
            videoAttachments = videos,
            estimatedBytes = bytes,
        )
    }

    private suspend inline fun forEachBatch(
        repository: ChatRepository,
        sessionId: String,
        total: Int,
        block: (List<MessageEntity>) -> Unit,
    ) {
        if (total <= 0) return
        var offset = 0
        while (offset < total) {
            val batch = repository.loadMessagePageRaw(sessionId, offset, BATCH_SIZE)
            if (batch.isEmpty()) break
            block(batch)
            offset += batch.size
            if (batch.size < BATCH_SIZE) break
        }
    }

    private fun writeSessionMeta(file: File, session: ChatSessionEntity, summary: Summary) {
        val meta = JSONObject().apply {
            put("id", session.id)
            put("title", session.title ?: "")
            put("model_id", session.modelId)
            put("created_at", session.createdAt)
            put("message_count", summary.messageCount)
            summary.firstCreatedAt?.let { put("first_created_at", it) }
            summary.lastCreatedAt?.let { put("last_created_at", it) }
            put("image_attachments", summary.imageAttachments)
            put("video_attachments", summary.videoAttachments)
            put("format", summary.format)
        }
        file.writeText(meta.toString(2), Charsets.UTF_8)
    }

    private fun zipFileEntry(zos: ZipOutputStream, name: String, file: File) {
        zos.putNextEntry(ZipEntry(name))
        FileInputStream(file).use { it.copyTo(zos, bufferSize = 16 * 1024) }
        zos.closeEntry()
    }

    private fun extractPlainText(partsJson: String, role: String): String {
        val projection = AnthropicReplayPublicProjection.project(partsJson)
        return try {
            val arr = projection.parts ?: return projection.partsJson
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("type") == "text") {
                    // [T-android-retry-attachment-loss] Strip the persisted
                    // <user-attached-files> XML inventory from the human-readable
                    // text export — it's model-facing metadata, not chat content.
                    // (The JSON export above keeps the full public parts_json.)
                    var value = obj.optString("value")
                    val start = value.indexOf("<user-attached-files>")
                    if (start >= 0) {
                        val endTag = "</user-attached-files>"
                        val end = value.indexOf(endTag, start)
                        value = if (end >= 0) {
                            value.substring(0, start) + value.substring(end + endTag.length)
                        } else {
                            value.substring(0, start)
                        }.trim()
                    }
                    // [fix-think-closer-third-face] Same orphan-closer rule as the
                    // UI transcript / send history / drawer faces
                    // (stripOrphanThinkClosersForRole): assistant rows only — a
                    // user row carries tool output where a `</thinking>` inside
                    // command stdout is evidence, not an artifact.
                    if (role == "assistant") value = stripOrphanThinkClosers(value)
                    if (value.isNotEmpty()) {
                        if (sb.isNotEmpty()) sb.append('\n')
                        sb.append(value)
                    }
                }
            }
            sb.toString()
        } catch (_: Exception) {
            projection.partsJson
        }
    }

    /**
     * Best-effort `(images, videos)` count by walking parts_json.
     *
     * The counting itself lives in [countPartsAttachments] — Android-free, so
     * a plain JVM test can pin the classification.
     */
    private fun countAttachments(partsJson: String): Pair<Int, Int> = try {
        AnthropicReplayPublicProjection.project(partsJson).parts?.let(::countPartsAttachments) ?: (0 to 0)
    } catch (_: Throwable) {
        0 to 0
    }
}
