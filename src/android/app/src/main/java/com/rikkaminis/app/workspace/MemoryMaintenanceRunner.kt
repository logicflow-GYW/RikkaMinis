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
    /** Delegates to sibling-temp atomic replacement; never truncates the old ledger. */
    private val atomicWrite: (File, String) -> Unit = MemoryMaintenanceFileOps::replace,
    private val readText: (File) -> String = File::readText,
    /**
     * [gpt62-memory-1204 / M-06] The REAL consent source, read at fence time.
     *
     * The loop's own state file only learns about the AI switch at the next
     * `syncConfig` (cycle start / manual entry), so a user who turns outbound
     * AI off while a request is in flight used to leave the file saying
     * "enabled" and the late answer published anyway. This lambda is the
     * caller's read of the user's preference — the authority the state file
     * merely caches. `null` means "this caller has no live source" (tests, a
     * runner built without app wiring); the fence then falls back to the
     * persisted state, which is the old, conservative behaviour.
     */
    private val liveConsentEnabled: () -> Boolean? = { null },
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

        /**
         * [premerge-1203] Slack for the prompt's own scaffolding — the SOURCE
         * markers, the sha256 prefix and the instruction header — when checking
         * the built prompt against the batch byte cap. The cap bounds the LOG
         * text; the envelope is fixed overhead, so charging it to the log would
         * make a log that legitimately fits look oversized.
         */
        private const val PROMPT_ENVELOPE_BYTES = 4096
    }

    /** Outcome of one model call, as the runner needs to see it. */
    sealed class ModelOutcome {
        /**
         * @param truncated the provider stopped at its output ceiling. The text
         *   may be empty (a reasoning model spent the whole budget on thoughts)
         *   or a half-written JSON object; either way validation's generic
         *   `not_json` would blame the parser for a budget problem, so the
         *   runner reports this as `output_ceiling` instead.
         */
        data class Answer(val text: String, val truncated: Boolean = false) : ModelOutcome()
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
        if (!stateFile.exists()) return MemoryMaintenanceModel.State()
        val raw = readText(stateFile)
        // [gpt62-memory-1204 / M-05] A file that EXISTS but is empty is not a
        // fresh install — it is a truncated/corrupt ledger, and the two used to
        // be indistinguishable: both silently produced a default state, which
        // then had the coverage table, the call budget and any live claim
        // overwritten by `syncConfig` and re-billed every old log. "Never
        // created" is answered by the exists() check above; everything below
        // this line is a state that must be readable. Fail closed like the
        // corrupt-JSON arm (which throws) instead of resetting the books.
        if (raw.isBlank()) {
            throw java.io.IOException(
                "${MemoryMaintenanceStore.FILE_NAME} exists but is empty — " +
                    "refusing to reset the maintenance ledger",
            )
        }
        // Corrupt JSON is not "no ledger": resetting it would reset consent,
        // model choice and the spend budget. Never repair user state implicitly.
        org.json.JSONObject(raw)
        return MemoryMaintenanceStore.decode(raw).state
    }

    /** Every state transition commits atomically; an error stops the cycle. */
    fun saveState(state: MemoryMaintenanceModel.State) {
        try {
            atomicWrite(stateFile, MemoryMaintenanceStore.encode(state))
        } catch (t: Throwable) {
            log("state write failed: ${t.message}")
            throw t
        }
    }

    fun updateState(block: (MemoryMaintenanceModel.State) -> MemoryMaintenanceModel.State) {
        saveState(block(loadState()))
    }

    // ── observation ──────────────────────────────────────────────────────

    /**
     * Dates the ROLLUP FILE says are already distilled.
     *
     * [premerge-1203] One reader for both formats ([MemoryRollupDocument.parse]
     * unions the ledger block with legacy `## Rollup <date>` headings), so the
     * file stays the single source of truth for coverage and the state file is
     * only a cache of it. A missing/blank file yields an empty set — the same
     * answer as "nothing distilled yet", which is correct for a fresh install.
     */
    fun documentCoverage(): Set<String> {
        val file = File(memoryDir, MemoryRollupEngine.ROLLUP_FILE)
        val raw = if (file.exists()) readText(file) else ""
        if (raw.isBlank()) return emptySet()
        return MemoryRollupDocument.parse(raw).ledgerDates.toSet()
    }

    /**
     * Pending sources whose own bytes exceed the batch cap.
     *
     * [premerge-1203] Deliberately computed from the observations rather than
     * from [MemoryMaintenanceModel.Pending]: a parked batch is filtered out of
     * `pendingOf` by design, so it could never be parked for THIS reason.
     */
    private fun pendingUnsendable(
        observations: List<MemoryMaintenanceModel.SourceObservation>,
        state: MemoryMaintenanceModel.State,
    ): List<MemoryMaintenanceModel.SourceObservation> = observations.filter { obs ->
        val prev = state.sourceFor(obs.name)
        prev?.publishedHash != obs.hash &&
            state.parkedHashes[obs.name] != obs.hash &&
            !MemoryMaintenancePolicy.fitsOneBatch(
                MemoryMaintenancePolicy.SourceSize(obs.name, obs.bytes, obs.entries),
            )
    }

    /** Every past, non-empty daily log, oldest first. */    fun observe(): List<MemoryMaintenanceModel.SourceObservation> {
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
        // [premerge-1203] The rollup FILE is a coverage authority too. Its
        // ledger (or, for a legacy file, its `## Rollup <date>` headings) says
        // which logs are already distilled; ignoring it made an upgrade
        // re-bill every old log once. Seeding the state from the file is the
        // only place that knowledge enters the loop, so it is done before any
        // pending accounting.
        state = MemoryMaintenanceModel.applyDocumentCoverage(state, observations, documentCoverage())
        saveState(state)
        // [premerge-1203] Park anything that can never fit one batch BEFORE the
        // claim is formed. `takeBatch` refuses an oversized source, so without
        // this the claim would silently be null ("nothing to claim") every
        // cycle forever — a permanent, invisible stall with no reason shown.
        val unsendable = pendingUnsendable(observations, state)
        if (unsendable.isNotEmpty()) {
            state = MemoryMaintenanceModel.parkUnsendable(
                state, unsendable,
                "not sent: ${unsendable.joinToString { it.name }} exceeds the " +
                    "${MemoryMaintenancePolicy.BATCH_MAX_BYTES} byte batch cap",
            )
            saveState(state)
            log("parked ${unsendable.size} source(s) over the batch byte cap")
        }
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
        // [premerge-1203] Fail closed on a batch that cannot fit the declared
        // cap. `takeBatch` now refuses an oversized single source, and
        // `formClaim` would then have no batch at all; this arm covers the
        // remaining shape (a claim formed from sizes that were measured
        // differently from what is about to be sent) and turns it into a
        // parked source instead of an oversized outbound request. Nothing is
        // sent: the check is on the exact text that would go out.
        val system = MemoryMaintenanceModel.systemPrompt()
        val user = MemoryMaintenanceModel.userPrompt(batch)
        val promptBytes = user.toByteArray(Charsets.UTF_8).size
        if (promptBytes > MemoryMaintenancePolicy.BATCH_MAX_BYTES + PROMPT_ENVELOPE_BYTES) {
            val next = MemoryMaintenanceModel.parkUnsendable(
                state.copy(claim = null),
                batch,
                "batch prompt is $promptBytes bytes, over the " +
                    "${MemoryMaintenancePolicy.BATCH_MAX_BYTES} byte cap — not sent",
            )
            saveState(next)
            log("refusing an oversized batch ($promptBytes bytes); parked ${batch.size} source(s)")
            return Outcome(next.lastStatus, next.lastError)
        }

        var calls = 0
        var lastKind: MemoryMaintenanceModel.FailKind? = null
        var lastDetail = ""
        for (entryId in MemoryMaintenanceModel.attemptOrder(state)) {
            // Each model at most once per batch, and never more calls than the
            // daily budget allows.
            if (calls >= MemoryMaintenancePolicy.MAX_CALLS_PER_DAY - state.callsToday) break
            // [premerge-1203] Debit BEFORE the external call. The call is what
            // costs money, and the process can die inside it — counting after
            // the fact meant a killed process spent real tokens and recorded
            // nothing, so a crash loop could walk straight past the daily
            // budget. Persisted immediately for the same reason: an in-memory
            // counter dies with the process.
            state = state.copy(callsToday = state.callsToday + 1, lastStatus = MemoryMaintenanceModel.STATUS_RUNNING)
            saveState(state)
            calls++
            val outcome = try {
                modelCall(entryId, system, user)
            } catch (c: kotlinx.coroutines.CancellationException) {
                // [premerge-1203] Cancellation is not a provider failure. The
                // old `catch (Throwable)` turned it into ModelOutcome.Failed,
                // which meant "user stopped" was recorded as a provider error,
                // armed a retry and (for a transferable code) walked on to the
                // next model. It must unwind: release the claim first so the
                // next cycle is not blocked by a batch nobody is running.
                saveState(
                    MemoryMaintenanceModel.afterFailure(
                        state, clock(), MemoryMaintenanceModel.STATUS_FAILED,
                        "cancelled while the model was running",
                        retryable = true, callsToday = state.callsToday, day = day,
                    ).copy(claim = null),
                )
                throw c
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
                            retryable = true, callsToday = state.callsToday, day = day,
                        )
                        saveState(next)
                        return Outcome(next.lastStatus, next.lastError, modelCalls = calls)
                    }
                    val validation = MemoryMaintenanceModel.validate(outcome.text, batch)
                    if (validation is MemoryMaintenanceModel.Validation.Rejected) {
                        lastKind = MemoryMaintenanceModel.FailKind.BAD_OUTPUT
                        // [maintenance-ux-1203] Report the budget, not the
                        // parser. A truncated answer that also fails validation
                        // (empty text, or JSON cut mid-object) used to surface
                        // as `not_json` / `no JSON object in the answer`, which
                        // sends the user looking at the model's formatting when
                        // the real cause is that the output ceiling ran out.
                        lastDetail = if (outcome.truncated) {
                            // No reject reason appended on purpose: for a cut
                            // answer it is always NOT_JSON or NO_RULES_FIELD,
                            // i.e. the same misleading word this branch exists
                            // to stop showing.
                            "output_ceiling: the model stopped at the " +
                                "${MemoryMaintenancePolicy.MAX_OUTPUT_TOKENS}-token ceiling " +
                                "before finishing its answer"
                        } else {
                            "${validation.reason}: ${validation.detail}"
                        }
                        break
                    }
                    val rules = (validation as MemoryMaintenanceModel.Validation.Accepted).rules
                    // [premerge-1203] Fence against the CURRENT persisted state,
                    // not the snapshot read before the call: a user revoking
                    // consent (one tap) or another writer advancing the
                    // generation while the provider ran must stop the publish.
                    // Read fresh on purpose — `state` in this frame is stale by
                    // construction.
                    val fence = MemoryMaintenanceModel.publishFence(
                        claim, loadState(), availableEntryIds(), liveConsentEnabled(),
                    )
                    if (fence != null) {
                        // Base the failure transition on the FRESH state, not on
                        // this frame's snapshot: writing the stale copy back
                        // would restore the consent the user just revoked (the
                        // exact bug this fence exists to prevent).
                        val fresh = loadState()
                        val next = MemoryMaintenanceModel.afterFailure(
                            fresh, clock(), MemoryMaintenanceModel.STATUS_FAILED, fence,
                            retryable = true, callsToday = fresh.callsToday, day = day,
                        ).copy(claim = null)
                        saveState(next)
                        log("publish fenced: $fence")
                        return Outcome(next.lastStatus, next.lastError, modelCalls = calls)
                    }
                    val published = publish(
                        state, claim, rules, batchLabel(claim), state.callsToday, day,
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
            callsToday = state.callsToday, day = day,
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
     *
     * [gpt62-memory-1204 / M-03] EVERY step of this function — reading the old
     * file, parsing it, rendering the new document, writing it — is inside one
     * recoverable boundary. The read used to sit OUTSIDE the `try` that
     * guarded only `atomicWrite`, so an I/O error while re-reading
     * MEMORY-ROLLUP.md escaped `publish()` and `runOnce()` entirely: no
     * `afterFailure`, no claim release, no failure counter. The provider call
     * had already been paid for and debited, and the claim stayed RUNNING until
     * its lease expired — after which the next cycle found the same
     * undistilled sources and paid for them again. A publish failure is a
     * publish failure whichever step raised it, so all of them now land in the
     * same transition: fresh state, claim released, previous bytes untouched,
     * the batch's hashes parked so a lease expiry cannot re-buy the same
     * answer.
     *
     * `CancellationException` is deliberately NOT converted into a publish
     * failure: the caller's scope being cancelled means "stop", not "the write
     * failed", and swallowing it would arm a retry for a batch nobody is
     * running.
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
        try {
            val previous = if (rollupFile.exists()) readText(rollupFile) else ""
            val generatedAt =
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(clock()))
            val section = MemoryMaintenanceModel.renderSection(
                rules, dateLabel, generatedAt, sourceCount = claim.sources.size,
            )

            // Build the v2 document from the OLD file's coverage + the new
            // section, so an upgrade from the legacy format happens exactly
            // once and the old dates stay covered.
            val parsed = MemoryRollupDocument.parse(previous)
            val body = (parsed.body.trimEnd() + "\n\n" + section).trim()
            val covered =
                (parsed.ledgerDates + claim.sources.map { it.removeSuffix(".md") }).distinct()
            atomicWrite(rollupFile, MemoryRollupDocument.render(covered, body))
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            log("publish failed, keeping previous rules: ${t.message}")
            return publishFailed(state, claim, t, callsToday, day) to false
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

    /**
     * The ONE failure transition for a publish that did not commit.
     *
     * Based on the freshest persisted state (not this frame's snapshot): the
     * provider call may have taken long enough for a user gesture to change
     * consent or for another writer to advance the generation, and writing the
     * stale copy back would undo that.
     *
     * [parkedHashes] carries the exact bytes that were paid for. `afterFailure`
     * ignores it while a backoff is armed and keeps it once attempts are
     * exhausted, which is exactly the intent: bounded retries for a transient
     * disk problem, and a hard stop — no further provider call — for a batch
     * whose answer already exists.
     */
    private fun publishFailed(
        frameState: MemoryMaintenanceModel.State,
        claim: MemoryMaintenanceModel.Claim,
        cause: Throwable,
        callsToday: Int,
        day: String,
    ): MemoryMaintenanceModel.State {
        val fresh = try {
            loadState()
        } catch (t: Throwable) {
            // The state file itself is unreadable (truncated). Do not lose the
            // failure transition on the floor: fall back to the frame snapshot,
            // which still has the claim and the debit.
            log("state unreadable while recording a publish failure: ${t.message}")
            frameState
        }
        val failed = MemoryMaintenanceModel.afterFailure(
            fresh, clock(), MemoryMaintenanceModel.STATUS_FAILED,
            "could not publish ${MemoryRollupEngine.ROLLUP_FILE}: " +
                (cause.message ?: cause.javaClass.simpleName),
            retryable = true,
            callsToday = maxOf(callsToday, fresh.callsToday),
            day = day,
            parkedHashes = claim.sourceHashes,
        ).copy(claim = null)
        saveState(failed)
        return failed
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
    /**
     * An explicit request to distill now.
     *
     * [premerge-1203-b] **This does NOT bypass consent.** The two callers are
     * (a) the `memory_rollup` TOOL, which the model may dispatch on its own —
     * a model-initiated tool call is not the user authorising an outbound send
     * — and (b) a user gesture. Only (b) may mean "go", and the two are
     * indistinguishable here, so the safe reading is the one that holds for
     * both: a manual run bypasses the THRESHOLDS, the backoff and the parked
     * snapshot, and nothing else. With `aiEnabled = false` this returns
     * [MemoryMaintenanceModel.STATUS_DISABLED] without calling a provider and
     * without touching the flag — the switch in Settings → Memory stays the
     * only thing that turns on outbound sending.
     */
    suspend fun runManual(): Outcome = lock.withLock {
        var state = loadState()
        // Consent first: everything below is a decision to SEND, and this is
        // the one gate a manual call may not lift.
        if (!state.aiEnabled) {
            val next = state.copy(lastStatus = MemoryMaintenanceModel.STATUS_DISABLED)
            saveState(next)
            return Outcome(
                next.lastStatus,
                "AI maintenance is off — turn it on in Settings → Memory; " +
                    "a tool call cannot authorise sending your logs to a provider",
            )
        }
        if (state.claim != null && MemoryMaintenanceStore.leaseAlive(state.claim, clock())) {
            return Outcome(
                MemoryMaintenanceModel.STATUS_RUNNING,
                "an automatic batch is already running (generation ${state.claim!!.generation})",
            )
        }
        // [premerge-1203] An explicit request is the ONE action that releases a
        // parked batch without a source edit (the user typically just fixed the
        // credential or picked another model). It has to happen BEFORE the
        // pending check: a parked source is by definition "no work" to
        // pendingOf, so the old order returned "no undistilled daily log" and
        // the user could never retry by hand — the batch was un-retryable
        // except by editing a file.
        if (state.parkedHashes.isNotEmpty()) {
            state = state.copy(parkedHashes = emptyMap(), consecutiveFailures = 0)
            saveState(state)
        }
        // A manual run is an explicit request: it bypasses the trigger
        // thresholds but not the source/state fencing.
        val observations = observe()
        state = MemoryMaintenanceModel.applyDocumentCoverage(state, observations, documentCoverage())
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
        // Arm the trigger so the very next decide() answers DUE regardless of
        // thresholds. `aiEnabled` is deliberately NOT set here: it is the
        // user's consent, and this function may be reached from a model tool
        // call. It is true at this point only because the guard above let us
        // through.
        val armed = state.copy(
            pendingSinceMs = clock() - MemoryMaintenancePolicy.MAX_WAIT_MS,
            nextAttemptAtMs = 0L,
            // An explicit request may release a parked batch without editing a
            // source (they typically just fixed the credential or the model).
            parkedHashes = emptyMap(),
            consecutiveFailures = 0,
        )
        saveState(armed)
        // Already holding [lock]: call the body, not the public wrapper (a
        // re-entrant withLock on a non-reentrant Mutex would deadlock).
        runCycleLocked()
    }
}
