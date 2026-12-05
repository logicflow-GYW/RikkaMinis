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
    private val liveConfiguration: () -> MemoryMaintenanceModel.Configuration? = { null },
    /** Host saves the answer BEFORE its first cancellable usage-record await. */
    private val modelCallWithReceipt: (suspend (
        String, String, String, (ModelOutcome.Answer) -> Unit,
    ) -> ModelOutcome)? = null,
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

        /**
         * [parked-reason-1204] Shown when a parked batch itself carries no
         * reason (a state file written by an older build). Never blank:
         * "failed (—)" is the display this fixes.
         */
        private const val PARKED_WITHOUT_REASON =
            "a batch is parked because its source could not be sent; edit that daily log to retry"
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
        data class Answer(
            val text: String,
            val truncated: Boolean = false,
            val stopReason: String = "",
            val actualEntryId: String = "",
            val actualModelId: String = "",
            val usageJson: String = "",
            /** attempted_or_unknown is honest: the DAO insert has no crash-dedup key. */
            val usageLedger: String = "not_available",
        ) : ModelOutcome()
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

    private val receipts = MemoryMaintenanceReceiptStore(
        File(requireNotNull(stateFile.parentFile), MemoryMaintenanceReceiptStore.DIRECTORY), atomicWrite, readText,
    )

    fun inspectState(): MemoryMaintenanceStore.Snapshot = try {
        MemoryMaintenanceStore.inspect(if (stateFile.exists()) readText(stateFile) else null)
    } catch (_: Exception) {
        MemoryMaintenanceStore.Snapshot(health = MemoryMaintenanceStore.Health.CORRUPT, reason = "state unreadable")
    }

    fun loadState(): MemoryMaintenanceModel.State {
        val inspected = inspectState()
        if (inspected.health != MemoryMaintenanceStore.Health.VALID && inspected.health != MemoryMaintenanceStore.Health.MISSING) {
            throw java.io.IOException("${MemoryMaintenanceStore.FILE_NAME}: ${inspected.health} — ${inspected.reason}; refusing ledger reset")
        }
        return inspected.state
    }

    /** Pure read surface for D/UI/CLI. Never normalizes or writes the ledger. */
    fun snapshot(): MemoryMaintenanceSnapshot {
        val inspected = inspectState()
        if (inspected.health != MemoryMaintenanceStore.Health.VALID && inspected.health != MemoryMaintenanceStore.Health.MISSING) {
            return MemoryMaintenanceSnapshot("unknown", inspected.health.name.lowercase(), emptyList(),
                null, null, null, null, null, null, null, null, null, null, null,
                inspected.reason, null, null, "unknown")
        }
        val state = inspected.state
        return try {
            val observations = observe()
            val raw = documentText()
            val projected = MemoryMaintenanceModel.applyDocument(state, observations, raw)
            val sources = observations.map { o ->
                val s = projected.sourceFor(o.name)
                val disposition = if (MemoryMaintenanceModel.needsAutomaticSend(o, projected)) "pending"
                    else if (projected.parkedHashes[o.name] == o.hash) s?.disposition?.takeUnless { it == "pending" } ?: "blocked"
                    else s?.disposition ?: "unknown"
                MemoryMaintenanceSnapshot.Source(o.name, o.hash, disposition, s?.acceptedCount, s?.rejectedCount,
                    s?.reasons.orEmpty() + projected.parked.filter { it.sourceName == o.name && it.sourceHash == o.hash }.map { it.reason })
            }
            val pending = MemoryMaintenanceModel.pendingOf(observations, projected)
            val due = if (!state.aiEnabled || !pending.hasWork) null else if (
                pending.entries >= MemoryMaintenancePolicy.TRIGGER_ENTRIES || pending.bytes >= MemoryMaintenancePolicy.TRIGGER_BYTES ||
                    pending.sources.any { MemoryMaintenanceModel.shardInProgress(projected, it.name, it.hash) != null }
            ) maxOf(clock(), state.nextAttemptAtMs) else maxOf(
                (state.pendingSinceMs.takeIf { it > 0 } ?: clock()) + MemoryMaintenancePolicy.MAX_WAIT_MS, state.nextAttemptAtMs)
            val usage = try { receipts.openReceipts().firstOrNull()?.answer?.usageLedger ?: "unknown" } catch (_: Exception) { "unknown" }
            MemoryMaintenanceSnapshot(state.phase, state.storageHealth, sources,
                sources.count { it.disposition == "pending" }, sources.count { it.disposition == "partial" },
                sources.count { it.disposition in setOf("blocked", "invalid_output", "outcome_unknown") },
                due, state.nextAttemptAtMs.takeIf { it > 0 }, state.callsToday, state.callsDay,
                (MemoryMaintenancePolicy.MAX_CALLS_PER_DAY - state.callsToday).coerceAtLeast(0),
                state.primaryEntryId, state.fallbackEntryIds.size, state.lastActualEntryId,
                state.lastError, state.lastCheckedAtMs.takeIf { it > 0 }, state.lastPublishAtMs.takeIf { it > 0 }, usage)
        } catch (_: Exception) {
            MemoryMaintenanceSnapshot("unknown", "unreadable", emptyList(), null, null, null,
                null, null, state.callsToday, state.callsDay, null, state.primaryEntryId,
                state.fallbackEntryIds.size, state.lastActualEntryId, "memory/receipt observation unreadable",
                null, null, "unknown")
        }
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
    private fun documentText(): String = File(memoryDir, MemoryRollupEngine.ROLLUP_FILE).let {
        if (it.exists()) readText(it) else ""
    }

    private suspend fun runCycleLocked(manual: Boolean = false): Outcome {
        var state = MemoryMaintenanceModel.rollDay(loadState(), day())
        val raw = documentText()
        val document = MemoryRollupDocument.parse(raw)
        // The document is the commit point, so reconciliation is driven by the
        // DOCUMENT, not by a surviving claim: a process that died after the
        // file write and before the state write leaves no claim, and keying on
        // one would strand a committed batch as "unknown" forever.
        val committed = document.commits.lastOrNull { it.generation > state.generation }
        if (committed != null) {
            state = MemoryMaintenanceModel.afterCommit(state, committed)
            saveState(state)
        }
        val retained = try { receipts.retainedReceipts() } catch (_: Exception) {
            return storageBlocked(state, "private receipt store unreadable")
        }
        var open = retained.filterNot { it.terminal }
        val observations = try { observe() } catch (_: Exception) {
            return storageBlocked(state, "daily logs unreadable; nothing sent")
        }
        // applyDocument projects the last committed source attempt. Keep the
        // current stop decision too: an older ledger must not hide a newer
        // paid-unknown attempt when deciding whether a receipt is obsolete.
        val beforeProjection = state
        state = MemoryMaintenanceModel.applyDocument(state, observations, raw)
        // F-B1: an unreadable version ledger is a HARD stop for this cycle. The
        // model layer already marked every observed source blocked; this arm is
        // the belt to that braces — the decision to spend must not depend on a
        // per-source mapping staying complete as the code evolves. Nothing is
        // sent, the document is not rewritten, and budget/park/claim are kept.
        if (state.storageHealth == "corrupt") {
            saveState(state.copy(phase = "blocked", lastStatus = MemoryMaintenanceModel.DISPOSITION_BLOCKED))
            return Outcome(
                MemoryMaintenanceModel.DISPOSITION_BLOCKED,
                MemoryMaintenanceModel.LEDGER_UNREADABLE_REASON,
            )
        }
        // [maint-shard-1205] Revisit truncation parks made by an older policy.
        // Runs AFTER applyDocument (so it clears the state this cycle will use)
        // and AFTER the corrupt check (a damaged ledger must keep every park and
        // the budget: nothing may be re-enabled while coverage is unprovable),
        // but BEFORE the pending computation so the released source becomes work
        // inside this same trigger.
        state = MemoryMaintenanceModel.releaseParksSupersededByPolicy(state, observations)
        // A truncated v2 whole-log answer cannot ever be published. Retire it
        // LOCALLY before its obsolete consent/route snapshot reaches the publish
        // fence. A valid late answer still goes through that fence unchanged.
        // Retained terminal copies witness the v3 upgrade that already turned
        // this SAME attempt into blocked; no witness means no automatic release.
        val obsolete = retained.filter { r ->
            r.policyVersion < MemoryMaintenanceModel.POLICY_VERSION && r.answer.truncated &&
                r.claim.shardSource.isEmpty() && r.claim.sourceHashes.all { (n, h) ->
                    val obs = observations.firstOrNull { it.name == n && it.hash == h }
                    val src = state.sourceFor(n)
                    val park = state.parked.firstOrNull { it.sourceName == n && it.sourceHash == h }
                    val knownCut = src?.disposition == MemoryMaintenanceModel.DISPOSITION_INVALID &&
                        src.attemptId == r.claim.attemptId &&
                        park?.reason?.startsWith(MemoryMaintenanceModel.REASON_OUTPUT_CEILING) == true
                    val obsoleteFence = src?.disposition == MemoryMaintenanceModel.DISPOSITION_BLOCKED &&
                        src.attemptId == r.claim.attemptId && park != null &&
                        MemoryMaintenanceCoordinatorSnapshot.reasonCode(park.reason) == "consent_or_route_changed"
                    val releasedCut = !r.terminal && src?.attemptId == r.claim.attemptId &&
                        MemoryMaintenanceModel.shardInProgress(state, n, h)?.nextEntry == 0
                    // An old whole-log cut may survive several NEW shard
                    // attempts. Their ids differ by design; exact-byte progress
                    // proves the cut is obsolete, not a valid late answer.
                    val progress = MemoryMaintenanceModel.shardInProgress(state, n, h)
                    val stopped = state.parkedHashes[n] == h
                    val recoverablePark = !stopped || (park != null &&
                        MemoryMaintenanceCoordinatorSnapshot.reasonCode(park.reason) == "consent_or_route_changed")
                    val previous = beforeProjection.sourceFor(n)
                    val unknown = previous?.observedHash == h &&
                        previous.disposition == MemoryMaintenanceModel.DISPOSITION_UNKNOWN ||
                        state.parked.any { it.sourceName == n && it.sourceHash == h &&
                            it.reason.startsWith("outcome_unknown") } ||
                        state.claim?.let { it.sourceHashes[n] == h && it.attemptId != r.claim.attemptId &&
                            it.attemptedEntryIds.isNotEmpty() } == true
                    val progressedCut = progress != null && progress.totalEntries == obs?.entries && recoverablePark
                    val checkpoint = document.commits.lastOrNull { it.sourceHashes[n] == h }
                    val settled = checkpoint != null && (!checkpoint.isShard || checkpoint.shardTo >= checkpoint.shardTotal)
                    obs != null && MemoryShardPlan.canSplit(obs.entries) && !unknown && !settled &&
                        (obsoleteFence || (!r.terminal && knownCut) || releasedCut || progressedCut)
                }
        }
        for (r in obsolete) {
            val names = r.claim.sourceHashes.keys
            state = state.copy(
                claim = state.claim?.takeUnless { it.attemptId == r.claim.attemptId },
                parkedHashes = state.parkedHashes - names,
                parked = state.parked.filterNot { it.sourceName in names },
                sources = state.sources.map { if (it.name in names) it.copy(versionHash = null,
                    disposition = "pending", reasons = emptyList()) else it },
            )
            for (n in names) {
                val obs = observations.first { it.name == n }
                if (MemoryMaintenanceModel.shardInProgress(state, n, obs.hash) == null) {
                    state = MemoryMaintenanceModel.advanceShard(state, n, obs.hash, 0, obs.entries,
                        MemoryShardPlan.ENTRIES_PER_SHARD)
                }
            }
        }
        // Persist the migration BEFORE resumeReceipt reloads state or any old
        // receipt is retired; a crash cannot leave only half of this transition.
        if (state != loadState()) saveState(state)
        for (r in obsolete.filterNot { it.terminal }) receipts.finish(r)
        open = open.filterNot { r -> obsolete.any { it.claim.attemptId == r.claim.attemptId } }
        // A paid answer is resumable only while it still describes the CURRENT
        // bytes. A stale receipt is retired here (never re-bought, its bytes
        // marked blocked) and the cycle continues, so an edited log is new work
        // in this same trigger instead of needing an extra wake-up.
        val live: MemoryMaintenanceReceiptStore.Receipt? = run {
            val byName = observations.associateBy { it.name }
            for (r in open) {
                val stale = r.claim.sourceHashes.any { (n, h) -> byName[n]?.hash != h }
                if (!stale) {
                    val s = r.claim.sourceHashes.entries.associate { (n, _) -> n to state.sourceFor(n) }
                    val alreadySettled = r.claim.sourceHashes.all { (n, h) ->
                        document.commits.lastOrNull { it.sourceHashes[n] == h }?.let {
                            !it.isShard || it.shardTo >= it.shardTotal
                        } == true
                    }
                    if (alreadySettled && r.policyVersion < MemoryMaintenanceModel.POLICY_VERSION &&
                        r.answer.truncated && r.claim.shardSource.isEmpty()
                    ) { receipts.finish(r); continue }
                    val alreadyTerminal = s.values.all { it != null && it.disposition in setOf(
                        MemoryMaintenanceModel.DISPOSITION_BLOCKED, MemoryMaintenanceModel.DISPOSITION_UNKNOWN,
                    ) }
                    val revalidatable = s.values.all {
                        it != null && it.disposition == MemoryMaintenanceModel.DISPOSITION_INVALID &&
                            r.policyVersion == MemoryMaintenanceModel.POLICY_VERSION
                    }
                    if (alreadyTerminal) {
                        receipts.finish(r)
                        continue
                    }
                    // A different old answer cannot replace the stop decision
                    // of a newer invalid shard (including an indivisible cut).
                    if (s.any { (n, source) -> source?.disposition == MemoryMaintenanceModel.DISPOSITION_INVALID &&
                        source.attemptId != r.claim.attemptId && state.parkedHashes[n] == r.claim.sourceHashes[n]
                    }) continue
                    // Leave an invalid paid answer OPEN for explicit local review
                    // or a new validator policy; an ordinary signal is not disposal.
                    if (revalidatable && !manual) continue
                    return@run r
                }
                val old = r.claim.sourceHashes
                state = markDisposition(park(state, old, "source edited after the paid answer; that answer was not published",
                    false), r.claim, MemoryMaintenanceModel.DISPOSITION_BLOCKED,
                    listOf("source edited after the paid answer")).copy(claim = null)
                saveState(state)
                receipts.finish(r)
            }
            null
        }
        state.claim?.let { receipts.load(it.attemptId) }?.let { return resumeReceipt(it, 0) }
        if (live != null) return resumeReceipt(live, 0)
        if (state.claim != null) {
            val c = state.claim!!
            if (MemoryMaintenanceStore.leaseAlive(c, clock())) return Outcome(
                MemoryMaintenanceModel.STATUS_RUNNING, "an in-flight attempt is awaiting its receipt; never re-purchased",
            )
            // A claim with attempts recorded is an interrupted paid call: the
            // answer is unknown and must never be re-purchased automatically.
            // Without attempts the process died before the atomic debit, so no
            // call was admitted and the claim is simply released.
            if (c.attemptedEntryIds.isNotEmpty()) {
                return markUnknown(state, c, "outcome_unknown: attempt debited without a recoverable answer; no automatic re-purchase", 0)
            }
            state = state.copy(claim = null)
        }
        if (!state.aiEnabled || liveConsentEnabled() == false || liveConfiguration()?.enabled == false) {
            saveState(state.copy(lastStatus = MemoryMaintenanceModel.STATUS_DISABLED, phase = "idle"))
            return Outcome(MemoryMaintenanceModel.STATUS_DISABLED, "AI maintenance is off; enable it in Settings → Memory; a tool call cannot authorise outbound logs")
        }
        if (manual) {
            // Only known route failures are manually releasable. An unknown paid
            // call or an invalid paid answer is NOT a request for another bill.
            val release = state.parked.filter { it.releaseOnRouteChange }.map { it.sourceName }.toSet()
            state = state.copy(parkedHashes = state.parkedHashes - release,
                parked = state.parked.filterNot { it.sourceName in release }, nextAttemptAtMs = 0)
        }
        val unsendable = observations.filter {
            MemoryMaintenanceModel.needsAutomaticSend(it, state) &&
                !MemoryMaintenancePolicy.fitsOneBatch(MemoryMaintenancePolicy.SourceSize(it.name, it.bytes, it.entries))
        }
        if (unsendable.isNotEmpty()) state = park(state, unsendable.associate { it.name to it.hash },
            "source exceeds batch cap; no data sent", false)
        val pending = MemoryMaintenanceModel.pendingOf(observations, state)
        if (pending.hasWork && state.pendingSinceMs == 0L) state = state.copy(pendingSinceMs = clock())
        val trigger = MemoryMaintenancePolicy.decide(state.aiEnabled, pending.entries, pending.bytes,
            if (manual) clock() - MemoryMaintenancePolicy.MAX_WAIT_MS else state.pendingSinceMs,
            clock(), false, if (manual) 0 else state.nextAttemptAtMs, state.callsToday)
        saveState(state)
        if (!pending.hasWork) {
            val current = observations.mapNotNull { o -> state.sourceFor(o.name)?.takeIf {
                it.versionHash == o.hash || it.observedHash == o.hash || it.publishedHash == o.hash
            } }
            // [parked-reason-1204] A successful publish clears `lastError` but
            // deliberately keeps OTHER parked batches (afterPublish only
            // releases the sources it claimed). Deriving the status from
            // `parkedHashes` alone then wrote STATUS_FAILED with an EMPTY
            // reason on every later idle cycle, and the screen said "last run
            // failed (—)": a failure the user cannot act on, for a batch that
            // failed before the publish that cleared the text.
            //
            // [maint-visibility-1205] The status was still wrong even with the
            // reason restored: a parked batch is not a failing run. It is work
            // that will not be retried until its bytes change. Report
            // STATUS_PARKED so the screen can say "N logs waiting" and stop
            // re-announcing an old failure on every foreground cycle.
            val parkedHit = state.parked.filter { p ->
                p.reason.isNotBlank() && observations.any { it.name == p.sourceName && it.hash == p.sourceHash }
            }
            val status = when {
                current.any { it.disposition == MemoryMaintenanceModel.DISPOSITION_PARTIAL } -> MemoryMaintenanceModel.DISPOSITION_PARTIAL
                state.parkedHashes.any { (n, h) -> observations.any { it.name == n && it.hash == h } } -> MemoryMaintenanceModel.STATUS_PARKED
                current.any { it.disposition == MemoryMaintenanceModel.DISPOSITION_CHECKED } -> MemoryMaintenanceModel.DISPOSITION_CHECKED
                else -> MemoryMaintenanceModel.STATUS_NEVER
            }
            // Only the parked arm rewrites lastError: the other statuses must
            // not turn this diagnostic text into their own reason.
            val detail = when (status) {
                MemoryMaintenanceModel.STATUS_PARKED -> state.lastError.ifBlank {
                    parkedHit.firstOrNull()?.reason?.trim()?.takeIf { it.isNotEmpty() }
                        ?: PARKED_WITHOUT_REASON
                }
                MemoryMaintenanceModel.STATUS_NEVER -> "no undistilled daily log"
                else -> state.lastError
            }
            saveState(state.copy(
                lastStatus = status, phase = "idle",
                lastError = if (status == MemoryMaintenanceModel.STATUS_PARKED) detail else state.lastError,
            ))
            return Outcome(status, detail)
        }
        if (trigger != MemoryMaintenancePolicy.Trigger.DUE) {
            // Only accumulation may be skipped by an unfinished split. Backoff,
            // daily budget and every stop decision remain authoritative.
            val continueShard = trigger == MemoryMaintenancePolicy.Trigger.ACCUMULATING &&
                shardClaimFor(observations, state, state.primaryEntryId) != null
            if (!continueShard) {
                val status = statusOf(trigger)
                saveState(state.copy(lastStatus = status, phase = "idle"))
                return Outcome(status, pendingDetail(pending, trigger))
            }
        }
        val resolution = MemoryMaintenanceStore.resolve(
            MemoryMaintenanceStore.ModelConfig(state.primaryEntryId, state.fallbackEntryIds), availableEntryIds())
        val primary = resolution.primary
        if (primary == null) {
            saveState(state.copy(lastStatus = MemoryMaintenanceModel.STATUS_WAITING_MODEL, lastError = "no maintenance model selected or available"))
            return Outcome(MemoryMaintenanceModel.STATUS_WAITING_MODEL, "no maintenance model selected or available")
        }
        // A recorded split wins over a fresh whole-log batch: finishing the
        // remainder of a paid batch is cheaper and more honest than starting a
        // new one that would be cut the same way.
        val shardClaim = shardClaimFor(observations, state, primary)
        val formed = shardClaim ?: MemoryMaintenanceModel.formClaim(pending, state, primary, clock())
            ?: return Outcome(state.lastStatus, "nothing fits one batch")
        val batch = batchForClaim(formed, observations)
        val system = MemoryMaintenanceModel.systemPrompt()
        val user = MemoryMaintenanceModel.userPrompt(batch)
        if (user.toByteArray(Charsets.UTF_8).size > MemoryMaintenancePolicy.BATCH_MAX_BYTES + PROMPT_ENVELOPE_BYTES) {
            state = park(state, formed.sourceHashes, "batch prompt exceeds byte cap; not sent", false)
            saveState(state)
            return Outcome(state.lastStatus, state.lastError)
        }
        var claim = formed
        var calls = 0
        var lastError = "no model attempt admitted"
        var lastKind: MemoryMaintenanceModel.FailKind? = null
        for (entry in MemoryMaintenanceModel.attemptOrder(state)) {
            if (calls >= MemoryMaintenancePolicy.MAX_ATTEMPTS_PER_BATCH || state.callsToday >= MemoryMaintenancePolicy.MAX_CALLS_PER_DAY) break
            if (entry in claim.attemptedEntryIds) continue
            // A deleted fallback is not an attempted request. Skip it and keep
            // the preceding definitive failure's normal backoff/attempt policy;
            // rejecting its admission must not restart a paid primary on every signal.
            if (entry !in availableEntryIds()) continue
            // [F-FINAL-01] Admission is re-checked for EVERY model call, not once
            // per cycle. A request already in flight may finish, but a NEW
            // destination must be authorised at the moment it is used: turning
            // AI off, or switching/removing a model, while the primary request
            // ran must not send the same logs to the fallback. This is the SAME
            // predicate that gates publication, so admission and publication
            // cannot drift. Nothing is debited or parked here — after the user
            // re-enables (or picks an available model) the same pending bytes
            // resume, while the paid first attempt stays accounted for.
            val fresh = loadState()
            val admission = MemoryMaintenanceModel.publishFence(
                claim.copy(modelEntryId = entry), fresh, availableEntryIds(),
                liveConsentEnabled(), liveConfiguration(),
            )
            if (admission != null) {
                val offNow = !fresh.aiEnabled || liveConsentEnabled() == false ||
                    liveConfiguration()?.enabled == false
                val status = if (offNow) MemoryMaintenanceModel.STATUS_DISABLED else MemoryMaintenanceModel.STATUS_FAILED
                saveState(fresh.copy(claim = null, phase = "idle",
                    lastStatus = status, lastError = admission.take(400)))
                log("admission fenced before $entry: $admission")
                return Outcome(status, admission, modelCalls = calls)
            }
            try { receipts.ensureCapacity() } catch (_: Exception) {
                return storageBlocked(state.copy(claim = null), "private receipt capacity exhausted; no new call")
            }
            // One atomic state replacement binds attemptId + source versions +
            // consent/route revisions + budget BEFORE the external call.
            claim = claim.copy(modelEntryId = entry, attemptedEntryIds = claim.attemptedEntryIds + entry)
            state = state.copy(claim = claim, callsToday = state.callsToday + 1,
                lastStatus = MemoryMaintenanceModel.STATUS_RUNNING, phase = "calling", lastActualEntryId = entry)
            saveState(state)
            calls++
            var received: MemoryMaintenanceReceiptStore.Receipt? = null
            val persistAnswer: (ModelOutcome.Answer) -> Unit = { a ->
                val r = MemoryMaintenanceReceiptStore.Receipt(claim, a.copy(actualEntryId = a.actualEntryId.ifBlank { entry }))
                receipts.save(r)
                received = r
            }
            val outcome = try {
                modelCallWithReceipt?.invoke(entry, system, user, persistAnswer) ?: modelCall(entry, system, user)
            } catch (c: kotlinx.coroutines.CancellationException) {
                if (received == null) markUnknown(loadState(), claim, "cancelled after debit; outcome unknown", calls)
                // A saved answer stays recoverable even if usage recording is cancelled.
                throw c
            } catch (_: Throwable) {
                if (received != null) return resumeReceipt(received!!, calls)
                return markUnknown(loadState(), claim, "provider return interrupted before durable receipt", calls)
            }
            when (outcome) {
                is ModelOutcome.Answer -> {
                    // The host may already have saved the answer before its
                    // cancellable usage await. Do not turn a redundant write
                    // failure into outcome_unknown and discard that durable copy.
                    if (received == null) try { persistAnswer(outcome) } catch (_: Exception) {
                        return markUnknown(loadState(), claim, "answer received but private receipt write failed", calls)
                    }
                    return resumeReceipt(received!!, calls)
                }
                is ModelOutcome.Missing -> {
                    lastKind = MemoryMaintenanceModel.FailKind.MODEL_MISSING
                    lastError = "model_missing: configured entry unavailable"
                }
                is ModelOutcome.Failed -> {
                    val kind = MemoryMaintenanceModel.classifyFailure(outcome.code, outcome.message)
                    lastKind = kind
                    lastError = "${outcome.code.take(60)}: provider request failed"
                    if (kind == MemoryMaintenanceModel.FailKind.SERVER || kind == MemoryMaintenanceModel.FailKind.RATE_LIMIT ||
                        kind == MemoryMaintenanceModel.FailKind.MODEL_MISSING) {
                        // A structured gateway failure is definitive; a thrown
                        // transport error above is unknown and never falls back.
                        continue
                    }
                    if (kind == MemoryMaintenanceModel.FailKind.TIMEOUT || kind == MemoryMaintenanceModel.FailKind.CANCELLED ||
                        kind == MemoryMaintenanceModel.FailKind.OTHER) {
                        // Transport errors are not proof that the service did not bill.
                        return markUnknown(loadState(), claim, lastError, calls)
                    }
                    if (!MemoryMaintenanceModel.isTransferable(kind)) break
                }
            }
        }
        val fresh = loadState()
        val attempts = fresh.consecutiveFailures + 1
        // Decided from the CLASSIFIED kind, never from the display text: the
        // reason carries a provider code (`401: …`), so string matching would
        // treat a credential failure as transient and retry it with backoff.
        val retryable = lastKind == MemoryMaintenanceModel.FailKind.SERVER ||
            lastKind == MemoryMaintenanceModel.FailKind.RATE_LIMIT
        // A definitive route failure is retried with backoff while attempts
        // remain; only an exhausted batch is parked. Parked route failures stay
        // releasable by the user's own actions (model/credential change).
        state = if (retryable && attempts < MemoryMaintenancePolicy.MAX_ATTEMPTS_PER_BATCH) {
            fresh.copy(claim = null, phase = "idle", consecutiveFailures = attempts,
                nextAttemptAtMs = clock() + MemoryMaintenancePolicy.backoffMs(attempts - 1),
                lastStatus = MemoryMaintenanceModel.STATUS_FAILED, lastError = lastError.take(400))
        } else {
            park(fresh.copy(claim = null, phase = "idle", consecutiveFailures = attempts),
                claim.sourceHashes, lastError, true)
        }
        saveState(state)
        return Outcome(state.lastStatus, state.lastError, modelCalls = calls)
    }

    private fun day(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(clock()))

    private fun park(state: MemoryMaintenanceModel.State, hashes: Map<String, String>, reason: String,
                     releaseOnRouteChange: Boolean): MemoryMaintenanceModel.State = state.copy(
        parkedHashes = state.parkedHashes + hashes,
        parked = state.parked.filterNot { it.sourceName in hashes } + hashes.map { (n, h) ->
            MemoryMaintenanceModel.Parked(n, h, reason, routeRevision = state.routeRevision,
                releaseOnRouteChange = releaseOnRouteChange)
        }, lastStatus = MemoryMaintenanceModel.STATUS_FAILED, lastError = reason.take(400),
    )

    private fun storageBlocked(state: MemoryMaintenanceModel.State, reason: String): Outcome {
        saveState(state.copy(phase = "blocked", storageHealth = "blocked", lastStatus = "blocked", lastError = reason))
        return Outcome("blocked", reason)
    }

    private fun markUnknown(state: MemoryMaintenanceModel.State, claim: MemoryMaintenanceModel.Claim,
                            reason: String, calls: Int): Outcome {
        val honest = if (reason.startsWith("outcome_unknown")) reason else "outcome_unknown: $reason"
        val next = markDisposition(park(state, claim.sourceHashes, honest, false), claim,
            MemoryMaintenanceModel.DISPOSITION_UNKNOWN, listOf(honest)).copy(claim = null, phase = "idle")
        saveState(next)
        return Outcome(next.lastStatus, next.lastError, modelCalls = calls)
    }

    private fun markDisposition(state: MemoryMaintenanceModel.State, claim: MemoryMaintenanceModel.Claim,
                                disposition: String, reasons: List<String>): MemoryMaintenanceModel.State {
        val sources = state.sources.associateBy { it.name }.toMutableMap()
        claim.sourceHashes.forEach { (name, hash) -> sources[name] = MemoryMaintenanceModel.SourceState(
            name, observedHash = hash, versionHash = hash, disposition = disposition,
            attemptId = claim.attemptId, reasons = reasons,
        ) }
        return state.copy(sources = sources.values.sortedBy { it.name },
            lastStatus = statusForDisposition(disposition),
            lastError = reasons.joinToString().take(400), lastCheckedAtMs = clock())
    }

    /**
     * The RUN status vocabulary stays what the existing status row and its
     * tests already speak ("failed" for an unusable answer); the exact reason
     * is a per-source disposition, readable from [snapshot] and carried in the
     * error text. That keeps "运行阶段 / 源处置 / 存储健康" separated instead of
     * overloading one string.
     */
    private fun statusForDisposition(disposition: String): String = when (disposition) {
        MemoryMaintenanceModel.STATUS_PUBLISHED -> MemoryMaintenanceModel.STATUS_PUBLISHED
        MemoryMaintenanceModel.DISPOSITION_CHECKED -> MemoryMaintenanceModel.DISPOSITION_CHECKED
        MemoryMaintenanceModel.DISPOSITION_PARTIAL -> MemoryMaintenanceModel.DISPOSITION_PARTIAL
        else -> MemoryMaintenanceModel.STATUS_FAILED
    }

    /** Resume a paid answer locally: NEVER calls provider or replays usage. */
    private fun resumeReceipt(receipt: MemoryMaintenanceReceiptStore.Receipt, calls: Int): Outcome {
        val claim = receipt.claim
        var state = loadState()
        try {
            val previous = documentText()
            val parsed = MemoryRollupDocument.parse(previous)
            val commit = parsed.commits.firstOrNull { it.attemptId == claim.attemptId }
            if (commit != null) {
                state = MemoryMaintenanceModel.afterCommit(state, commit)
                saveState(state)
                receipts.finish(receipt)
                return Outcome(commit.disposition, publishedRules = commit.acceptedCount, modelCalls = calls)
            }
            val observations = observe()
            val fence = MemoryMaintenanceModel.publishFence(claim, state, availableEntryIds(), liveConsentEnabled(), liveConfiguration())
            val stale = MemoryMaintenanceModel.staleSources(claim, state, observations)
            if (fence != null || stale.isNotEmpty()) {
                val reason = fence ?: "source changed while the batch ran: ${stale.joinToString()}"
                state = markDisposition(park(state, claim.sourceHashes, reason, false), claim, "blocked", listOf(reason))
                    .copy(claim = null, phase = "idle")
                saveState(state)
                receipts.finish(receipt)
                return Outcome(MemoryMaintenanceModel.STATUS_FAILED, reason, modelCalls = calls)
            }
            val attemptedReceipt = receipt.copy(policyVersion = MemoryMaintenanceModel.POLICY_VERSION)
            val batch = batchForClaim(claim, observations)
            val validation = if (receipt.answer.truncated) MemoryMaintenanceModel.Validation.Rejected(
                MemoryMaintenanceModel.RejectReason.NOT_JSON, "incomplete answer",
            ) else MemoryMaintenanceModel.validate(receipt.answer.text, batch)
            if (validation is MemoryMaintenanceModel.Validation.Rejected) {
                // A cut answer must not be reported as a JSON problem: the
                // parser is innocent, the output ceiling ran out.
                val reason = if (receipt.answer.truncated) {
                    "${MemoryMaintenanceModel.REASON_OUTPUT_CEILING}: the model stopped at the " +
                        "${MemoryMaintenancePolicy.MAX_OUTPUT_TOKENS}-token ceiling before finishing its answer"
                } else {
                    "${validation.reason}: ${validation.detail}"
                }
                // [maint-shard-1205] A cut answer means "this batch was too big",
                // not "this source is unusable". Record a split plan and stop
                // this cycle: the next cycle sends the first slice, and each
                // slice publishes on its own. The old behaviour parked the bytes
                // until the user edited the file — forever, because the same
                // bytes get cut again.
                val split = if (receipt.answer.truncated) {
                    planShardAfterTruncation(claim, batch, state)
                } else null
                if (split != null) {
                    saveState(split)
                    // [maint-shard-1205] The cut answer must be DISCARDED, not kept
                    // for local revalidation: a kept receipt is resumed before any
                    // new call, so every later cycle would re-read this same
                    // truncated text and re-plan the split forever (the source
                    // would never actually be sent as shards).
                    receipts.finish(receipt)
                    log("answer cut at the output ceiling; split ${claim.sources} " +
                        "into ${split.shards[claim.sources.first()]?.totalEntries ?: 0} entries per " +
                        "${split.shards[claim.sources.first()]?.perShard ?: 0}")
                    return Outcome(MemoryMaintenanceModel.STATUS_ACCUMULATING,
                        "answer cut at the output ceiling; source split into smaller pieces", modelCalls = calls)
                }
                state = markDisposition(park(state, claim.sourceHashes, reason, false), claim,
                    MemoryMaintenanceModel.DISPOSITION_INVALID, listOf(reason)).copy(claim = null, phase = "blocked")
                saveState(state)
                receipts.save(attemptedReceipt)
                // Keep the raw answer OPEN for local-only policy revalidation. No new bill.
                return Outcome(state.lastStatus, reason, modelCalls = calls)
            }
            validation as MemoryMaintenanceModel.Validation.Accepted
            val existingIds = MemoryMaintenanceModel.documentRuleIds(previous)
            val newRules = validation.rules.filterNot { it.id in existingIds }
            val section = if (newRules.isEmpty()) "" else MemoryMaintenanceModel.renderSection(newRules,
                "batch-${claim.attemptId}", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(clock())), claim.sources.size)
            if (section.toByteArray(Charsets.UTF_8).size > MemoryMaintenancePolicy.MAX_RULES_BYTES) {
                val reason = "OVER_BUDGET: final rendered section exceeds UTF-8 hard budget"
                state = markDisposition(park(state, claim.sourceHashes, reason, false), claim, "invalid_output", listOf(reason))
                    .copy(claim = null, phase = "blocked")
                saveState(state)
                return Outcome(state.lastStatus, reason, modelCalls = calls)
            }
            val provenance = org.json.JSONArray()
            for (rule in validation.rules) provenance.put(org.json.JSONObject().apply {
                put("ruleId", rule.id); put("policyVersion", MemoryMaintenanceModel.POLICY_VERSION)
                put("modelEntryId", receipt.answer.actualEntryId); put("modelId", receipt.answer.actualModelId)
                put("evidenceCheck", "quote_present_not_entailment_or_authorization")
                put("evidence", org.json.JSONArray().apply { rule.evidence.forEach { e ->
                    put(org.json.JSONObject().apply {
                        put("sourceName", e.sourceName); put("sourceHash", e.sourceHash)
                        put("quote", e.quote); put("offset", e.offset)
                    })
                } })
            })
            // A clean last slice cannot erase rejected evidence in an earlier
            // slice of these same bytes. Carry that incompleteness into the
            // final checkpoint so neither the date ledger nor restart says done.
            val earlierFailures = if (claim.shardSource.isNotEmpty() &&
                MemoryMaintenanceModel.shardIsLast(claim)) parsed.commits.filter {
                it.isShard && it.shardSource == claim.shardSource &&
                    it.sourceHashes[claim.shardSource] == claim.sourceHashes[claim.shardSource] &&
                    it.shardTo <= claim.shardFrom && it.disposition == MemoryMaintenanceModel.DISPOSITION_PARTIAL
            } else emptyList()
            val rejected = earlierFailures.flatMap { it.reasons } + validation.rejected
            val disposition = if (earlierFailures.isNotEmpty()) MemoryMaintenanceModel.DISPOSITION_PARTIAL
                else validation.disposition
            val nextCommit = MemoryRollupDocument.VersionCommit(claim.attemptId, claim.generation + 1, clock(),
                claim.sourceHashes, disposition, validation.rules.size,
                validation.rejected.size + earlierFailures.sumOf { it.rejectedCount },
                rejected, provenance.toString(),
                shardSource = claim.shardSource, shardFrom = claim.shardFrom,
                shardTo = claim.shardTo, shardTotal = claim.shardTotal)
            // Source/generation/config/consent fence immediately before commit.
            val fresh = loadState()
            val finalFence = MemoryMaintenanceModel.publishFence(claim, fresh, availableEntryIds(), liveConsentEnabled(), liveConfiguration())
            if (finalFence != null || MemoryMaintenanceModel.staleSources(claim, fresh, observe()).isNotEmpty()) {
                val reason = finalFence ?: "source changed at publication fence"
                state = markDisposition(park(fresh, claim.sourceHashes, reason, false), claim, "blocked", listOf(reason)).copy(claim = null)
                saveState(state); receipts.finish(receipt)
                return Outcome(MemoryMaintenanceModel.STATUS_FAILED, reason, modelCalls = calls)
            }
            atomicWrite(File(memoryDir, MemoryRollupEngine.ROLLUP_FILE), MemoryRollupDocument.withCommit(previous, nextCommit, section))
            state = MemoryMaintenanceModel.afterCommit(fresh, nextCommit)
            saveState(state)
            receipts.finish(receipt)
            log("published ${newRules.size} new rule(s); disposition=${validation.disposition}")
            return Outcome(state.lastStatus, state.lastError, validation.rules.size, calls)
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (_: Exception) {
            // A receipt already exists. All further work is local, even if this
            // failure follows the document commit but precedes state update.
            val fresh = loadState()
            state = park(fresh, claim.sourceHashes, "could not publish MEMORY-ROLLUP.md; paid answer retained for local retry", false)
                .copy(claim = null, phase = "publish_pending", storageHealth = "write_failed",
                    consecutiveFailures = fresh.consecutiveFailures + 1,
                    nextAttemptAtMs = clock() + MemoryMaintenancePolicy.backoffMs(fresh.consecutiveFailures))
            saveState(state)
            return Outcome(state.lastStatus, state.lastError, modelCalls = calls)
        }
    }

    /** The exact persisted claim range drives BOTH the prompt and quote validation. */
    private fun batchForClaim(
        claim: MemoryMaintenanceModel.Claim,
        observations: List<MemoryMaintenanceModel.SourceObservation>,
    ): List<MemoryMaintenanceModel.SourceObservation> = observations.filter { it.name in claim.sources }.map { src ->
        if (claim.shardSource.isEmpty()) src else {
            require(src.name == claim.shardSource)
            val entries = MemoryRollupEngine.distillableEntries(MemoryRollupEngine.extractEntries(src.text))
            require(entries.size == claim.shardTotal && claim.shardFrom >= 0 &&
                claim.shardTo > claim.shardFrom && claim.shardTo <= entries.size)
            val shard = requireNotNull(MemoryShardPlan.at(src.name, src.hash, entries,
                claim.shardFrom, claim.shardTo - claim.shardFrom))
            src.copy(text = shard.text, entries = shard.entries, bytes = shard.text.toByteArray(Charsets.UTF_8).size.toLong())
        }
    }

    /** A further cut shrinks THIS range without rewinding already committed entries. */
    private fun planShardAfterTruncation(
        claim: MemoryMaintenanceModel.Claim,
        batch: List<MemoryMaintenanceModel.SourceObservation>,
        state: MemoryMaintenanceModel.State,
    ): MemoryMaintenanceModel.State? {
        var next = state
        var planned = false
        for (src in batch) {
            val size = if (claim.shardSource.isNotEmpty()) {
                MemoryShardPlan.smallerThan(claim.shardTo - claim.shardFrom) ?: continue
            } else {
                if (!MemoryShardPlan.canSplit(src.entries)) continue
                MemoryShardPlan.ENTRIES_PER_SHARD
            }
            next = MemoryMaintenanceModel.advanceShard(next, src.name, src.hash,
                nextEntry = if (claim.shardSource.isEmpty()) 0 else claim.shardFrom,
                total = if (claim.shardSource.isEmpty()) src.entries else claim.shardTotal, perShard = size)
            planned = true
        }
        return next.takeIf { planned }?.copy(claim = null, phase = "yielded",
            nextAttemptAtMs = clock() + MemoryMaintenanceCoordinator.YIELD_MS,
            lastStatus = MemoryMaintenanceModel.STATUS_ACCUMULATING,
            lastError = "answer cut at the output ceiling; splitting into smaller pieces")
    }

    /**
     * [maint-shard-1205] The shard batch to send right now, if any source has an
     * unfinished split for its CURRENT bytes.
     *
     * A shard is deliberately sent even when the pending set is below every
     * batch threshold: it is the remainder of a batch that was already paid for,
     * and leaving it waiting would keep the source half-distilled for up to a
     * day.
     */
    private fun shardClaimFor(
        observations: List<MemoryMaintenanceModel.SourceObservation>,
        state: MemoryMaintenanceModel.State,
        modelEntryId: String,
    ): MemoryMaintenanceModel.Claim? {
        for (src in observations) {
            if (!MemoryMaintenanceModel.needsAutomaticSend(src, state)) continue
            val progress = MemoryMaintenanceModel.shardInProgress(state, src.name, src.hash) ?: continue
            val entries = MemoryRollupEngine.distillableEntries(MemoryRollupEngine.extractEntries(src.text))
            val shard = MemoryShardPlan.at(src.name, src.hash, entries, progress.nextEntry, progress.perShard) ?: continue
            return MemoryMaintenanceModel.formShardClaim(state, modelEntryId, clock(), shard)
        }
        return null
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

    /** Manual requests share every recovery, consent and spend boundary. */
    suspend fun runManual(): Outcome = lock.withLock { runCycleLocked(manual = true) }
}
