package com.rikkaminis.app.scheduled

import android.content.Context
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.tools.AtomicFileWrite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64

/**
 * [feat/scheduled-tasks-l0] Persistent store for scheduled tasks.
 *
 * Location: `filesDir/minis-config/scheduled-tasks.json` — the app's existing
 * config directory (same convention as MountedFoldersStore), intentionally
 * OUTSIDE minis-global/ so agents and the DocumentsProvider cannot see or
 * write it. Rides the user-config backup via ConfigBackup's
 * "scheduledTasks" section.
 *
 * All reads and read-modify-writes funnel through one Mutex, so the foreground
 * check pass, the UI editor and the run-settlement path can never interleave
 * a lost update. Writes are atomic (temp + rename).
 */
object ScheduledTasksStore {

    private const val DIR_NAME = "minis-config"
    private const val FILE_NAME = "scheduled-tasks.json"
    private const val TAG = "scheduled-run"

    /**
     * [R5-B2 C-02②] Suffix of the verbatim copy [preserveUnreadableLocked]
     * keeps when a whole-document restore is about to replace bytes we could
     * not read. Deliberately NOT a `.json` name: nothing may pick the copy up
     * as a tasks document, and nothing globs this directory.
     */
    private const val UNREADABLE_COPY_SUFFIX = ".unreadable"

    /** How many unreadable copies to keep (newest first, older ones pruned). */
    private const val UNREADABLE_COPY_KEEP = 3

    /**
     * [R5-B2 C-02③] Marker for a `version` value that is present but not a
     * positive integer (`0`, a negative number, a string). Never a real
     * version: real versions count up from 1.
     */
    internal const val INVALID_DECLARED_VERSION = -1

    private val lock = Mutex()

    // Process-local owner epochs; never encoded in scheduled-tasks.json.
    private val admissionGenerations = mutableMapOf<String, Long>()
    private var globalAdmissionGeneration = 0L
    private var documentAdmissionGeneration = 0L

    private fun admissionSnapshotLocked(file: ScheduledTasksFile) = ScheduledTaskAdmissionSnapshot(
        file = file,
        generations = file.tasks.associate { it.id to (admissionGenerations[it.id] ?: 0L) },
        globalGeneration = globalAdmissionGeneration,
        documentGeneration = documentAdmissionGeneration,
    )

    private fun removalWatermarkLocked() = ScheduledTaskRemovalWatermark(
        generations = admissionGenerations.toMap(),
        globalGeneration = globalAdmissionGeneration,
        documentGeneration = documentAdmissionGeneration,
    )

    suspend fun admissionSnapshot(context: Context): ScheduledTaskAdmissionSnapshot = withContext(Dispatchers.IO) {
        lock.withLock { admissionSnapshotLocked(loadLocked(context)) }
    }

    private fun admissionMatchesLocked(run: ScheduledRunRef): Boolean =
        ScheduledTaskGenerationPolicy.admits(
            run,
            admissionGenerations[run.taskId] ?: 0L,
            globalAdmissionGeneration,
            documentAdmissionGeneration,
        )

    private fun documentMatchesLocked(run: ScheduledRunRef): Boolean =
        run.documentGeneration == documentAdmissionGeneration

    private fun sameAdmissionSpec(a: ScheduledTask?, b: ScheduledTask?): Boolean =
        a?.let { listOf(it.title, it.prompt, it.windowStart, it.windowEnd, it.enabled,
            it.maxTurns, it.deadlineSec, it.maxEstimatedTokens, it.suspendedByFuse) } ==
            b?.let { listOf(it.title, it.prompt, it.windowStart, it.windowEnd, it.enabled,
                it.maxTurns, it.deadlineSec, it.maxEstimatedTokens, it.suspendedByFuse) }

    /** Called under the store mutex; epochs advance only after writeLocked returns true. */
    private fun writeTransitionLocked(
        context: Context,
        old: ScheduledTasksFile,
        next: ScheduledTasksFile,
        restore: Boolean = false,
    ): Boolean {
        if (!writeLocked(context, next)) return false
        if (restore) documentAdmissionGeneration++
        if (restore || old.globalEnabled != next.globalEnabled) globalAdmissionGeneration++
        val before = old.tasks.associateBy { it.id }
        val after = next.tasks.associateBy { it.id }
        for (id in before.keys + after.keys) {
            if (!sameAdmissionSpec(before[id], after[id])) {
                admissionGenerations[id] = (admissionGenerations[id] ?: 0L) + 1L
            }
        }
        return true
    }

