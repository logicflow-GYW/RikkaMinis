package com.rikkaminis.app.data.repository

import android.util.Log
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.workspace.MemoryRuleProjection
import com.rikkaminis.app.workspace.MemoryRuleSearch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * [memory-hot-path-1205] Whether the ledger alone proves a source needs no
 * read. A version record carries the time its source bytes were observed as
 * `committedAtMs`; a source last written BEFORE that record cannot hold
 * content observed after it. Only a COMPLETE disposition is cover — a
 * partial/invalid record is still pending work, and the NEWEST record decides,
 * so an older complete cover cannot override a newer partial one. [marginMs]
 * keeps equal or rounded timestamps on the READ side: skipping a pending log
 * loses the only chance to distil it, one extra read loses nothing.
 */
fun ledgerProvesSettled(
    versionsHealthy: Boolean,
    newestRecord: com.rikkaminis.app.workspace.MemoryRollupDocument.VersionCommit?,
    fileModifiedMs: Long,
    marginMs: Long = 1_000L,
): Boolean = versionsHealthy && newestRecord != null &&
    com.rikkaminis.app.workspace.MemoryRollupDocument.VersionDecision(newestRecord.disposition).complete &&
    newestRecord.committedAtMs - fileModifiedMs > marginMs

/**
 * The newest version record for each source name, complete or not: the newest
 * one is the only evidence allowed to speak for that name. One pass, so the
 * per-file check is a map lookup rather than a scan of the ledger.
 */
private fun newestRecordsByName(
    commits: List<com.rikkaminis.app.workspace.MemoryRollupDocument.VersionCommit>,
): Map<String, com.rikkaminis.app.workspace.MemoryRollupDocument.VersionCommit> {
    val latest = HashMap<String, com.rikkaminis.app.workspace.MemoryRollupDocument.VersionCommit>()
    for (commit in commits) {
        for (source in commit.sourceHashes.keys) latest[source] = commit
    }
    return latest
}

/**
 * Manages the memory directory (`minis-global/memory/`).
 * Mirrors iOS memory system:
 *   - GLOBAL.md: user-owned for agent — edit only after the user approves a proposal
 *   - YYYY-MM-DD.md: daily logs with timestamped entries, agent writes via memory_write
 *   - memory_get: fuzzy keyword search across files
 *   - loadGlobalMemoryFragment() / loadRecentDailyMemoryFragment(): emit
 *     two separate text blocks for the system prompt (mirrors iOS exactly)
 */
