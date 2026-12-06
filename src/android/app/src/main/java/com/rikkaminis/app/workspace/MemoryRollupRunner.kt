package com.rikkaminis.app.workspace

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Executes ONE manual memory-rollup pass, on demand.
 *
 * This is the only distillation path: the app no longer runs a maintenance
 * loop, so nothing here schedules itself, retries in the background or spends
 * a model call. The agent (or a test) asks for it explicitly, it reads one
 * completed daily log, appends the distilled section and writes a whole-source
 * `published` record for exactly those bytes.
 *
 * Concurrency and crash safety come from [MemoryRollupFileIo]: one lock around
 * read → decide → write, and a sibling-temp replacement instead of an append.
 *
 * The source log is never modified.
 */
class MemoryRollupRunner(
    private val memoryDir: File,
    clock: () -> Date = { Date() },
) {
    companion object {
        private const val TAG = "MemoryRollupRunner"
        const val DEFAULT_FILE_NAME = MemoryRollupEngine.ROLLUP_FILE
    }

    private val now: () -> Date = clock

    enum class Outcome {
        /** Rollup written for the selected daily log. */
        ROLLED_UP,

        /** The selected log is already covered by a complete record (idempotent). */
        SKIPPED_ALREADY,

        /** No daily log file to roll up (no logs, all distilled). */
        NO_LOG_YESTERDAY,

        /** Log existed but nothing in it qualified as a stable rule. */
        NOTHING_TO_DISTILL,

        /**
         * The document exists but its version block cannot be decoded. Refusing
         * is the only safe answer: rewriting it would erase the only proof of
         * what was already distilled.
         */
        LEDGER_DAMAGED,

        /** I/O failure reading or writing. */
        ERROR,
    }

    /**
     * Roll up one daily log. When [dateStr] is null (the common agent path),
     * pick the largest `yyyy-MM-dd.md` file that is not yet covered and that
     * actually contains distillable entries — not just "yesterday", so a missed
     * old log stays reachable. An explicit date bypasses the picker.
     */
    fun runOnce(dateStr: String? = null): Outcome {
        return try {
            val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            MemoryRollupFileIo.transaction {
                val resolvedDate: String = if (dateStr != null) dateStr
                else pickLargestEligibleDate(dateFmt) ?: return@transaction Outcome.NO_LOG_YESTERDAY

                val logFile = File(memoryDir, "$resolvedDate.md")
                if (!logFile.exists() || logFile.length() == 0L) {
                    Log.i(TAG, "no daily log for $resolvedDate — nothing to roll up")
                    return@transaction Outcome.NO_LOG_YESTERDAY
                }
                if (!MemoryRollupEngine.isPastDailyLog(logFile.name, logFile.length(), dateFmt.format(now()))) {
                    return@transaction Outcome.NO_LOG_YESTERDAY
                }

                val rollupFile = File(memoryDir, MemoryRollupEngine.ROLLUP_FILE)
                val existing = if (rollupFile.exists()) rollupFile.readText() else ""
                if (existing.isNotBlank() && !MemoryRollupDocument.parse(existing).versionsHealthy) {
                    Log.i(TAG, "rollup version ledger is unreadable — refusing to rewrite it")
                    return@transaction Outcome.LEDGER_DAMAGED
                }

                val logText = logFile.readText()
                val hash = MemoryRuleIdentity.hashOf(logText)
                val decision = MemoryRollupDocument.versionDecision(existing, logFile.name, hash)
                // A COMPLETE record for these exact bytes, or a legacy heading
                // (no exact record at all) means the rules are already there.
                // A leftover `partial` / `invalid_output` / `sharded` record is
                // NOT completion: a manual run is the user's explicit decision,
                // so it settles those bytes instead of silently skipping.
                if (decision.complete || decision.disposition == "legacy_covered") {
                    Log.i(TAG, "$resolvedDate already handled (${decision.disposition}) — skip")
                    return@transaction Outcome.SKIPPED_ALREADY
                }

                val entries = MemoryRollupEngine.extractEntries(logText)
                val stableEntries = MemoryRollupEngine.distillableEntries(entries)
                if (stableEntries.isEmpty()) {
                    Log.i(TAG, "$resolvedDate.md had no distillable rules (${entries.size} entries, all transient)")
                    return@transaction Outcome.NOTHING_TO_DISTILL
                }

                // Date coverage says nothing about rules added by a source edit.
                // Compare the same whole-rule identities used by retrieval/injection,
                // retaining existing bytes and appending only the missing entries.
                val existingIds = MemoryRuleProjection.parse(existing).mapTo(hashSetOf()) { it.id }
                val missingEntries = stableEntries.filter { entry ->
                    MemoryRuleProjection.parse(MemoryRollupEngine.entryToBullet(entry))
                        .any { it.id !in existingIds }
                }
                val generatedAt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(now())
                val section = MemoryRollupEngine.buildRollupText(resolvedDate, missingEntries, generatedAt)
                val next = MemoryRollupDocument.withManualCompletion(
                    existing, resolvedDate, hash, now().time,
                    section = section.takeIf { it.isNotEmpty() },
                )
                MemoryRollupFileIo.writeText(rollupFile, next)
                Log.i(
                    TAG,
                    "rolled up $resolvedDate.md → ${MemoryRollupEngine.ROLLUP_FILE} " +
                        "(${missingEntries.size}/${stableEntries.size} stable entries added, sectionAdded=${section.isNotEmpty()})",
                )
                Outcome.ROLLED_UP
            }
        } catch (t: Throwable) {
            Log.e(TAG, "rollup failed", t)
            Outcome.ERROR
        }
    }

    /**
     * Choose the daily log to roll up when no explicit date was given.
     * Excludes today (the current day is still being written). Ordered by
     * "biggest, oldest first": among eligible files (existing, non-empty,
     * not yet covered, with at least one distillable entry) the largest wins;
     * ties break to the oldest. Returns null when nothing qualifies.
     */
    private fun pickLargestEligibleDate(dateFmt: SimpleDateFormat): String? {
        val rollupFile = File(memoryDir, MemoryRollupEngine.ROLLUP_FILE)
        val rollupContent =
            if (rollupFile.exists()) runCatching { rollupFile.readText() }.getOrDefault("") else ""
        val todayStr = dateFmt.format(now())
        val files: Array<File>? = memoryDir.listFiles { f -> f.isFile && f.name.endsWith(".md") }
        if (files.isNullOrEmpty()) return null

        val eligible = files
            .mapNotNull { f ->
                // [dv15-A4] Candidacy judged by the shared predicate — the same
                // one the prompt-side size hint uses (MemoryRepository
                // .dailyLogSizes), so the two cannot drift.
                // [dv28-A3] The content dimension is part of that predicate too,
                // so this picker does not extract/classify on its own.
                if (!MemoryRollupEngine.isRollupCandidate(
                        f.name,
                        f.length(),
                        todayStr,
                        rollupContent,
                    ) { runCatching { f.readText() }.getOrNull() }
                ) {
                    return@mapNotNull null
                }
                f to f.name.removeSuffix(".md")
            }
            .sortedWith(compareByDescending<Pair<File, String>> { it.first.length() }.thenBy { it.second })

        if (eligible.isNotEmpty()) return eligible.first().second

        // If no eligible log remains, select the largest non-empty old log so
        // callers still receive SKIPPED_ALREADY or NOTHING_TO_DISTILL rather
        // than a misleading "no log" result.
        return files
            .mapNotNull { f ->
                if (!MemoryRollupEngine.isPastDailyLog(f.name, f.length(), todayStr)) {
                    return@mapNotNull null
                }
                f to f.name.removeSuffix(".md")
            }
            .sortedWith(compareByDescending<Pair<File, String>> { it.first.length() }.thenBy { it.second })
            .firstOrNull()
            ?.second
    }
}
