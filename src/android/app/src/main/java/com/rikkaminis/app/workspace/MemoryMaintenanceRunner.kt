package com.rikkaminis.app.workspace

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [memory-maintenance-batch-1203] Executes one automatic maintenance cycle.
 *
 * The loop, in order (each step's outcome is persisted before the next starts,
 * so a process death leaves an honest state rather than a lost batch):
 *
 *  1. **observe** every past daily log (hash + distillable entries);
 *  2. **decide** whether a batch is due ([MemoryMaintenancePolicy.decide]);
 *  3. **claim** the batch with a lease ([MemoryMaintenanceModel.formClaim]);
 *  4. **call** the configured models in order, at most once each;
 *  5. **validate** the answer against the batch's source hashes;
 *  6. **publish** atomically — a failed write keeps the previous rules.
 *
 * Two properties are load-bearing and are why the file/state split exists:
 *
 *  - the manual `memory_rollup` tool and this loop share ONE lock ([lock]), so
 *    a tool call and a scheduled cycle can never write the file concurrently;
 *  - the published coverage lives in the file's ledger block while the injected
 *    prompt sees only the rules body ([MemoryRollupDocument]), so a file that
 *    only records processing history injects nothing at all.
 */
class MemoryMaintenanceRunner(
    private val memoryDir: File,
    private val stateFile: File,
    private val modelCall: suspend (entryId: String, systemPrompt: String, userPrompt: String) -> ModelOutcome,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val availableEntryIds: () -> Set<String> = { emptySet() },
    /**
     * Log sink. Injected rather than reaching for AppLogger so this class has
     * no Android dependency at all — the whole loop (trigger → claim → validate
     * → publish) then runs under a plain JVM test, which is the only way the
     * fencing properties get exercised without a device.
     */
    private val log: (String) -> Unit = {},
) {
    companion object {
        private const val TAG = "MemoryMaintenance"

        /**
         * One lock for every writer of MEMORY-ROLLUP.md in this process. The
         * persisted [MemoryMaintenanceModel.Claim] is the cross-process fence;
         * this mutex is what makes "manual tool vs automatic cycle" mutually
         * exclusive inside one process (a coroutine suspension point in the
         * model call would otherwise let both interleave).
         */
        private val lock = Mutex()

        private val DAILY_LOG = Regex("""^\d{4}-\d{2}-\d{2}\.md$""")
    }

    /** Outcome of one model call, as the runner needs to see it. */
    sealed class ModelOutcome {
        data class Answer(val text: String) : ModelOutcome()
        data class Failed(val code: String, val message: String) : ModelOutcome()

        /** The configured entry no longer resolves — do not try it again. */
        data object Missing : ModelOutcome()
    }

    /** What one cycle did. Mirrors [MemoryMaintenanceModel.State.lastStatus]. */
    data class Outcome(
        val status: String,
        val detail: String = "",
        val publishedRules: Int = 0,
        val modelCalls: Int = 0,
    )

    // ── state file ───────────────────────────────────────────────────────

    fun loadState(): MemoryMaintenanceModel.State {
        val raw = runCatching { stateFile.readText() }.getOrDefault("")
        return MemoryMaintenanceStore.decode(raw).state
    }

    /**
     * Persist [state] atomically (temp + rename in the same directory). A
     * bookkeeping write that fails is logged and dropped: the next cycle
     * re-observes from scratch, which is idempotent, so a lost state write can
     * never publish anything wrong — only cost a re-scan.
     */
    fun saveState(state: MemoryMaintenanceModel.State) {
        try {
            stateFile.parentFile?.mkdirs()
            val tmp = File(stateFile.parentFile, stateFile.name + ".tmp")
            tmp.writeText(MemoryMaintenanceStore.encode(state))
            if (!tmp.renameTo(stateFile)) {
                stateFile.writeText(tmp.readText())
                tmp.delete()
            }
        } catch (t: Throwable) {
            log("state write failed: ${t.message}")
        }
    }

    fun updateState(block: (MemoryMaintenanceModel.State) -> MemoryMaintenanceModel.State) {
        saveState(block(loadState()))
    }

    // ── observation ──────────────────────────────────────────────────────

    /** Every past, non-empty daily log, oldest first. */
    fun observe(): List<MemoryMaintenanceModel.SourceObservation> {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(clock()))
        val files = memoryDir.listFiles()?.filter { it.isFile && DAILY_LOG.matches(it.name) }
            ?: return emptyList()
        return files
            .filter { MemoryRollupEngine.isPastDailyLog(it.name, it.length(), today) }
            .sortedBy { it.name }
            .mapNotNull { f ->
                val bytes = runCatching { f.readBytes() }.getOrNull() ?: return@mapNotNull null
                val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
                    ?: return@mapNotNull null
                MemoryMaintenanceModel.SourceObservation(
                    name = f.name,
                    hash = MemoryMaintenanceModel.hashOf(bytes),
                    bytes = bytes.size.toLong(),
                    entries = MemoryRollupEngine.distillableEntries(
                        MemoryRollupEngine.extractEntries(text),
                    ).size,
                    text = text,
                )
            }
    }

    // ── the cycle ────────────────────────────────────────────────────────

    /**
     * Run one cycle. Serialized by [lock] so a manual rollup and a scheduled
     * cycle cannot interleave; the caller is responsible for having decided
     * *when* to call this (the trigger policy is [MemoryMaintenancePolicy]).
     */
    suspend fun runOnce(): Outcome = lock.withLock { runCycleLocked() }

    /**
     * The cycle body. Callers must already hold [lock] — kept separate because
     * [runManual] takes the lock once and then needs to run this (a re-entrant
     * `lock.withLock` would deadlock a non-reentrant Mutex).
     */
    private suspend fun runCycleLocked(): Outcome {
        val now = clock()
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
        var state = MemoryMaintenanceModel.rollDay(loadState(), day)

        if (!state.aiEnabled) {
            val next = state.copy(lastStatus = MemoryMaintenanceModel.STATUS_DISABLED)
            saveState(next)
            return Outcome(next.lastStatus)
        }

        // A claim whose lease expired belongs to a dead process; take it over
        // rather than blocking maintenance forever.
        if (state.claim != null && !MemoryMaintenanceStore.leaseAlive(state.claim, now)) {
            log("taking over an expired claim (generation ${state.claim!!.generation})")
            state = state.copy(claim = null)
            saveState(state)
        }

        val observations = observe()
        val pending = MemoryMaintenanceModel.pendingOf(observations, state)

        val trigger = MemoryMaintenancePolicy.decide(
            enabled = state.aiEnabled,
            pendingEntries = pending.entries,
            pendingBytes = pending.bytes,
            pendingSinceMs = if (state.pendingSinceMs == 0L) now else state.pendingSinceMs,
            nowMs = now,
            inFlight = state.claim != null,
            nextAttemptAtMs = state.nextAttemptAtMs,
            callsToday = state.callsToday,
        )

        // The pending clock starts the first time work exists; it is what makes
        // "a quiet day still gets distilled" true.
        if (pending.hasWork && state.pendingSinceMs == 0L) {
            state = state.copy(pendingSinceMs = now)
        } else if (!pending.hasWork && state.pendingSinceMs != 0L) {
            state = state.copy(pendingSinceMs = 0L)
        }
        // [fix after CI run 47047997827] A parked batch must not report as
        // "nothing pending": the sources are still undistilled, they are just
        // blocked. Reporting STATUS_NEVER here would tell the user (and the
        // settings status row) that there is no work, which is the opposite of
        // the truth and hides the reason the loop is quiet.
        if (state.parkedHashes.isNotEmpty() && !pending.hasWork) {
            val next = state.copy(lastStatus = MemoryMaintenanceModel.STATUS_FAILED)
            saveState(next)
            return Outcome(
                next.lastStatus,
                "waiting for a source or model change: ${next.lastError}",
            )
        }
        val statusFor = statusOf(trigger)
        if (trigger != MemoryMaintenancePolicy.Trigger.DUE) {
            val next = state.copy(lastStatus = statusFor)
            saveState(next)
            return Outcome(statusFor, detail = pendingDetail(pending, trigger))
        }

        // ── model selection ──
        val resolution = MemoryMaintenanceStore.resolve(
            MemoryMaintenanceStore.ModelConfig(state.primaryEntryId, state.fallbackEntryIds),
            availableEntryIds(),
        )
        val primary = resolution.primary
        if (primary == null) {
            val next = state.copy(
                lastStatus = MemoryMaintenanceModel.STATUS_WAITING_MODEL,
                lastError = if (state.primaryEntryId.isBlank()) {
                    "no maintenance model selected"
                } else {
                    "selected model is no longer available"
                },
            )
            saveState(next)
            return Outcome(next.lastStatus, next.lastError)
        }

        val claim = MemoryMaintenanceModel.formClaim(pending, state, primary, now)
            ?: return Outcome(state.lastStatus, "nothing to claim")
        state = state.copy(claim = claim, lastStatus = MemoryMaintenanceModel.STATUS_RUNNING)
        saveState(state)

        val batch = observations.filter { it.name in claim.sources }
        val system = MemoryMaintenanceModel.systemPrompt()
        val user = MemoryMaintenanceModel.userPrompt(batch)

        var calls = 0
        var lastKind: MemoryMaintenanceModel.FailKind? = null
        var lastDetail = ""
        for (entryId in MemoryMaintenanceModel.attemptOrder(state)) {
            // Each model at most once per batch, and never more calls than the
            // daily budget allows.
            if (calls >= MemoryMaintenancePolicy.MAX_CALLS_PER_DAY - state.callsToday) break
            calls++
            val outcome = try {
                modelCall(entryId, system, user)
            } catch (t: Throwable) {
                ModelOutcome.Failed("exception", t.message ?: t.javaClass.simpleName)
            }
            when (outcome) {
                is ModelOutcome.Missing -> {
                    lastKind = MemoryMaintenanceModel.FailKind.MODEL_MISSING
                    lastDetail = "model $entryId no longer resolves"
                    continue
                }
                is ModelOutcome.Failed -> {
                    val kind = MemoryMaintenanceModel.classifyFailure(outcome.code, outcome.message)
                    lastKind = kind
                    lastDetail = "${outcome.code}: ${outcome.message}".take(200)
                    if (!MemoryMaintenanceModel.isTransferable(kind)) break
                    continue
                }
                is ModelOutcome.Answer -> {
                    // Re-check the sources: a log edited while the model ran
                    // must invalidate this answer instead of publishing rules
                    // about a version nobody can see any more.
                    val stale = MemoryMaintenanceModel.staleSources(claim, state, observe())
                    if (stale.isNotEmpty()) {
                        val next = MemoryMaintenanceModel.afterFailure(
                            state, clock(), MemoryMaintenanceModel.STATUS_FAILED,
                            "source changed while the batch ran: ${stale.joinToString()}",
                            retryable = true, callsToday = state.callsToday + calls, day = day,
                        )
                        saveState(next)
                        return Outcome(next.lastStatus, next.lastError, modelCalls = calls)
                    }
                    val validation = MemoryMaintenanceModel.validate(outcome.text, batch)
                    if (validation is MemoryMaintenanceModel.Validation.Rejected) {
                        lastKind = MemoryMaintenanceModel.FailKind.BAD_OUTPUT
                        lastDetail = "${validation.reason}: ${validation.detail}"
                        break
                    }
                    val rules = (validation as MemoryMaintenanceModel.Validation.Accepted).rules
                    val published = publish(
                        state, claim, rules, batchLabel(claim), state.callsToday + calls, day,
                    )
                    return Outcome(
                        published.first.lastStatus,
                        published.first.lastError,
                        publishedRules = rules.size,
                        modelCalls = calls,
                    )
                }
            }
        }

        val kind = lastKind ?: MemoryMaintenanceModel.FailKind.OTHER
        val next = MemoryMaintenanceModel.afterFailure(
            state, clock(), MemoryMaintenanceModel.STATUS_FAILED, lastDetail,
            retryable = MemoryMaintenanceModel.isTransferable(kind),
            callsToday = state.callsToday + calls, day = day,
            // [fix after CI run 47047997827] Park the exact bytes that failed.
            // `nextAttemptAtMs = 0` reads as "retry now", so without this
            // snapshot the next foreground resume re-sent the same batch — a
            // paid call per resume for an outcome that cannot change until a
            // source or the model does. A publish clears it; so does an edit
            // (hash mismatch) or a model change.
            parkedHashes = claim.sourceHashes,
        )
        saveState(next)
        return Outcome(next.lastStatus, next.lastError, modelCalls = calls)
    }

    /**
     * Human-readable label for one batch's section heading.
     *
     * Deliberately NOT a bare date: a batch may cover several logs, and a
     * `## Rollup <date>` heading is also a legacy coverage anchor — a
     * multi-source batch written as one date would claim that date as covered
     * even if it was not in the batch. A range heading matches neither the
     * legacy anchor nor the ledger, so the ledger block stays the only
     * authority for coverage.
     */
    private fun batchLabel(claim: MemoryMaintenanceModel.Claim): String {
        val dates = claim.sources.map { it.removeSuffix(".md") }.sorted()
        return if (dates.size == 1) dates.first() else "${dates.first()}..${dates.last()}"
    }

    /**
     * Publish [rules] for [claim]. The file write is the commit point: the
     * state is advanced only after the bytes are on disk, and the previous
     * file content is left untouched on any failure.
     */
    private fun publish(
        state: MemoryMaintenanceModel.State,
        claim: MemoryMaintenanceModel.Claim,
        rules: List<MemoryMaintenanceModel.Rule>,
        dateLabel: String,
        callsToday: Int,
        day: String,
    ): Pair<MemoryMaintenanceModel.State, Boolean> {
        val rollupFile = File(memoryDir, MemoryRollupEngine.ROLLUP_FILE)
        val previous = runCatching { rollupFile.readText() }.getOrDefault("")
        val generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(clock()))
        val section = MemoryMaintenanceModel.renderSection(
            rules, dateLabel, generatedAt, sourceCount = claim.sources.size,
        )

        // Build the v2 document from the OLD file's coverage + the new section,
        // so an upgrade from the legacy format happens exactly once and the old
        // dates stay covered.
        val parsed = MemoryRollupDocument.parse(previous)
        val body = (parsed.body.trimEnd() + "\n\n" + section).trim()
        val covered = (parsed.ledgerDates + claim.sources.map { it.removeSuffix(".md") }).distinct()
        val next = MemoryRollupDocument.render(covered, body)

        val written = try {
            rollupFile.parentFile?.mkdirs()
            val tmp = File(rollupFile.parentFile, rollupFile.name + ".tmp")
            tmp.writeText(next)
            if (!tmp.renameTo(rollupFile)) {
                rollupFile.writeText(next)
                tmp.delete()
            }
            true
        } catch (t: Throwable) {
            log("publish failed, keeping previous rules: ${t.message}")
            false
        }

        if (!written) {
            val failed = MemoryMaintenanceModel.afterFailure(
                state, clock(), MemoryMaintenanceModel.STATUS_FAILED,
                "could not write ${MemoryRollupEngine.ROLLUP_FILE}", retryable = true,
                callsToday = callsToday, day = day,
            )
            saveState(failed)
            return failed to false
        }
        log(
            "published ${rules.size} rule(s) for ${claim.sources.joinToString()} " +
                "(generation ${claim.generation} → ${claim.generation + 1})",
        )
        val advanced = MemoryMaintenanceModel.afterPublish(state, claim, clock(), callsToday, day)
        // Persisted HERE, not by the caller: the file bytes and the coverage
        // ledger they imply must land together. A crash between the two would
        // otherwise leave the claim looking live and block the next cycle.
        saveState(advanced)
        return advanced to true
    }

    private fun statusOf(trigger: MemoryMaintenancePolicy.Trigger): String = when (trigger) {
        MemoryMaintenancePolicy.Trigger.DISABLED -> MemoryMaintenanceModel.STATUS_DISABLED
        MemoryMaintenancePolicy.Trigger.BUSY -> MemoryMaintenanceModel.STATUS_RUNNING
        MemoryMaintenancePolicy.Trigger.NOTHING_PENDING -> MemoryMaintenanceModel.STATUS_NEVER
        MemoryMaintenancePolicy.Trigger.ACCUMULATING -> MemoryMaintenanceModel.STATUS_ACCUMULATING
        MemoryMaintenancePolicy.Trigger.BACKOFF -> MemoryMaintenanceModel.STATUS_BACKOFF
        MemoryMaintenancePolicy.Trigger.BUDGET_EXHAUSTED -> MemoryMaintenanceModel.STATUS_BUDGET
        MemoryMaintenancePolicy.Trigger.DUE -> MemoryMaintenanceModel.STATUS_DUE
    }

    private fun pendingDetail(
        pending: MemoryMaintenanceModel.Pending,
        trigger: MemoryMaintenancePolicy.Trigger,
    ): String = when (trigger) {
        MemoryMaintenancePolicy.Trigger.ACCUMULATING ->
            "${pending.entries} entries / ${pending.bytes} bytes pending in ${pending.sources.size} log(s)"
        else -> ""
    }

    /**
     * Manual entry point — the `memory_rollup` tool. Takes the SAME lock, so a
     * tool call and a scheduled cycle serialize, and reports the loop's own
     * status vocabulary (completed / queued / waiting / failed) instead of a
     * success/failure boolean.
     */
    suspend fun runManual(): Outcome = lock.withLock {
        val state = loadState()
        if (state.claim != null && MemoryMaintenanceStore.leaseAlive(state.claim, clock())) {
            return Outcome(
                MemoryMaintenanceModel.STATUS_RUNNING,
                "an automatic batch is already running (generation ${state.claim!!.generation})",
            )
        }
        // A manual run is an explicit request: it bypasses the trigger
        // thresholds but not the source/state fencing.
        val observations = observe()
        val pending = MemoryMaintenanceModel.pendingOf(observations, state)
        if (!pending.hasWork) {
            return Outcome(MemoryMaintenanceModel.STATUS_NEVER, "no undistilled daily log")
        }
        val resolution = MemoryMaintenanceStore.resolve(
            MemoryMaintenanceStore.ModelConfig(state.primaryEntryId, state.fallbackEntryIds),
            availableEntryIds(),
        )
        if (resolution.primary == null) {
            return Outcome(
                MemoryMaintenanceModel.STATUS_WAITING_MODEL,
                "no maintenance model selected — set one in Settings → Memory",
            )
        }
        // Enabling a manual run implies the user wants it now: arm the state so
        // the very next decide() answers DUE regardless of thresholds.
        val armed = state.copy(
            aiEnabled = true,
            pendingSinceMs = clock() - MemoryMaintenancePolicy.MAX_WAIT_MS,
            nextAttemptAtMs = 0L,
            // An explicit tool call is the user asking again — the one action
            // that may release a parked batch without editing a source (they
            // typically just fixed the credential or the model).
            parkedHashes = emptyMap(),
            consecutiveFailures = 0,
        )
        saveState(armed)
        // Already holding [lock]: call the body, not the public wrapper (a
        // re-entrant withLock on a non-reentrant Mutex would deadlock).
        runCycleLocked()
    }
}
