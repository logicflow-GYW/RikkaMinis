package com.rikkaminis.app.workspace

/**
 * [memory-maintenance-batch-1203] Trigger policy for automatic daily-log
 * maintenance.
 *
 * The product rule (agreed with the user) is: a daily-log write only registers
 * a *local* change; model work happens when the accumulated change reaches a
 * batch. Three conditions race, first one wins:
 *
 *  - entry threshold (distillable entries),
 *  - UTF-8 byte threshold,
 *  - maximum wait since the batch first became non-empty.
 *
 * The numbers are internal defaults derived from the real corpus (126 logs;
 * entries median 24.5 / p90 50; bytes median 47 KB), so a typical log crosses
 * the entry threshold on its own and a quiet day still gets distilled within a
 * day. They are NOT user knobs: a knob per threshold would be four more
 * surfaces to test for no behavioural gain.
 *
 * Everything here is pure (no clock, no I/O) so the trigger contract can be
 * pinned on the JVM. [MemoryMaintenancePlanner] supplies the clock.
 */
object MemoryMaintenancePolicy {

    // ── Batch formation ──────────────────────────────────────────────────

    /** Distillable entries accumulated before a batch is worth a model call. */
    const val TRIGGER_ENTRIES = 20

    /** UTF-8 bytes accumulated before a batch is worth a model call. */
    const val TRIGGER_BYTES = 16 * 1024

    /** Longest a non-empty pending set may wait before it is forced through. */
    const val MAX_WAIT_MS = 24L * 60L * 60L * 1000L

    // ── Bounded batch ────────────────────────────────────────────────────

    /**
     * Hard caps on ONE batch. A 274 KB log (the corpus max) is split into
     * sub-batches rather than sent whole: the sub-batches belong to the SAME
     * generation and publish once, so a split never yields several independent
     * rule sections for one maintenance cycle.
     */
    const val BATCH_MAX_ENTRIES = 200
    const val BATCH_MAX_BYTES = 128 * 1024

    /** Sources per batch — a bound on the prompt's source table, not on bytes. */
    const val BATCH_MAX_SOURCES = 8

    // ── Failure handling ─────────────────────────────────────────────────

    /** Backoff after a retryable failure: 5 min, 15 min, 60 min, then stay. */
    val BACKOFF_MS = longArrayOf(5 * 60_000L, 15 * 60_000L, 60 * 60_000L)

    /** Attempts per batch before it is parked as failed (old rules stay live). */
    const val MAX_ATTEMPTS_PER_BATCH = 3

    /** Attempts per model within one batch (primary once, each fallback once). */
    const val MAX_ATTEMPTS_PER_MODEL = 1

    /** Rules a single batch may publish. */
    const val MAX_RULES_PER_BATCH = 60

    /** Characters per published rule (a rule is a line, not an essay). */
    const val MAX_RULE_CHARS = 400

    /** UTF-8 bytes the published rules body may add in one batch. */
    const val MAX_RULES_BYTES = 8 * 1024

    // ── Budget ───────────────────────────────────────────────────────────

    /**
     * Output tokens requested per model call.
     *
     * [maintenance-ux-1203] This was 1600, and it silently broke every call to
     * a reasoning model: the real answer is a small JSON object (~300 tokens),
     * but the model's thinking is billed against the SAME ceiling, so a
     * reasoning model spent all 1600 on thoughts and emitted
     * `finish_reason=length` with ZERO characters of content. Observed twice on
     * this device (2026-12-03 19:42 and 19:48, `contentLen=0`, reasoning 4867
     * and 13391 chars) — validation then reported `not_json`, which pointed at
     * the parser instead of at the budget.
     *
     * 8192 leaves room for a few thousand thinking tokens plus the JSON. The
     * observed worst case on this device was 3231 reasoning tokens for one
     * batch, so 4096 would still have left the answer almost no room — the
     * ceiling has to cover thoughts AND rules. It is still a CEILING, not a
     * reservation: a model that stops earlier costs what it used.
     * Combined with the explicit truncation check in
     * [MemoryMaintenanceHost.callModel], a model that exhausts even this is now
     * reported as "hit the output ceiling" instead of "no JSON object".
     */
    const val MAX_OUTPUT_TOKENS = 8192