    /**
     * [FIX-R3-E F-07] `scheduled-tasks.json` exists but cannot be turned into a
     * document — unparseable bytes, or a `version` this build does not read.
     *
     * Read failures used to be folded into `ScheduledTasksFile()` (the same
     * value as "this device really has no tasks"), and the NEXT mutation then
     * persisted that empty document over the user's tasks: one tap on the
     * global switch erased every automation. Same failure shape
     * [MountedFoldersStore.diskUnreadable] was fixed for (E2-F12).
     *
     * Contract: while this is set, every read-modify-write path REFUSES to
     * write (returns the pre-write document) and says so in the log. The file
     * is deliberately NOT moved aside: `AtomicFileWrite` is what a repair
     * path would use, and a spurious quarantine of a file we merely failed to
     * read once would be its own data loss. A whole-document restore
     * ([importDocument]) is exempt — it replaces the file with bytes we do
     * have, which is exactly the recovery path a corrupt local file needs.
     */
    @Volatile
    private var unreadable = false

    private val _revision = MutableStateFlow(0L)

    /**
     * [deep-audit-1046 S-11] Bumped exactly once per SUCCESSFUL atomic write.
     *
     * Every read in this store is a one-shot `load`, so a screen that rendered
     * once rendered that document forever: the list kept showing a task as
     * "never ran" after a background run settled, and never showed the fuse
     * trip (the Resume button only appeared after leaving and re-entering the
     * screen). Screens now key their reloads on this value.
     *
     * It is a change TICKER, not a document version: the value means nothing
     * beyond "different from before". The bump lives in [writeLocked] — the one
     * funnel every write already goes through — so a future write helper cannot
     * forget it (the alternative, one bump per write method, silently misses
     * the seventh one).
     */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun fileFor(context: Context): File = File(File(context.filesDir, DIR_NAME), FILE_NAME)

    /** Export requires a readable source. Failure must never become an empty task set. */
    suspend fun exportDocument(context: Context): JSONObject = lock.withLock {
        val doc = loadLocked(context)
        check(!unreadable) {
            "Cannot back up scheduled tasks because scheduled-tasks.json is unreadable or uses an unsupported version"
        }
        JSONObject(ScheduledTasksCodec.encode(doc))
    }

    internal const val UNREADABLE_SOURCE_SNAPSHOT_KEY = "unreadableSourceRecovery"
    private const val MAX_SNAPSHOT_SOURCE_BYTES = 32 * 1024 * 1024

    data class RestoreSnapshotDocument(val document: JSONObject, val preservesUnreadableSource: Boolean)