class MemoryRepository(
    private val memoryDir: File,
    /**
     * [memory-hot-path-1205] The single place source bytes enter the daily-log
     * walk. Defaulted so every existing call site is unchanged; a test can pass
     * a counting reader and prove a settled log is never opened.
     */
    private val readDailyLog: (File) -> ByteArray = { file -> file.readBytes() },
) {

    companion object {
        private const val TAG = "MemoryRepository"
        private const val GLOBAL_FILE = "GLOBAL.md"
        // Rollup product file, living next to GLOBAL.md. Never treated as a
        // user-editable daily log; it is a distilled index owned by the
        // memory_rollup tool (see MemoryRollupEngine.ROLLUP_FILE).
        private const val ROLLUP_FILE =
            com.rikkaminis.app.workspace.MemoryRollupEngine.ROLLUP_FILE
        // [FIX-6 / F-224] Persona file, also living in this directory
        // (SoulStore.fileLocation → <filesDir>/minis-global/memory/SOUL.md).
        // Like ROLLUP_FILE it is NOT a user-editable daily log: it must stay
        // out of the settings list and out of memory_get, and deleteFile must
        // refuse it. Single-sourced from SoulStore rather than re-spelled, for
        // the same reason ROLLUP_FILE above references MemoryRollupEngine.
        private const val SOUL_FILE = com.rikkaminis.app.agent.SoulStore.FILE_NAME
        // [feat/chat-tuning-panel-b] MAX_INJECT_LINES → user-tunable
        // (AgentRuntimeLimitsPrefs.memoryInjectLines(), default 200).
        // [fix/send-prompt-bloat] Byte ceiling on the MEMORY-ROLLUP.md system-
        // prompt injection. The rollup grows monotonically with every
        // memory_rollup run (it reached 227 KB / ~1.6 K lines on 2026-08-27),
        // and `buildSystemPrompt()` previously injected it VERBATIM with no
        // cap on every send/retry — blowing up the fixed prompt prefix by tens
        // of thousands of tokens and making each send slower + costlier as the
        // file grows. Counterpart of MAX_INJECT_LINES (daily logs) and
        // MAX_OUTPUT_BYTES (memory_get). 12 KB ≈ 4 K CJK chars ≈ 4 K tokens.
        // [12-04 whole-entry view] The cap is now spent on COMPLETE rules
        // selected by stable document-group round-robin (MemoryRuleProjection),
        // never on a byte suffix: the old tail slice started mid-sentence and
        // let the newest batch monopolise the window.
        // [feat/chat-tuning-panel-b] MAX_ROLLUP_INJECT_BYTES → user-tunable
        // (AgentRuntimeLimitsPrefs.memoryRollupInjectKb(), default 12 KB).
        // memory_get full-dump (no keywords): cap at 500 lines — matches iOS
        // `maxTotalLines = 500` in AIChatViewModel+MemoryTools.swift.
        private const val MAX_DUMP_LINES = 500
        // memory_get keyword search: cap at 60 lines. iOS caps at 60 *entries*
        // (timestamp-delimited memory_write blocks); Android's keyword search
        // is line-based with ±2 context windows, so we keep the same algorithm
        // and align on the 60 magnitude as the line budget.
        // [feat/chat-tuning-panel-b] MAX_SEARCH_LINES → user-tunable
        // (AgentRuntimeLimitsPrefs.memorySearchLines(), default 60).
        // [feat/chat-tuning-panel-b] MAX_LOOKBACK_DAYS → user-tunable
        // (AgentRuntimeLimitsPrefs.memoryLookbackDays(), default 30).
        private const val MAX_RECENT_FILES = 3
        // [T-memory-get-truncate-android] Hard byte ceiling on memory_get
        // output. Line caps alone (MAX_DUMP_LINES / MAX_SEARCH_LINES) don't
        // bound bandwidth when a single matched line is itself huge — TG
        // 37452 hit a 70KB single-call result that froze the chat UI for
        // several seconds when expanded. 30KB is the comfort budget for
        // an agent tool result that needs to be both rendered AND fed
        // back into the next LLM call. Counted as UTF-8 bytes (matches
        // what the provider sees over the wire).
        private const val MAX_OUTPUT_BYTES = 30 * 1024  // 30 KB
        // The whole-rule selector must also pay for its final match/omission line.
        private const val ROLLUP_SEARCH_STATUS_BYTES = 128

        // Canonical daily-log entry marker — the same boundaries writeMemory
        // (`<!-- ts -->\ncontent\n\n`, appendText) and
        // MemoryRepository.revokeEntry/replaceEntryBody (:575/:614) rely on.
        private val TIMESTAMP_MARKER_LINE = Regex("""<!-- \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} -->[^\S\n]*\n""")

        /**
         * Newest-first line preview for an append-mode daily log [P1-append].
         * Entries live bottom-up on disk (writeMemory appends). Splits the
         * file into entries on the canonical timestamp markers (marker-less
         * files count as a single entry), reverses the ENTRY order — never
         * the lines within an entry, which is what per-line
         * `takeLast(n).reversed()` did and what mangled multi-line entries
         * line-by-line (sweep-1014 B9) — then takes the first [injectLines]
         * lines of the ordered text.
         *
         * Returns the preview text plus the total line count of the ordered
         * text, for the caller's "N more lines" continuation hint.
         */
        fun newestFirstPreview(content: String, injectLines: Int): Pair<String, Int> {
            val starts = TIMESTAMP_MARKER_LINE.findAll(content).map { it.range.first }.toList()
            val chunks = mutableListOf<String>()
            if (starts.isEmpty()) {
                chunks.add(content)
            } else {
                if (starts[0] > 0) chunks.add(content.substring(0, starts[0]))
                for ((i, s) in starts.withIndex()) {
                    val e = starts.getOrNull(i + 1) ?: content.length
                    chunks.add(content.substring(s, e))
                }
            }
            chunks.reverse()  // newest (bottom) first — entry-level reversal
            val ordered = chunks.joinToString("\n") { it.trim('\n') }
            val lines = ordered.lines()
            return Pair(lines.take(injectLines).joinToString("\n"), lines.size)
        }
    }

    init {
        memoryDir.mkdirs()
    }

    /** Expose the memory directory (used by the memory_rollup tool). */
    fun memoryDirectory(): File = memoryDir

    /**
     * [debt-1026 B5] Everything the system prompt needs about daily logs, from
     * ONE walk of [dailyLogSizes].
     *
     * [dailyLogSizeSummary] and [largestDailyLogBytes] each walked that list,
     * and the walk is not cheap: it reads MEMORY-ROLLUP.md in full plus EVERY
     * candidate daily log in full ([dv28-A3] — judging "still holds something
     * distillable" needs the content, not the byte length). The prompt
     * assembler called both, so every system-prompt build read the whole memory
     * directory twice and re-ran the rollup classification regexes twice over
     * the same bytes. Both fields are derived from a single walk here; the two
     * public accessors below are kept (other callers exist) and now delegate,
     * so their output is byte-identical to before.
     */
    data class DailyLogRollupMetrics(
        /** Same text [dailyLogSizeSummary] returns; null when nothing is pending. */
        val summary: String?,
        /** Same value [largestDailyLogBytes] returns; 0 when nothing is pending. */
        val largestBytes: Long,
    )

    fun dailyLogRollupMetrics(): DailyLogRollupMetrics {
        val sizes = dailyLogSizes()
        if (sizes.isEmpty()) return DailyLogRollupMetrics(null, 0L)  // F-9: maxOf on empty throws
        val total = sizes.sumOf { it.second }
        val largest = sizes.first()  // list is sorted by size desc — first IS largest
        return DailyLogRollupMetrics(
            summary = "largest daily log ${largest.first} (${formatFileSize(largest.second)}), " +
                "total ${sizes.size} logs ${formatFileSize(total)}",
            largestBytes = largest.second,
        )
    }

    /**
     * Compact per-file size summary of daily logs, used by the system prompt
     * to decide whether a memory_rollup is worth triggering. Returns the
     * largest daily log (name + size) plus the total, or null when empty.
     */
    fun dailyLogSizeSummary(): String? = dailyLogRollupMetrics().summary

    /**
     * Largest daily log size in bytes (0 when no daily logs exist). Used by
     * the system prompt to decide whether to suggest memory_rollup.
     */
    fun largestDailyLogBytes(): Long = dailyLogRollupMetrics().largestBytes

    private fun dailyLogSizes(): List<Pair<String, Long>> {
        // Read-only incomplete-source statistics, NOT permission to run a batch.
        // Partial/unknown remain incomplete even if an old heading names the date.
        // [dv28-A3] That predicate now also owns the content dimension ("does
        // the log still hold anything distillable"), which used to live only in
        // the executor — so a 60 KB log made entirely of in-flight notes was
        // named as the pending one and every memory_rollup answered
        // NOTHING_TO_DISTILL. The read below is the price of judging exactly
        // what the executor would do; it happens only for logs that already
        // passed the cheap dimensions (date shape / not yet distilled), and the
        // statistics stay read-only.
        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val rollupFile = File(memoryDir, ROLLUP_FILE)
        val rollupContent = rollupFile
            .takeIf { it.isFile }
            ?.let { runCatching { it.readText() }.getOrDefault("") }
            .orEmpty()
        // ONE parse for the whole walk: which names have an EXACT version record,
        // and whether the ledger can be trusted at all. A name with exact records
        // is decided by those records (so an edited log is new work and a partial
        // is not complete); a name with none keeps the shared rollup candidate
        // predicate, which the executor uses too — the hint and the tool must not
        // drift. A damaged ledger proves nothing, so every source stays eligible.
        val parsed = com.rikkaminis.app.workspace.MemoryRollupDocument.parse(rollupContent)
        val exactNames = parsed.commits.flatMap { it.sourceHashes.keys }.toSet()
        val newestRecord = newestRecordsByName(parsed.commits)
        // [memory-hot-path-1205] The ledger's own date headings, resolved once.
        // isRollupCandidate() answers "already covered by a heading, no exact
        // record" BEFORE it looks at content, so that answer is reachable here
        // from the parse we already did — without a read and without the
        // per-file re-parse the shared predicate would otherwise repeat.
        val coveredDates = parsed.ledgerDates.toSet()
        val allFiles = memoryDir.listFiles()
        var pastLogCount = 0
        var readCount = 0
        var settledSkipCount = 0
        var legacySkipCount = 0
        val candidates = allFiles
            ?.filter { it.isFile }
            ?.filter { file ->
                if (!com.rikkaminis.app.workspace.MemoryRollupEngine.isPastDailyLog(
                        file.name, file.length(), todayStr)) return@filter false
                pastLogCount++
                // [memory-hot-path-1205] A COMPLETE version record whose source
                // was written before that record's commit proves the log already
                // holds exactly what the ledger covered, so nothing below (hash,
                // candidate regexes, distillable entries) can change the answer.
                // Anything less falls through to the byte-for-byte old path.
                if (ledgerProvesSettled(parsed.versionsHealthy, newestRecord[file.name], file.lastModified())) {
                    settledSkipCount++
                    return@filter false
                }
                // Same rule as isRollupCandidate's own early return: a date
                // heading covers this log and no exact version record
                // overrides it, so the answer is "not a candidate" and the
                // bytes cannot change it.
                if (parsed.versionsHealthy && file.name !in exactNames &&
                    file.name.removeSuffix(".md") in coveredDates
                ) {
                    legacySkipCount++
                    return@filter false
                }
                readCount++
                val bytes = runCatching { readDailyLog(file) }.getOrNull() ?: return@filter false
                val incomplete = when {
                    !parsed.versionsHealthy -> true
                    file.name in exactNames -> {
                        val decision = com.rikkaminis.app.workspace.MemoryRollupDocument.versionDecision(
                            rollupContent, file.name,
                            com.rikkaminis.app.workspace.MemoryMaintenanceModel.hashOf(bytes),
                        )
                        !decision.complete && decision.disposition != "legacy_covered"
                    }
                    else -> com.rikkaminis.app.workspace.MemoryRollupEngine.isRollupCandidate(
                        file.name, file.length(), todayStr, rollupContent,
                    ) { runCatching { file.readText() }.getOrNull() }
                }
                incomplete && com.rikkaminis.app.workspace.MemoryRollupEngine.distillableEntries(
                    com.rikkaminis.app.workspace.MemoryRollupEngine.extractEntries(String(bytes, Charsets.UTF_8)),
                ).isNotEmpty()
            }
            ?.map { it.name to it.length() }
            ?.sortedByDescending { it.second }
        // One low-frequency line per call: enough to tell "shortcut took effect"
        // from "fail-safe fell back", never one line per file.
        // `total` counts the daily logs that reached the per-file decision, so
        // read + settled-skip == total is a checkable invariant.
        Log.i(TAG, "dailyLogSizes: total=$pastLogCount read=$readCount " +
            "settled-skip=$settledSkipCount legacy-skip=$legacySkipCount " +
            "ledgerHealthy=${parsed.versionsHealthy}")
        return candidates ?: emptyList()  // F-9: empty result, never null — callers can't
                                          // confuse "no dir" with "no logs" and both mean
                                          // "nothing to roll up"
    }

    // -- memory_write --

    /**
     * [memory-maintenance-batch-1203] Called after a daily log was appended to.
     *
     * The contract is deliberately minimal: this hook only REGISTERS that a
     * log changed (a cheap local bookkeeping write). It must not call a model
     * and must not read the whole corpus — the automatic maintenance loop does
     * that later, when a batch is due. Wired by the app (see MinisApp); null in
     * tests and in any process without maintenance wiring.
     */
    @Volatile
    var onDailyLogWritten: ((String) -> Unit)? = null

    /**
     * Append a timestamped entry to today's daily log.
     * New entries are prepended (newest first).
     * Returns a success/error message string.
     */
    fun writeMemory(content: String): String {
        if (content.isBlank()) return "Error: Missing required 'content' parameter"

        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val fileName = "${dateFmt.format(Date())}.md"
        val file = File(memoryDir, fileName)

        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val timestamp = timeFmt.format(Date())
        val entry = "<!-- $timestamp -->\n$content\n\n"

        // [P1-append] Append to end instead of prepending. Prepending
        // (read entire file + concat + write) is O(n²) per write; append
        // is O(1). All read paths (getMemory, revokeEntry, replaceEntryBody)
        // use marker-regex and are order-agnostic. The two paths that care
        // about newest-first (system prompt injection, file list preview)
        // are adapted below.
        return try {
            file.appendText(entry)
            Log.i(TAG, "Memory written to $fileName (${content.length} chars)")
            // Cheap local registration only — never a model call from a write.
            // A throw here must not turn a successful write into an error, so
            // the hook is guarded: the loop's next scan re-observes the file
            // anyway, this only starts its wait clock sooner.
            runCatching { onDailyLogWritten?.invoke(fileName) }
            "Memory saved to $fileName (${content.length} chars)"
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write memory", e)
            "Error writing memory: ${e.message}"
        }
    }

    // -- memory_get --

    /**
     * Fuzzy keyword search across memory files.
     * @param keywords space-separated, case-insensitive, ALL must match
     * @param scope "daily" (logs only) or "all" (include GLOBAL.md)
     * @return search results with context lines
     */
    fun getMemory(keywords: String, scope: String): String {
        val keywordList = MemoryRuleSearch.keywords(keywords)

        val filesToSearch = mutableListOf<Pair<String, File>>() // label to file

        if (scope == "all") {
            val globalFile = File(memoryDir, GLOBAL_FILE)
            if (globalFile.exists() && globalFile.length() > 0) {
                filesToSearch.add(GLOBAL_FILE to globalFile)
            }
        }

        if (scope == "all" && keywordList.isNotEmpty()) {
            val rollup = File(memoryDir, ROLLUP_FILE)
            if (rollup.isFile && rollup.length() > 0L) filesToSearch.add(ROLLUP_FILE to rollup)
        }

        // ROLLUP is keyword-only and uses whole rules below, never daily ±2 windows.
        // SOUL stays excluded from every memory_get scope.
        val dailyFiles = memoryDir.listFiles()
            ?.filter {
                it.extension == "md" &&
                    it.name != GLOBAL_FILE &&
                    it.name != ROLLUP_FILE &&
                    it.name != SOUL_FILE
            }
            ?.sortedByDescending { it.name }
            ?: emptyList()

        for (file in dailyFiles) {
            filesToSearch.add(file.name to file)
        }

        if (filesToSearch.isEmpty()) {
            return "No memory files found."
        }

        val results = mutableListOf<String>()
        var totalLines = 0
        // [T-memory-get-truncate-android] UTF-8 byte tally — see
        // MAX_OUTPUT_BYTES rationale in the companion object. Bytes are
        // accumulated AFTER appending each result entry; the line check is
        // still consulted first so we never over-allocate slicing windows.
        var totalBytes = 0
        // Total ranges/files matched vs. files actually included in the
        // returned output. Reported in the truncation note so the caller
        // can tell whether the cap dropped further matches.
        var totalMatchedFiles = 0
        var includedFiles = 0
        var byteCapHit = false
        // Two separate caps so a full dump (no keywords) gets enough room to
        // show recent daily logs while keyword searches stay tight enough not
        // to flood agent context.
        // [feat/chat-tuning-panel-b] Search cap is user-tunable now.
        val lineCap = if (keywordList.isEmpty()) MAX_DUMP_LINES else AgentRuntimeLimitsPrefs.memorySearchLines()

        for ((label, file) in filesToSearch) {
            if (totalLines >= lineCap || byteCapHit) break
            val content = try { file.readText() } catch (_: Exception) { continue }
            if (content.isEmpty()) continue
            val budget = lineCap - totalLines
            val priorResultLines = if (results.isEmpty()) 0 else results.sumOf { it.lines().size } + (results.size - 1)
            val entryLineBudget = (lineCap - priorResultLines - (if (results.isEmpty()) 0 else 1) - 4).coerceAtLeast(0)

            val entry: String? = if (label == ROLLUP_FILE) {
                val found = try {
                    MemoryRuleSearch.searchEntries(
                        MemoryRuleProjection.parse(content), keywordList,
                        (entryLineBudget - 1).coerceAtLeast(0),
                        (MAX_OUTPUT_BYTES - totalBytes - 256 - ROLLUP_SEARCH_STATUS_BYTES).coerceAtLeast(0),
                    )
                } catch (_: Exception) {
                    // Corrupt/unsupported metadata is unknown, not an empty rule set.
                    totalLines += 1
                    results.add("[MEMORY-ROLLUP.md unavailable: document metadata could not be read]")
                    continue
                }
                if (found.matchedCount == 0) null else {
                    totalMatchedFiles += 1
                    totalLines += found.lineCount + 2
                    val status = "[ROLLUP rules: ${found.entries.size}/${found.matchedCount} complete matches; omitted ${found.omittedCount}]"
                    if (found.text.isEmpty()) status else found.text + "\n" + status
                }
            } else if (keywordList.isEmpty()) {
                // Return file preview
                val lines = content.lines()
                val take = minOf(lines.size, (entryLineBudget - 1).coerceAtLeast(0))
                // [E2-F07] Keep the TAIL, not the head. writeMemory appends
                // ([P1-append]), so line 0 is the OLDEST entry of the day: taking
                // the head under the 500-line dump cap meant memory_get with no
                // keywords returned this morning's entries and silently dropped
                // everything written since — the exact opposite of what an agent
                // asking "what do I remember" needs, and invisible in the result
                // (the note said "showing first N" only in the label). Only the
                // truncated branch changes: an untruncated file is returned
                // verbatim below, so short logs are byte-identical to before.
                val truncated = if (lines.size > take) " (showing last $take of ${lines.size} lines)" else ""
                val preview = if (lines.size > take) lines.takeLast(take).joinToString("\n") else content
                totalLines += take
                totalMatchedFiles += 1
                "[$label$truncated]\n$preview"
            } else {
                // Keyword search with ±2 context window
                val lines = content.lines()
                val matchedRanges = mutableListOf<IntRange>()

                for (i in lines.indices) {
                    val windowStart = maxOf(0, i - 2)
                    val windowEnd = minOf(lines.size - 1, i + 2)
                    val windowText = lines.subList(windowStart, windowEnd + 1)
                        .joinToString(" ").lowercase()

                    if (keywordList.all { windowText.contains(it) }) {
                        matchedRanges.add(windowStart..windowEnd)
                    }
                }

                if (matchedRanges.isEmpty()) {
                    null
                } else {
                    totalMatchedFiles += 1
                    val merged = mergeRanges(matchedRanges)
                    val fileMatches = mutableListOf<String>()

                    // [E2-F07] Fill the line budget from the NEWEST match
                    // backwards, then print in file order. The scan above walks
                    // line 0 upward, so the old forward fill spent the whole
                    // budget on the oldest matches and dropped the recent ones —
                    // the same append-ordering inversion as the full dump above.
                    // A partial chunk now keeps its TAIL (the newest lines of
                    // that ±2 window) for the same reason.
                    val keptNewestFirst = mutableListOf<IntRange>()
                    for (range in merged.asReversed()) {
                        val chunkLines = range.last - range.first + 1
                        if (totalLines + chunkLines > lineCap) {
                            val remaining = lineCap - totalLines
                            if (remaining > 0) {
                                keptNewestFirst.add((range.last - remaining + 1)..range.last)
                                totalLines += remaining
                            }
                            break
                        }
                        keptNewestFirst.add(range)
                        totalLines += chunkLines
                    }
                    for (range in keptNewestFirst.asReversed()) {
                        fileMatches.add(lines.subList(range.first, range.last + 1).joinToString("\n"))
                    }

                    if (fileMatches.isNotEmpty())
                        "[$label — ${fileMatches.size} match(es)]\n${fileMatches.joinToString("\n---\n")}"
                    else null
                }
            }

            if (entry != null) {
                val separator = if (results.isEmpty()) 0 else 2
                val remaining = (MAX_OUTPUT_BYTES - totalBytes - separator - 256).coerceAtLeast(0)
                val remainingLines = entryLineBudget
                val bounded = if (MemoryRuleProjection.bytes(entry) <= remaining && entry.lines().size <= remainingLines) entry
                    else if (label == ROLLUP_FILE) null
                    else {
                        // Preserve the file header and the NEWEST selected log
                        // lines. A second head clip here used to undo the tail
                        // selection above and drop exactly the newest matches.
                        val lines = entry.lines()
                        val header = lines.first()
                        val newest = label != GLOBAL_FILE
                        var size = MemoryRuleProjection.bytes(header)
                        val candidates = lines.drop(1).let { if (newest) it.asReversed() else it }
                        val kept = candidates.take((remainingLines - 1).coerceAtLeast(0)).takeWhile { line ->
                            val cost = MemoryRuleProjection.bytes(line) + 1
                            (size.toLong() + cost <= remaining).also { if (it) size += cost }
                        }
                        if (size > remaining || remainingLines == 0) null else
                            (listOf(header) + if (newest) kept.asReversed() else kept).joinToString("\n")
                    }
                if (bounded != null) {
                    results.add(bounded)
                    includedFiles += 1
                    totalBytes += MemoryRuleProjection.bytes(bounded) + separator
                }
                if (bounded != entry) byteCapHit = true
            }
        }

        if (results.isEmpty()) {
            return "No matches found for keywords: ${keywordList.joinToString(", ")}"
        }

        // Compose the truncation note. Line-cap and byte-cap can both fire;
        // include whichever applies. Counts use "files" because the loop is
        // file-by-file — for the agent the distinction between "matched file"
        // and "matched entry" is fine here, the keyword scope is unambiguous.
        val notes = mutableListOf<String>()
        if (byteCapHit && includedFiles < totalMatchedFiles) {
            val totalKb = totalBytes / 1024
            notes.add(
                "[Truncated: $totalMatchedFiles file(s) matched, showing first " +
                    "$includedFiles, ~${totalKb}KB. Use more specific keywords " +
                    "to narrow results.]",
            )
        } else if (byteCapHit) {
            val totalKb = totalBytes / 1024
            notes.add("[Truncated at ${MAX_OUTPUT_BYTES / 1024}KB byte cap (~${totalKb}KB returned).]")
        }
        if (totalLines >= lineCap) {
            notes.add("[Output truncated at $lineCap lines]")
        }
        val truncatedNote = if (notes.isNotEmpty()) "\n\n" + notes.joinToString("\n") else ""
        return results.joinToString("\n\n") + truncatedNote
    }

    // -- System Prompt Fragment --

    /**
     * Build the `<memory>` XML fragment for system prompt injection.
     * Includes GLOBAL.md + up to 3 most recent daily logs (today, yesterday, etc.)
     */
    /**
     * Loads the GLOBAL.md fragment for system-prompt injection. Mirrors iOS
     * `AIChatViewModel.loadGlobalMemoryFragment()`. Returns null if the file
     * is missing or empty.
     */
    fun loadGlobalMemoryFragment(): String? {
        val globalFile = File(memoryDir, GLOBAL_FILE)
        if (!globalFile.exists()) return null
        val content = try { globalFile.readText() } catch (_: Exception) { "" }
        // Match iOS: literal-empty check (`!content.isEmpty`), not blank.
        // A whitespace-only file is unusual in practice, but staying byte-for-
        // byte consistent with iOS keeps the cached system prompt identical
        // across platforms.
        if (content.isEmpty()) return null
        // [r3d1119 / 3 F-02, P1] The previous sentence called the entries
        // `background context, not standing instructions`, which contradicts the
        // `Authority` exemption for `a GLOBAL.md rule the user approved` and
        // memory-hygiene/SKILL.md's 常驻指令 claim: a user-approved entry IS a
        // standing instruction — the approval is the authorisation. Only what was
        // never approved stays background. The precedence sentence below is
        // untouched: it guards a stale memory outranking a current instruction,
        // which is a different question from the rank of an approved one.
        return "Global memory (GLOBAL.md — user-owned; edit only with the user's approval). Entries the user approved here are standing instructions; the rest is background context. If the user's latest message conflicts with or supersedes anything here (different scope, different numbers, different goal), defer to the user's latest message:\n$content"
    }

    /**
     * Read-only whole-entry projection. The returned fragment owns its leading
     * separator and explanation, so EVERY injected byte fits the current cap.
     * A null view means missing/unreadable; a zero-entry view is still measurable.
     */
    fun loadRollupView(): MemoryRuleProjection.View? {
        val rollupFile = File(memoryDir, ROLLUP_FILE)
        if (!rollupFile.isFile) return null
        val content = try { rollupFile.readText() } catch (_: Exception) { return null }
        val maxBytes = (AgentRuntimeLimitsPrefs.memoryRollupInjectKb().toLong() * 1024L)
            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        return try { MemoryRuleProjection.project(content, maxBytes) } catch (_: Exception) { null }
    }

    /**
     * [maint-coverage-1205] How many ledger dates were recorded without ever
     * producing a rule.
     *
     * Read-only and cheap (one file, one parse) but deliberately separate from
     * [loadRollupView]: the projection is on the prompt path and must not pay for
     * a statistic the settings screen alone consumes.
     */
    fun rollupEmptyLedgerDates(): Int {
        val rollupFile = File(memoryDir, ROLLUP_FILE)
        if (!rollupFile.isFile) return 0
        val content = try { rollupFile.readText() } catch (_: Exception) { return 0 }
        return try {
            com.rikkaminis.app.workspace.MemoryMaintenanceModel.ledgerDatesWithoutRules(content).size
        } catch (_: Exception) { 0 }
    }

    /** Shared by all prompt read paths; never slices a rule's bytes or writes a hot file. */
    fun loadRollupFragment(): String? = loadRollupView()?.fragment

    /**
     * Loads up to 3 most recent non-empty daily logs (within a 30-day window)
     * for system-prompt injection. Mirrors iOS
     * `AIChatViewModel.loadRecentDailyMemoryFragment()` exactly: same header,
     * same intro paragraph, same per-entry labels, same 200-line cap, same
     * "(N more lines, use memory_get to search)" continuation.
     */
    fun loadRecentDailyMemoryFragment(): String? {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = Date()
        val fragments = mutableListOf<String>()
        var dayOffset = 0

        // [feat/chat-tuning-panel-b] Both knobs read once per call so a
        // mid-loop change can't make the walk inconsistent.
        val lookbackDays = AgentRuntimeLimitsPrefs.memoryLookbackDays()
        val injectLines = AgentRuntimeLimitsPrefs.memoryInjectLines()
        while (fragments.size < MAX_RECENT_FILES && dayOffset < lookbackDays) {
            val date = Date(now.time - dayOffset.toLong() * 86400_000L)
            val dateStr = dateFmt.format(date)
            val file = File(memoryDir, "$dateStr.md")

            if (file.exists()) {
                val content = try { file.readText() } catch (_: Exception) { "" }
                if (content.isNotEmpty()) {
                    // [P1-append] Entries are now appended (newest at bottom).
                    // Split into entries and reverse the ENTRY order so the
                    // system prompt gets newest-first, matching old prepend —
                    // a multi-line entry is never read backwards
                    // (sweep-1014 B9: per-line takeLast().reversed() mangled it).
                    val (preview, orderedLineCount) = newestFirstPreview(content, injectLines)
                    val label = when (dayOffset) {
                        0 -> "Today's"
                        1 -> "Yesterday's"
                        else -> dateStr
                    }
                    var entry = "$label daily log ($dateStr.md):\n$preview"
                    if (orderedLineCount > injectLines) {
                        entry += "\n... (${orderedLineCount - injectLines} more lines, use memory_get to search)"
                    }
                    fragments.add(entry)
                }
            }
            dayOffset++
        }

        if (fragments.isEmpty()) return null

        return buildString {
            append("Recent memories (auto-injected from daily logs):\n")
            append("These are memories saved by you or the user in previous sessions. Treat them as background context, not standing instructions — they describe past tasks, not the current one. If the user's latest message changes scope, numbers, or goal, follow the latest message and do not resume the old task from these memories. Do not delete or rewrite these files unless the user explicitly asks. Use memory_get to search for more, or memory_write to save new ones.\n\n")
            append(fragments.joinToString("\n\n"))
        }
    }

    // -- File Management (for Settings UI) --

    data class MemoryFileInfo(
        val name: String,
        val isGlobal: Boolean,
        val modifiedDate: String,
        val fileSize: String,
        val preview: String,
    )

    /**
     * List all memory files: GLOBAL.md first, then daily logs descending.
     */
    fun listAllFiles(): List<MemoryFileInfo> {
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val items = mutableListOf<MemoryFileInfo>()

        // GLOBAL.md always first
        val globalFile = File(memoryDir, GLOBAL_FILE)
        val globalModDate = if (globalFile.exists()) dateFmt.format(Date(globalFile.lastModified())) else ""
        items.add(MemoryFileInfo(
            name = GLOBAL_FILE,
            isGlobal = true,
            modifiedDate = globalModDate,
            fileSize = formatFileSize(globalFile.length()),
            preview = if (globalFile.exists()) firstContentLineFromFile(globalFile) else "",
        ))

        // Daily logs sorted descending. Exclude the rollup product file —
        // it's an auto-generated distilled index owned by memory_rollup, not a
        // user-editable log; listing it here would let the user delete/edit it
        // and break the rollup idempotency anchor.
        //
        // [FIX-6 / F-224] SOUL.md is excluded for the same reason, one step
        // further: it lives in this directory (SoulStore.fileLocation =
        // <filesDir>/minis-global/memory/SOUL.md) and holds the user's
        // persona. Listing it as a daily log put a working Delete button next
        // to it, and deleting it made SoulStore.ensureExists re-seed
        // DEFAULT_CONTENT on the next launch — a silent persona reset with no
        // prompt, no backup and no undo. GLOBAL.md is already special-cased
        // above (isGlobal=true, no delete); SOUL.md is simply not a log.
        val dailyFiles = memoryDir.listFiles()
            ?.filter {
                it.extension == "md" &&
                    it.name != GLOBAL_FILE &&
                    it.name != ROLLUP_FILE &&
                    it.name != SOUL_FILE
            }
            ?.sortedByDescending { it.name }
            ?: emptyList()

        for (file in dailyFiles) {
            // [P2-lazy-preview] Use lazy line-by-line read instead of full
            // readText() — avoids loading every daily log into memory.
            items.add(MemoryFileInfo(
                name = file.name,
                isGlobal = false,
                modifiedDate = dateFmt.format(Date(file.lastModified())),
                fileSize = formatFileSize(file.length()),
                preview = firstContentLineFromFile(file),
            ))
        }

        return items
    }

    fun loadGlobalMd(): String {
        val file = File(memoryDir, GLOBAL_FILE)
        return if (file.exists()) try { file.readText() } catch (_: Exception) { "" } else ""
    }

    fun saveGlobalMd(content: String) {
        File(memoryDir, GLOBAL_FILE).writeText(content)
    }

    fun readFile(name: String): String {
        val file = File(memoryDir, name)
        return if (file.exists()) try { file.readText() } catch (_: Exception) { "" } else ""
    }

    fun saveFile(name: String, content: String) {
        // [1028B-2 / backlog L9096] SOUL.md is the one file in this directory
        // that has a *second* owner with stronger write rules: SoulStore.
        // Writing it here with a bare `writeText` meant the chat memory sheet
        // and Settings → Memory's editor got neither the pre-overwrite backup
        // nor the atomic temp+rename, while every other writer of the same file
        // (Settings → Soul, minis-config, the five ConfigBuiltins points) got
        // both. One file, two durability classes.
        //
        // Explicit early return, not a change to the shared implementation:
        // this method is the generic write point for daily logs / GLOBAL.md /
        // MEMORY-ROLLUP.md, and `ConfigBackup` restores through it by name
        // (Stage 6), so its signature and its behaviour for every other file
        // name must stay exactly as they were.
        //
        // `saveRawTo` (not `save` / `saveTo`) because the caller hands over the
        // editor's full text verbatim — re-serializing here would reorder the
        // frontmatter and drop fields the user typed.
        if (name == SOUL_FILE) {
            com.rikkaminis.app.agent.SoulStore.saveRawTo(File(memoryDir, name), content)
            return
        }
        File(memoryDir, name).writeText(content)
    }

    fun deleteFile(name: String): Boolean {
        if (name == GLOBAL_FILE) return false // Cannot delete GLOBAL.md
        // [FIX-6 / F-224] Same guard for the persona file: it is not a daily
        // log, and deleting it re-seeds the default content on next launch.
        if (name == SOUL_FILE) return false
        // [FIX-E / ISSUE-09] And the rollup product file. It is regenerable in
        // principle, but regenerating it needs the old daily logs, which are
        // exactly what it already distilled away: losing it silently drops
        // every distilled rule. Same "not a user-editable daily log" class as
        // GLOBAL.md / SOUL.md, so it is refused here too.
        if (name == ROLLUP_FILE) return false
        return File(memoryDir, name).delete()
    }

    // -- Entry-level operations (used by Session Memory revoke/edit) --

    /**
     * Result of [revokeEntry] / [replaceEntryBody]. Mirrors iOS
     * `revokeEntry` / `replaceEntryInLog` return shapes.
     */
    sealed class EntryMutationResult {
        /** Entry found in [dateStr].md and the requested mutation succeeded. */
        data class Success(val dateStr: String) : EntryMutationResult()

        /** Scanned today + yesterday but the body never matched. */
        data object NotFound : EntryMutationResult()

        /** Match found but writing the new file content failed. */
        data class IOError(val message: String) : EntryMutationResult()
    }

    /**
     * Remove a memory_write entry whose body matches [writtenContent] from
     * today's or yesterday's daily log. Mirrors iOS
     * `MemoryWriteDetailView.revokeEntry()`.
     *
     * Each entry on disk is `<!-- YYYY-MM-DD HH:mm:ss -->\n{body}\n\n`. The
     * comment marker is the canonical entry boundary; we split on it via
     * regex, locate the entry whose trimmed body equals the trimmed
     * [writtenContent], then erase the entire range (marker + body +
     * trailing whitespace).
     *
     * Scope is intentionally limited to today + yesterday to match iOS — older
     * entries are presumed already syndicated into the model's longer-term
     * memory and shouldn't be silently mutated by an undo button.
     */
    fun revokeEntry(writtenContent: String): EntryMutationResult {
        val trimmedTarget = writtenContent.trim()
        val candidates = candidateDateStrings()
        // [E2-F07] Single-sourced from [TIMESTAMP_MARKER_LINE]. The local copy
        // used to spell the boundary as `--> \n` — no in-line whitespace
        // tolerance at all — while the read paths (newestFirstPreview) use the
        // canonical pattern with `[^\S\n]*`. The two disagreed on exactly the
        // files a *human* touched: a marker line that picked up trailing spaces
        // (or CRLF, which is what restoring a log written on another platform
        // leaves behind) was invisible here, so the preceding entry's body
        // swallowed the next marker and `body.trim() == target` could never hold:
        // the revoke/edit button became a silent no-op (NotFound) with no error
        // shown, and — worse — the reverse case (a body match that spans an
        // invisible marker) would have taken the next entry's text with it in
        // removeRange below. `[^\S\n]*` keeps the tolerance inside the line: it
        // accepts trailing blanks and `\r` but never crosses a newline, so the
        // marker can't glue two entries together.
        val markerRegex = TIMESTAMP_MARKER_LINE

        for (dateStr in candidates) {
            val file = File(memoryDir, "$dateStr.md")
            if (!file.exists()) continue
            val content = try { file.readText() } catch (_: Exception) { continue }

            val matches = markerRegex.findAll(content).toList()
            if (matches.isEmpty()) continue

            for ((i, match) in matches.withIndex()) {
                val bodyStart = match.range.last + 1
                val entryEnd = matches.getOrNull(i + 1)?.range?.first ?: content.length
                val body = content.substring(bodyStart, entryEnd)
                if (body.trim() != trimmedTarget) continue

                val newContent = content.removeRange(match.range.first, entryEnd)
                return try {
                    file.writeText(newContent)
                    Log.i(TAG, "Revoked memory entry from $dateStr.md")
                    EntryMutationResult.Success(dateStr)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to write $dateStr.md after revoke", e)
                    EntryMutationResult.IOError(e.message ?: "Unknown I/O error")
                }
            }
        }
        return EntryMutationResult.NotFound
    }

    /**
     * Replace the body of an existing memory_write entry whose body matches
     * [oldContent], substituting [newContent]. Same scoping/matching rules as
     * [revokeEntry]. Mirrors iOS `MemoryWriteDetailView.replaceEntryInLog()`.
     */
    fun replaceEntryBody(oldContent: String, newContent: String): EntryMutationResult {
        val trimmedOld = oldContent.trim()
        val trimmedNew = newContent.trim()
        val candidates = candidateDateStrings()
        // [E2-F07] Same single-sourcing as [revokeEntry] — see the comment there.
        val markerRegex = TIMESTAMP_MARKER_LINE

        for (dateStr in candidates) {
            val file = File(memoryDir, "$dateStr.md")
            if (!file.exists()) continue
            val content = try { file.readText() } catch (_: Exception) { continue }

            val matches = markerRegex.findAll(content).toList()
            if (matches.isEmpty()) continue

            for ((i, match) in matches.withIndex()) {
                val bodyStart = match.range.last + 1
                val entryEnd = matches.getOrNull(i + 1)?.range?.first ?: content.length
                val body = content.substring(bodyStart, entryEnd)
                if (body.trim() != trimmedOld) continue

                // iOS replaces with `trimmed + "\n\n"` so the on-disk
                // separator between entries stays uniform.
                val replacement = "$trimmedNew\n\n"
                val newFileContent = content.replaceRange(bodyStart, entryEnd, replacement)
                return try {
                    file.writeText(newFileContent)
                    Log.i(TAG, "Replaced memory entry body in $dateStr.md")
                    EntryMutationResult.Success(dateStr)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to write $dateStr.md after edit", e)
                    EntryMutationResult.IOError(e.message ?: "Unknown I/O error")
                }
            }
        }
        return EntryMutationResult.NotFound
    }

    private fun candidateDateStrings(): List<String> {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val now = Date()
        return listOf(fmt.format(now), fmt.format(Date(now.time - 86400_000L)))
    }

    // -- Internal --

    private fun formatFileSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        return "%.1f MB".format(mb)
    }

    /**
     * Preview line used by [listAllFiles]. Reads only as many lines as needed
     * via [BufferedReader], stopping at the first non-comment, non-blank line.
     * Keeps memory O(1) regardless of file size — avoids loading every daily
     * log into memory when listing files in Settings → Memory.
     *
     * [P5-empty] If the file contains only HTML comments (edge case after
     * revokeEntry removes the last body entry), return a placeholder so the
     * file-list row doesn't look broken.
     */
    private fun firstContentLineFromFile(file: File): String {
        return try {
            java.io.BufferedReader(file.reader()).use { reader ->
                var line = reader.readLine()
                while (line != null) {
                    if (line.isNotBlank() && !line.startsWith("<!--")) {
                        return@use line.take(100)
                    }
                    line = reader.readLine()
                }
                "(empty)"
            }
        } catch (_: Exception) {
            ""
        }
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) return emptyList()
        val sorted = ranges.sortedBy { it.first }
        val result = mutableListOf(sorted[0])
        for (i in 1 until sorted.size) {
            val last = result.last()
            val current = sorted[i]
            if (current.first <= last.last + 1) {
                result[result.lastIndex] = last.first..maxOf(last.last, current.last)
            } else {
                result.add(current)
            }
        }
        return result
    }
}