    /** Wall-clock deadline for one model call. */
    const val CALL_DEADLINE_MS = 120_000L

    /** Model calls allowed per calendar day (all models, all batches). */
    const val MAX_CALLS_PER_DAY = 24

    /** Backoff delay for the [attempt]-th consecutive failure (0-based). */
    fun backoffMs(attempt: Int): Long {
        if (attempt < 0) return BACKOFF_MS[0]
        return BACKOFF_MS[attempt.coerceAtMost(BACKOFF_MS.size - 1)]
    }

    /**
     * Why a batch is (or is not) due. The reason travels into the UI status
     * row and the log, so "waiting" is never a silent state.
     */
    enum class Trigger {
        /** AI outbound is off — nothing accumulates against a model. */
        DISABLED,

        /** A batch is already in flight; a second trigger must not start one. */
        BUSY,

        /** No pending change. */
        NOTHING_PENDING,

        /** Pending, but under every threshold and still inside the wait window. */
        ACCUMULATING,

        /** A previous failure's backoff has not elapsed. */
        BACKOFF,

        /** Today's call budget is spent. */
        BUDGET_EXHAUSTED,

        /** A batch is due now. */
        DUE,
    }

    /**
     * Decide whether a batch is due.
     *
     * @param pendingEntries distillable entries accumulated since the last
     *   successful publish
     * @param pendingBytes their UTF-8 size
     * @param pendingSinceMs when the pending set first became non-empty
     * @param inFlight whether a batch holds the claim
     * @param nextAttemptAtMs earliest retry time after failures (0 = now)
     * @param callsToday model calls already spent today
     */
    fun decide(
        enabled: Boolean,
        pendingEntries: Int,
        pendingBytes: Long,
        pendingSinceMs: Long,
        nowMs: Long,
        inFlight: Boolean,
        nextAttemptAtMs: Long,
        callsToday: Int,
    ): Trigger {
        if (!enabled) return Trigger.DISABLED
        if (inFlight) return Trigger.BUSY
        if (pendingEntries <= 0 && pendingBytes <= 0L) return Trigger.NOTHING_PENDING
        if (nowMs < nextAttemptAtMs) return Trigger.BACKOFF
        val waited = nowMs - pendingSinceMs
        val due = pendingEntries >= TRIGGER_ENTRIES ||
            pendingBytes >= TRIGGER_BYTES ||
            waited >= MAX_WAIT_MS
        if (!due) return Trigger.ACCUMULATING
        if (callsToday >= MAX_CALLS_PER_DAY) return Trigger.BUDGET_EXHAUSTED
        return Trigger.DUE
    }

    /**
     * Split [sources] (already ordered oldest-first) into the sources that fit
     * one batch.
     *
     * [premerge-1203] The byte cap is STRICT, including for a single source.
     * This used to take an oversized source anyway ("refusing it would leave
     * the largest logs unmaintained") — but the cap is not a preference, it is
     * the promise that a batch's prompt stays bounded: a 140 KB CJK log became
     * a 422 KB prompt, i.e. 3.3× the declared limit, on a phone, on the user's
     * bill. Splitting a log is a separate feature this batch does not have, so
     * the honest answer is to return an EMPTY batch and let the caller park the
     * source as un-sendable (fail closed) instead of silently overshooting.
     *
     * A source exactly at the cap fits; one byte over does not.
     */
    fun takeBatch(sources: List<SourceSize>): List<SourceSize> {
        if (sources.isEmpty()) return emptyList()
        val out = ArrayList<SourceSize>(minOf(sources.size, BATCH_MAX_SOURCES))
        var bytes = 0L
        var entries = 0
        for (s in sources) {
            if (out.size >= BATCH_MAX_SOURCES) break
            if (bytes + s.bytes > BATCH_MAX_BYTES) break
            if (entries + s.entries > BATCH_MAX_ENTRIES) break
            out.add(s)
            bytes += s.bytes
            entries += s.entries
        }
        return out
    }

    /** Whether one source can ever be sent in a single batch (see [takeBatch]). */
    fun fitsOneBatch(source: SourceSize): Boolean =
        source.bytes <= BATCH_MAX_BYTES && source.entries <= BATCH_MAX_ENTRIES

    /** A source's contribution to the batch budget. */
    data class SourceSize(val name: String, val bytes: Long, val entries: Int)
}
