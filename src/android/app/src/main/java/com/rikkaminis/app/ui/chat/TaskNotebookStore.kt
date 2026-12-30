package com.rikkaminis.app.ui.chat

import android.content.Context
import com.rikkaminis.app.tools.AtomicFileWrite
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.WeakHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal enum class NotePhase { Investigate, Change, Verify, Deliver }

@Serializable
internal data class PhasePlan(
    val input: String = "",
    val output: String = "",
    val stop: String = "",
)

/** Only fields explicitly saved for reuse across chats belong in a template. */
@Serializable
internal data class TaskTemplate(
    val goal: String = "",
    val executor: String = "",
    val phases: Map<NotePhase, PhasePlan> = emptyMap(),
)

@Serializable
internal data class NoteTarget(val repository: String = "", val commit: String = "") {
    val specified: Boolean get() = repository.isNotBlank() && commit.isNotBlank()
}

@Serializable
internal data class PhaseResult(
    val evidence: String = "",
    val artifacts: String = "",
    val checkedOn: NoteTarget? = null,
)

@Serializable
internal data class TaskNote(
    val template: TaskTemplate = TaskTemplate(),
    val target: NoteTarget = NoteTarget(),
    val results: Map<NotePhase, PhaseResult> = emptyMap(),
    val next: String = "",
    val avoid: String = "",
) {
    fun withTemplate(value: TaskTemplate): TaskNote {
        val changed = template.goal != value.goal || template.executor != value.executor
        return copy(template = value, results = results.mapValues { (phase, result) ->
            if (changed || template.phases[phase] != value.phases[phase]) result.copy(checkedOn = null)
            else result
        })
    }

    fun withResult(phase: NotePhase, result: PhaseResult): TaskNote =
        copy(results = results + (phase to result.copy(checkedOn = null)))

    fun markChecked(phase: NotePhase): TaskNote {
        val result = results[phase] ?: return this
        if (!target.specified || result.evidence.isBlank()) return this
        return copy(results = results + (phase to result.copy(checkedOn = target)))
    }
}

/**
 * Session notes stay outside shared workspaces, device backups and the template library.
 * One IO lane orders edits and immediate reopens. Deletion also takes the write lock
 * so cleanup callers know the actual outcome before returning. An editor loses its
 * write lease on close, deletion or a second open for the same session.
 */
internal object TaskNotebookStore {
    private val io = Dispatchers.IO.limitedParallelism(1)
    private val writer = CoroutineScope(SupervisorJob() + io)
    private val owners = WeakHashMap<File, Any>()

    private fun dir(context: Context) = File(context.noBackupFilesDir, "task-notes")

    private fun file(dir: File, sessionId: String): File {
        require(sessionId.isNotBlank())
        return File(dir, UUID.nameUUIDFromBytes(sessionId.toByteArray()).toString() + ".json")
    }

    internal class Editor(
        private val file: File,
        val note: TaskNote,
        val templates: Map<String, TaskTemplate>,
    ) {
        val saveFailed = MutableStateFlow(false)
        private var savedTemplates = templates
        private var pending: Job? = null
        private val lease = Any()

        init {
            // Replacing a WeakHashMap value alone would keep the old, weak key.
            owners.remove(file)
            owners[file] = lease
        }

        fun save(note: TaskNote, templates: Map<String, TaskTemplate>) {
            // Coalesce queued keystrokes. The last edit outlives the sheet.
            pending?.cancel()
            pending = writer.launch {
                saveFailed.value = runCatching {
                    synchronized(owners) {
                        if (owners[file] !== lease) return@launch
                        AtomicFileWrite.write(file, Json.encodeToString(note))
                    }
                    if (templates != savedTemplates) {
                        val library = File(file.parentFile, LIBRARY)
                        val current = readLibrary(library)
                        val changed = templates.filter { (name, value) -> savedTemplates[name] != value }
                        val merged = (current - (savedTemplates.keys - templates.keys)) + changed
                        AtomicFileWrite.write(library, Json.encodeToString(merged))
                        savedTemplates = templates
                    }
                }.isFailure
            }
        }

        fun close() {
            writer.launch { synchronized(owners) { owners.remove(file, lease) } }
        }
    }

    private const val LIBRARY = "templates.json"

    private fun readLibrary(file: File): Map<String, TaskTemplate> =
        if (file.exists()) Json.decodeFromString(file.readText()) else emptyMap()

    suspend fun open(context: Context, sessionId: String) = withContext(io) {
        open(dir(context), sessionId)
    }

    internal suspend fun open(dir: File, sessionId: String) = withContext(io) {
        val file = file(dir, sessionId)
        val library = readLibrary(File(dir, LIBRARY))
        synchronized(owners) {
            val note = if (file.exists()) Json.decodeFromString<TaskNote>(file.readText()) else TaskNote()
            Editor(file, note, library)
        }
    }

    fun removeSession(context: Context, sessionId: String) = removeSession(dir(context), sessionId)

    internal fun removeSession(dir: File, sessionId: String) {
        if (sessionId.isBlank()) return
        synchronized(owners) {
            val file = file(dir, sessionId)
            owners.remove(file)
            if (file.exists() && !file.delete()) throw IOException("Could not delete the session note")
        }
    }
}