    /**
     * Only the pre-restore safety snapshot may carry an unreadable source.
     * Keep its exact bytes INSIDE that atomic snapshot, rather than an empty
     * task set or a sidecar which can be pruned independently. A read failure
     * aborts the snapshot and therefore the restore. The envelope is recovery
     * material for manual extraction, never an importable task document.
     */
    suspend fun exportRestoreSnapshotDocument(context: Context): RestoreSnapshotDocument = lock.withLock {
        val doc = loadLocked(context)
        if (!unreadable) {
            return@withLock RestoreSnapshotDocument(JSONObject(ScheduledTasksCodec.encode(doc)), false)
        }
        val source = fileFor(context)
        val bytes = source.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size().toLong() + read > MAX_SNAPSHOT_SOURCE_BYTES) {
                    throw IOException("Unreadable scheduled-tasks.json is too large to preserve in the safety snapshot")
                }
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
        val recovery = JSONObject()
            .put("sourcePath", "$DIR_NAME/$FILE_NAME")
            .put("encoding", "base64")
            .put("bytes", Base64.getEncoder().encodeToString(bytes))
        RestoreSnapshotDocument(JSONObject().put(UNREADABLE_SOURCE_SNAPSHOT_KEY, recovery), true)
    }

    /**
     * Restore side of the backup section: parse through the same defensive
     * codec as the live file (malformed entries drop, never the whole file)
     * and write atomically. Runs inside the store mutex — the crash-recovery
     * marker never survives a restore (the restored device has no in-flight
     * run), matching the brief's process-local single-flight truth.
     *
     * [FIX-1028 / A-16 = B-5] Returns what actually happened instead of `Unit`:
     * the decision itself ([ScheduledTasksRestorePlan.decide]) may REFUSE to
     * write, because "the section parsed to zero tasks" is not the same thing
     * as "the backup says this device should have no tasks". Before this the
     * empty set landed on disk and the caller reported a successful restore.
     */
    suspend fun importDocument(
        context: Context,
        document: JSONObject,
    ): ScheduledTasksRestoreOutcome {
        val outcome = lock.withLock {
            val live = loadLocked(context)
            if (document.has(UNREADABLE_SOURCE_SNAPSHOT_KEY)) {
                return@withLock ScheduledTasksRestoreOutcome(
                    applied = false,
                    notice = "snapshot contains the unreadable original scheduled-tasks.json for manual recovery; " +
                        "extract its base64 recovery material manually; no scheduled task was restored",
                )
            }
            val rawEntries = document.optJSONArray("tasks")?.length() ?: 0
            // [WAVE-1118 D7 F-04] Read `version` through the SAME strict gate
            // as the live file ([declaredVersionOf]) instead of
            // `optInt("version", -1)`, which maps `1.5` -> 1 (and `true` -> 1)
            // and so let a document this build does not understand through the
            // version refusal in [ScheduledTasksRestorePlan.decide] — while the
            // very same bytes were later rejected as unreadable by [loadLocked].
            // Two contracts for one field meant "import accepts, then the file
            // is unreadable"; now there is one.
            val declaredVersion = declaredVersionOf(document)
            // A value that is not a positive whole number is not a version this
            // build reads: refuse it here, with a notice a human can act on,
            // instead of letting the plan print "format v-1".
            if (declaredVersion == INVALID_DECLARED_VERSION) {
                AppLogger.warning(TAG, "restore refused: backup section declares an unusable version")
                return@withLock ScheduledTasksRestoreOutcome(
                    applied = false,
                    notice = "backup section declares an unusable version value (a positive whole " +
                        "number is required); kept this device's ${live.tasks.size} task(s) as-is",
                )
            }
            val parsed = try {
                ScheduledTasksCodec.parse(document.toString())
            } catch (t: Throwable) {
                // Whole document unparseable: nothing is written (the parse
                // precedes the write), and the caller surfaces this line instead
                // of the old generic "restore failed" it could not explain.
                AppLogger.warning(TAG, "backup tasks.json unparseable: ${t.javaClass.simpleName}")
                return@withLock ScheduledTasksRestoreOutcome(
                    applied = false,
                    notice = "section could not be parsed (${t.javaClass.simpleName}); " +
                        "kept this device's ${live.tasks.size} task(s) as-is",
                )
            }
            val decision = ScheduledTasksRestorePlan.decide(
                declaredVersion = declaredVersion,
                supportedVersion = ScheduledTasksCodec.VERSION,
                rawEntries = rawEntries,
                parsedTasks = parsed.tasks.size,
                liveTasks = live.tasks.size,
            )
            // [FIX-R3-E F-07] While the local file is unreadable, `live` parsed
            // to empty, so the plan's empty-set guard sees `liveTasks == 0` and
            // would let an EMPTY backup section through — writing "no tasks"
            // over bytes we could not read. A non-empty restore stays allowed
            // (see the [unreadable] KDoc: replacing the file with bytes we do
            // have is the recovery path), an empty one does not.
            if (unreadable && parsed.tasks.isEmpty()) {
                AppLogger.warning(TAG, "restore refused: local file unreadable and backup section is empty")
                return@withLock ScheduledTasksRestoreOutcome(
                    applied = false,
                    notice = "this device's scheduled-tasks.json is unreadable and the backup carries no " +
                        "task; nothing was overwritten",
                )
            }
            if (decision.applied) {
                // [FIX-R3-E F-07] A restore that did not land must not report
                // "applied": ConfigBackup turns that flag into
                // `scheduledTasksImported = true` and the restore UI shows no
                // skip line, so a full disk used to report a clean restore of
                // tasks that are still the old ones.
                //
                // [R5-B2 C-02②] This is the one write allowed to run while
                // [unreadable] is set, replacing whatever we could not read (a newer build's document,
                // or corrupt bytes). The UI safety snapshot now also embeds
                // these raw bytes; keep the existing local copy for other
                // whole-document callers and as a second recovery layer.
                if (unreadable) preserveUnreadableLocked(context)
                if (writeTransitionLocked(context, live, parsed.copy(running = null), restore = true)) {
                    // The bytes on disk are now a document we just produced, so
                    // an earlier unreadable verdict no longer applies. (A
                    // whole-document restore is the one write path allowed to
                    // run while [unreadable] is set — see its KDoc.)
                    unreadable = false
                    ScheduledTasksRestoreOutcome(
                        applied = true,
                        notice = decision.notice,
                        removalWatermark = removalWatermarkLocked(),
                    )
                } else {
                    ScheduledTasksRestoreOutcome(
                        applied = false,
                        notice = "could not write this device's scheduled-tasks.json; " +
                            "kept the existing task(s) as-is",
                    )
                }
            } else {
                ScheduledTasksRestoreOutcome(applied = false, notice = decision.notice)
            }
        }
        // [FIX-1028 / A-16] A refused restore removed nothing, so the runner's
        // single-flight state must survive it (releasing the lock would drop a
        // legitimately running task's gate). Early return keeps the release
        // below a top-level statement of this function — the placement the
        // lock-order guard requires.
        if (!outcome.applied) return outcome
        // [da1016 B-7c] The restore replaces the whole task set and clears the
        // persisted marker; the in-process single-flight state must go with it,
        // or the lock keeps pointing at a run the restored document knows
        // nothing about. Called AFTER the store lock is released — the store's
        // mutex and the runner's checkMutex must never nest (LOCK ORDER note on
        // ScheduledTaskRunner.onTasksRemoved); guarded by
        // scripts/scan/scheduled_store_release_guard.py.
        ScheduledTaskRunner.onTasksRemoved(
            removedTaskIds = null,
            removalWatermark = outcome.removalWatermark ?: error("applied restore lacks committed watermark"),
        )
        return outcome
    }

    suspend fun load(context: Context): ScheduledTasksFile = withContext(Dispatchers.IO) {
        lock.withLock { loadLocked(context) }
    }

    /**
     * Result of one mutation: the document that is actually on disk, plus
     * whether this call's write landed.
     *
     * [RC-U14] `mutate` returns the PRE-write document when the write did not
     * land (disk full, or the [unreadable] guard — see
     * [ScheduledTaskStorePolicy.visibleAfterWrite]), which is enough for a
     * delete ("is my task still there?") but NOT for an upsert: an edit's
     * pre-write document still contains the task, so the editor's
     * `saved.tasks.any { it.id == id }` check answered "yes" and the screen
     * closed as if the change had been saved. The flag is the missing bit.
     */
    data class WriteOutcome(
        val file: ScheduledTasksFile,
        val persisted: Boolean,
        val removalWatermark: ScheduledTaskRemovalWatermark,
    )

    suspend fun mutate(
        context: Context,
        transform: (ScheduledTasksFile) -> ScheduledTasksFile,
    ): ScheduledTasksFile = mutateReporting(context, transform).file

    /** [RC-U14] Same write as [mutate], plus whether it actually landed. */
    suspend fun mutateReporting(
        context: Context,
        transform: (ScheduledTasksFile) -> ScheduledTasksFile,
    ): WriteOutcome = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = loadLocked(context)
            // [FIX-R3-E F-07] An unreadable file parsed to an EMPTY document;
            // transforming it and writing the result back would persist "no
            // tasks" as the truth. Refuse and hand back the pre-write
            // document — the same value every refused mutation returns, so a
            // caller that checks "is my change in there" (the editor's
            // `saved.tasks.any { it.id == id }`) sees the failure instead of a
            // phantom success.
            if (unreadable) {
                AppLogger.warning(TAG, "mutation refused: scheduled-tasks.json is unreadable")
                return@withLock WriteOutcome(current, persisted = false, removalWatermark = removalWatermarkLocked())
            }
            val next = transform(current)
            // Identity means the transform refused the change (e.g. an edit
            // whose target vanished with allowInsert = false): nothing was
            // written, and the caller must not report success.
            if (next === current) return@withLock WriteOutcome(next, persisted = false, removalWatermark = removalWatermarkLocked())
            val wrote = writeTransitionLocked(context, current, next)
            if (!wrote) {
                AppLogger.warning(TAG, "mutation not persisted; handing back the pre-write document")
            }
            // [FIX-R3-E F-07] A verified atomic write is the only thing that
            // may be reported back as the document; anything else hands back
            // what is actually on disk.
            WriteOutcome(
                file = ScheduledTaskStorePolicy.visibleAfterWrite(current, next, wrote),
                persisted = wrote,
                removalWatermark = removalWatermarkLocked(),
            )
        }
    }

    // ------------------------------------------------------------------
    // Named helpers — thin wrappers so call sites read as intent.
    // ------------------------------------------------------------------

    suspend fun setGlobalEnabled(context: Context, enabled: Boolean): ScheduledTasksFile =
        mutate(context) { it.copy(globalEnabled = enabled) }

    /**
     * Editor save — thin wrapper over [ScheduledTaskTransitions.mergeUpsertTask]:
     * only the editable spec fields are applied, while run state (`lastRunDate` /
     * `lastResult` / `failStreak` / `suspendedByFuse`) and `enabled` stay with the
     * stored record. Writing the caller's whole record here used to erase any run
     * that settled while the editor was open (up to the full prompt budget) —
     * see the merge function for the shape.
     *
     * [RC-U14] Answers with a [WriteOutcome]: "the task is in the document" is
     * true even when the write failed for an EDIT (the pre-write document still
     * holds the old row), so the editor needs the write flag or it closes the
     * screen on a discarded change.
     */
    suspend fun upsertTask(
        context: Context,
        task: ScheduledTask,
        allowInsert: Boolean = true,
    ): WriteOutcome =
        mutateReporting(context) { file ->
            ScheduledTaskTransitions.mergeUpsertTask(file, task, allowInsert)
        }

    suspend fun deleteTask(context: Context, taskId: String): ScheduledTasksFile {
        val write = mutateReporting(context) { file ->
            if (file.running?.taskId == taskId) {
                file.copy(tasks = file.tasks.filterNot { it.id == taskId }, running = null)
            } else {
                file.copy(tasks = file.tasks.filterNot { it.id == taskId })
            }
        }
        // [R5-B2 F-04 = C-02①] A REFUSED delete must not release anything.
        // `mutate` hands back the PRE-write document when the write did not
        // land (disk full, or the `unreadable` guard — see
        // [ScheduledTaskStorePolicy.visibleAfterWrite]), so "the task is still
        // in the returned document" is exactly "nothing was deleted". The
        // sibling restore path has the same guard (`if (!outcome.applied)
        // return outcome`, above); without it here, a failed delete cleared the
        // runner's in-memory lock while the persisted `running` marker stayed
        // on disk — the next minute beat then reads
        // `marker.taskId != runningTaskId` and books a `process-restart`
        // crash failure against a task that is running perfectly well.
        val next = write.file
        if (!write.persisted || next.tasks.any { it.id == taskId }) {
            AppLogger.warning(
                TAG,
                "delete of task=$taskId not persisted; runner state left alone",
            )
            return next
        }
        // [da1016 B-7c] Deleting the task that is running right now only cleared
        // the persisted marker; the runner's in-memory lock (runningTaskId +
        // dispatched) kept pointing at the deleted task, so every other task
        // degraded to `overlap` until reapAbandonedDispatch's deadline+grace
        // (30 min by default). Release it here — after the store lock, see the
        // LOCK ORDER note on ScheduledTaskRunner.onTasksRemoved. Unconditional
        // (not guarded on the deleted id matching a run) on purpose: the plan
        // decides, and a delete that LANDS can never be forgotten. The guard
        // above is about a delete that never happened, not about the run: a
        // real deletion always releases, whether or not a run is in flight.
        ScheduledTaskRunner.onTasksRemoved(
            removedTaskIds = setOf(taskId),
            removalWatermark = write.removalWatermark,
        )
        return next
    }

    suspend fun setTaskEnabled(context: Context, taskId: String, enabled: Boolean): ScheduledTasksFile =
        mutate(context) { file ->
            file.copy(
                tasks = file.tasks.map {
                    if (it.id == taskId) {
                        // Turning a fused task back on is the manual resume path.
                        if (enabled && it.suspendedByFuse) {
                            it.copy(enabled = true, suspendedByFuse = false, failStreak = 0)
                        } else {
                            it.copy(enabled = enabled)
                        }
                    } else {
                        it
                    }
                },
            )
        }

    suspend fun resumeTask(context: Context, taskId: String): ScheduledTasksFile =
        mutate(context) { ScheduledTaskTransitions.resume(it, taskId) }

    /**
     * Persist the crash-recovery marker for a run the runner is about to
     * dispatch.
     *
     * [FIX-R3-E F-04B] Returns the file the marker actually landed on, which
     * is NOT always the input: if the task disappeared from the document
     * while [ScheduledTaskRunner.fire] was suspended in its `prepareSession`
     * window (user delete / backup restore — both release the store lock
     * before taking the runner's [ScheduledTaskRunner.onTasksRemoved]
     * `checkMutex`), the marker is NOT written and the returned file's
     * `running` stays null. The runner re-checks the return value before
     * dispatching, so a deleted task can no longer resurrect its own
     * `running` marker on disk or start a headless session.
     */
    suspend fun markRunning(
        context: Context,
        run: ScheduledRunRef,
        startedAt: Long,
    ): ScheduledTaskMarkRunningOutcome = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = loadLocked(context)
            if (unreadable || !admissionMatchesLocked(run) || run.sessionId.isNullOrBlank()) {
                return@withLock ScheduledTaskMarkRunningOutcome(current, ScheduledTaskWriteDisposition.NO_CHANGE)
            }
            val next = ScheduledTaskStorePolicy.markRunningDecision(current, run.taskId, run.sessionId, startedAt)
            if (next === current) return@withLock ScheduledTaskMarkRunningOutcome(current, ScheduledTaskWriteDisposition.NO_CHANGE)
            if (!writeTransitionLocked(context, current, next)) {
                return@withLock ScheduledTaskMarkRunningOutcome(current, ScheduledTaskWriteDisposition.WRITE_FAILED)
            }
            ScheduledTaskMarkRunningOutcome(next, ScheduledTaskWriteDisposition.PERSISTED)
        }
    }

    /**
     * A run settled (or was reaped). Applies transitions and clears the marker.
     *
     * [A03 late settlement] [run] is the settling run's identity — the
     * decision whether this document may be credited lives in the pure
     * [ScheduledTaskTransitions.completeRun], which compares it with the
     * `running` marker. A stale settle (task deleted / backup-restored /
     * re-created with the same id, or a newer run of the same task holding the
     * marker) comes back as the SAME document instance, so nothing is written
     * and the caller's result carries `task = null`.
     */
    suspend fun completeRun(
        context: Context,
        run: ScheduledRunRef,
        outcome: String,
        today: String,
    ): ScheduledTaskStoreTransition = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = loadLocked(context)
            if (unreadable || !documentMatchesLocked(run)) {
                return@withLock ScheduledTaskStoreTransition(
                    ScheduledTaskTransitions.Result(current, null, false), ScheduledTaskWriteDisposition.NO_CHANGE,
                )
            }
            val result = ScheduledTaskTransitions.completeRun(current, run, outcome, today)
            if (result.file === current) {
                return@withLock ScheduledTaskStoreTransition(result, ScheduledTaskWriteDisposition.NO_CHANGE)
            }
            if (!writeTransitionLocked(context, current, result.file)) {
                return@withLock ScheduledTaskStoreTransition(
                    ScheduledTaskTransitions.Result(current, null, false), ScheduledTaskWriteDisposition.WRITE_FAILED,
                )
            }
            ScheduledTaskStoreTransition(result, ScheduledTaskWriteDisposition.PERSISTED)
        }
    }

    /**
     * [A03] Settlement for a dispatch that never produced a run identity (the
     * fire pass threw before `prepareSession` returned, so no `running` marker
     * was ever written for it).
     *
     * The credit is allowed only while the document carries NO marker at all —
     * see [ScheduledTaskTransitions.completeUnstartedRun]. Callers pass a
     * failure outcome, so this can count one failure but can never fake a
     * successful run.
     */
    suspend fun completeUnstartedRun(
        context: Context,
        taskId: String,
        outcome: String,
        today: String,
        taskGeneration: Long,
        globalGeneration: Long,
        documentGeneration: Long,
    ): ScheduledTaskStoreTransition = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = loadLocked(context)
            val run = ScheduledRunRef(taskId, null, taskGeneration, globalGeneration, documentGeneration)
            if (unreadable || !admissionMatchesLocked(run)) {
                return@withLock ScheduledTaskStoreTransition(
                    ScheduledTaskTransitions.Result(current, null, false), ScheduledTaskWriteDisposition.NO_CHANGE,
                )
            }
            val result = ScheduledTaskTransitions.completeUnstartedRun(current, taskId, outcome, today)
            if (result.file === current) {
                return@withLock ScheduledTaskStoreTransition(result, ScheduledTaskWriteDisposition.NO_CHANGE)
            }
            if (!writeTransitionLocked(context, current, result.file)) {
                return@withLock ScheduledTaskStoreTransition(
                    ScheduledTaskTransitions.Result(current, null, false), ScheduledTaskWriteDisposition.WRITE_FAILED,
                )
            }
            ScheduledTaskStoreTransition(result, ScheduledTaskWriteDisposition.PERSISTED)
        }
    }

    /**
     * [WAVE-1118 D7 F-05] Best-effort: drop a persisted `running` marker that
     * the settlement could not clear itself.
     *
     * Called from `ScheduledTaskRunner.finalizeLocked`'s catch block, where the settlement write failed. Without this the marker
     * outlives the run and the next beat reads it as "the process died mid-run"
     * — a failure the run did not earn, which counts toward the fuse and can
     * DISABLE the task. Refuses while the file is unreadable (every other
     * read-modify-write does), which is fine: there is nothing to rewrite there.
     *
     * [A03 late settlement] Scoped to [run]: only the marker this run
     * wrote may be dropped, never one a newer run of the same task owns.
     *
     * @return true when a matching marker was removed from the document.
     */
    suspend fun clearRunningMarker(
        context: Context,
        run: ScheduledRunRef,
    ): ScheduledTaskWriteDisposition = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = loadLocked(context)
            if (unreadable) return@withLock ScheduledTaskWriteDisposition.NO_CHANGE
            val next = ScheduledTaskTransitions.clearRunningMarker(current, run)
            if (next === current) return@withLock ScheduledTaskWriteDisposition.NO_CHANGE
            if (!documentMatchesLocked(run)) return@withLock ScheduledTaskWriteDisposition.NO_CHANGE
            if (!writeTransitionLocked(context, current, next)) {
                ScheduledTaskWriteDisposition.WRITE_FAILED
            } else {
                ScheduledTaskWriteDisposition.PERSISTED
            }
        }
    }

    /** Crash recovery: marker without an in-process run counts one failure. */
    suspend fun crashFailure(
        context: Context,
        run: ScheduledRunRef,
    ): ScheduledTaskStoreTransition = withContext(Dispatchers.IO) {
        lock.withLock {
            val current = loadLocked(context)
            if (unreadable || !admissionMatchesLocked(run)) {
                return@withLock ScheduledTaskStoreTransition(
                    ScheduledTaskTransitions.Result(current, null, false), ScheduledTaskWriteDisposition.NO_CHANGE,
                )
            }
            val result = ScheduledTaskTransitions.crashFailure(current, run.taskId)
            if (result.file === current) {
                return@withLock ScheduledTaskStoreTransition(result, ScheduledTaskWriteDisposition.NO_CHANGE)
            }
            if (!writeTransitionLocked(context, current, result.file)) {
                return@withLock ScheduledTaskStoreTransition(
                    ScheduledTaskTransitions.Result(current, null, false), ScheduledTaskWriteDisposition.WRITE_FAILED,
                )
            }
            ScheduledTaskStoreTransition(result, ScheduledTaskWriteDisposition.PERSISTED)
        }
    }

    // ------------------------------------------------------------------

    /**
     * [R5-B2 C-02②] Keep the bytes of an unreadable `scheduled-tasks.json`
     * before a whole-document restore replaces them.
     *
     * The defect: while [unreadable] is set, `load` produces an EMPTY document,
     * so `exportDocument` gave the pre-restore snapshot an empty tasks section —
     * and `importDocument` then overwrote the original file (a newer build's
     * document, or corrupt-but-maybe-salvageable bytes). The user was left with
     * neither the old file nor a snapshot holding its tasks. The snapshot
     * now embeds the original bytes via [exportRestoreSnapshotDocument]. Keep
     * this additional recovery net for callers without a UI safety snapshot:
     * a verbatim copy of the file it is about to
     * destroy: `scheduled-tasks.json.unreadable-<stamp>` next to it, pruned to
     * the newest [UNREADABLE_COPY_KEEP].
     *
     * Failure to copy must not block the restore — the restore is the user's
     * requested action and the copy is a safety net; it is logged instead.
     */
    private fun preserveUnreadableLocked(context: Context) {
        val file = fileFor(context)
        if (!file.exists()) return
        val dir = file.parentFile ?: return
        val copy = File(dir, file.name + UNREADABLE_COPY_SUFFIX + "-" + System.currentTimeMillis())
        try {
            file.copyTo(copy, overwrite = false)
            val pruned = (dir.listFiles { f -> f.name.startsWith(file.name + UNREADABLE_COPY_SUFFIX) }
                ?: emptyArray())
                .sortedByDescending { it.name }
                .drop(UNREADABLE_COPY_KEEP)
            var removed = 0
            for (old in pruned) if (old.delete()) removed++
            AppLogger.warning(
                TAG,
                "kept the unreadable scheduled-tasks.json as ${copy.name} before replacing it" +
                    if (removed > 0) " (pruned $removed older copy/copies)" else "",
            )
        } catch (t: Throwable) {
            AppLogger.warning(
                TAG,
                "could not keep a copy of the unreadable scheduled-tasks.json " +
                    "(${t.javaClass.simpleName}) — a restore is about to replace it",
            )
        }
    }

    /**
     * [R5-B2 C-02③] The declared `version`, read strictly.
     *
     * `optInt("version", ScheduledTasksCodec.VERSION)` mapped `0`, a negative
     * number, `"v2"`, `null` and a missing key all onto "this build's version".
     * The first two and the string are NOT a version this build reads: they
     * were parsed leniently and then re-written as v1 by the next mutation,
     * silently stripping whatever the writer had added —
     * [ScheduledTasksRestorePlan.decide] already refuses a declared version it
     * does not read, and the live file is the copy that gets overwritten blind,
     * so it must be at least as strict.
     *
     * @return `null` when the key is absent (a pre-versioning document, which is
     *   exactly this build's own shape: accepted as v1), the declared number
     *   when it is a positive integer, or [INVALID_DECLARED_VERSION] when the
     *   value exists but is not one.
     */
    internal fun declaredVersionOf(root: JSONObject): Int? {
        if (!root.has("version")) return null
        val number = root.opt("version") as? Number ?: return INVALID_DECLARED_VERSION
        val value = number.toInt()
        if (number.toDouble() != value.toDouble() || value <= 0) return INVALID_DECLARED_VERSION
        return value
    }

    private fun loadLocked(context: Context): ScheduledTasksFile {
        val file = fileFor(context)
        if (!file.exists()) {
            unreadable = false
            return ScheduledTasksFile()
        }
        return try {
            val raw = file.readText()
            // [FIX-R3-E F-07] A zero-length / whitespace-only file is "this
            // device really has no tasks" — NOT a read failure. Treating it as
            // unreadable would lock the user out of saving anything (the only
            // escape would be a whole-document restore) for a state that holds
            // no data to protect. Only non-empty bytes that fail to become a
            // document count as unreadable.
            if (raw.isBlank()) {
                unreadable = false
                return ScheduledTasksFile()
            }
            val parsed = ScheduledTasksCodec.parse(raw)
            // [FIX-R3-E F-07] A document written by a newer build must not be
            // re-encoded by this one: `parse` reads unknown fields leniently,
            // so a v2 file round-trips through this codec as a v1 document and
            // the next mutation would silently strip whatever v2 added. The
            // backup-restore path already refuses foreign versions
            // ([ScheduledTasksRestorePlan.decide]); the live file gets the
            // same gate here, because it is the one that gets overwritten
            // blind. Counts as [unreadable], like any other read failure.
            //
            // [R5-B2 C-02③] The gate reads `version` STRICTLY
            // ([declaredVersionOf]): the old `optInt("version", VERSION)` mapped
            // `0`, a negative number and a non-numeric value onto "this build's
            // version", so a document that declared something else entirely was
            // accepted as v1 and then re-written as v1 by the next mutation.
            val declared = declaredVersionOf(JSONObject(raw))
            if (declared != null &&
                (declared == INVALID_DECLARED_VERSION || declared > ScheduledTasksCodec.VERSION)
            ) {
                unreadable = true
                AppLogger.warning(
                    TAG,
                    "tasks.json declares " +
                        (if (declared == INVALID_DECLARED_VERSION) "an unusable version value" else "format v$declared") +
                        ", this build reads v${ScheduledTasksCodec.VERSION} — refusing writes until it is replaced",
                )
                return ScheduledTasksFile()
            }
            unreadable = false
            parsed
        } catch (t: Throwable) {
            // [FIX-R3-E F-07] "Cannot read" is NOT "the device has no tasks".
            // It used to be folded into an empty document, and the next
            // mutation (one switch tap) persisted that empty set over the
            // user's tasks. Now the failure is remembered: every
            // read-modify-write refuses until the file is replaced by a
            // whole-document restore (the one path that writes bytes we just
            // parsed).
            unreadable = true
            AppLogger.warning(TAG, "tasks.json unreadable (${t.javaClass.simpleName}) — refusing writes until it is replaced")
            ScheduledTasksFile()
        }
    }

    /** Returns whether the write LANDED (the revision bumps only when it did). */
    private fun writeLocked(context: Context, file: ScheduledTasksFile): Boolean {
        val wrote = try {
            AtomicFileWrite.write(fileFor(context), ScheduledTasksCodec.encode(file))
            true
        } catch (t: Throwable) {
            AppLogger.warning(TAG, "tasks.json write failed: ${t.javaClass.simpleName}")
            false
        }
        // [deep-audit-1046 S-11] The single bump point — AFTER the write landed.
        // Reading the file back instead would need a second parse and could
        // still race; a failed write says so directly, and a would-be bump for
        // a document that never changed makes every open screen re-render stale
        // data for nothing.
        _revision.value = ScheduledTaskRevisionPolicy.nextRevision(_revision.value, wrote)
        return wrote
    }
}
