package com.rikkaminis.app.workspace

/**
 * [memory-maintenance-batch-1203] Ledger / rules split for MEMORY-ROLLUP.md.
 *
 * The file used to serve two purposes at once and they were in conflict:
 *
 *  1. a **processing ledger** — "which daily logs have already been
 *     distilled", which is what `hasRollupForDate` needs and what keeps a
 *     finished log from being distilled twice; and
 *  2. the **rules body** — the distilled stable rules injected into the
 *     system prompt verbatim.
 *
 * Both lived in the same `## Rollup YYYY-MM-DD` headings, so the prompt had
 * to receive the ledger too: every request carried the date headings, the
 * `<!-- auto-generated ... -->` maintenance comments and (in the real file) a
 * multi-line rebuild note. Those bytes are pure metadata — they cost prompt
 * budget on every send and tell the model nothing.
 *
 * This module is the single parser/renderer for the two halves:
 *
 * ```
 * <!-- memory-rollup:ledger
 * 2026-08-11
 * 2026-08-12
 * -->
 *
 * <!-- memory-rollup:rules -->
 *
 * ## Rollup 2026-08-11
 *
 * ### 约定与纪律
 *
 * - **分支隔离**：……
 * ```
 *
 * The ledger block is NEVER injected. `## Rollup <date>` headings stay in the
 * FILE (human-readable grouping + rollback anchor) but are stripped from the
 * INJECTED view along with maintenance comments, so the model sees `### …` /
 * `- …` rules only.
 *
 * Legacy files carry no ledger block. [parse] recovers their coverage from
 * the `## Rollup <date>` headings, so "already distilled" survives the upgrade
 * without a migration pass — and a section holding nothing but its heading and
 * comment contributes its date to the ledger while contributing NOTHING to the
 * injected rules (a processing-only history must not read as a rule).
 *
 * Pure string logic, no I/O, no Android — unit-testable on the JVM.
 */
object MemoryRollupDocument {

    /** Opening line of the machine-readable coverage ledger block. */
    const val LEDGER_OPEN = "<!-- memory-rollup:ledger"

    /** Closing delimiter of any maintenance comment block. */
    const val COMMENT_CLOSE = "-->"

    /** Marker separating the ledger block from the rules body. */
    const val RULES_MARKER = "<!-- memory-rollup:rules -->"

    /**
     * Section heading written for one distilled daily log — the LEGACY coverage
     * anchor. Only a bare `yyyy-MM-dd` counts as coverage: a multi-source batch
     * is written as `## Rollup <first>..<last>`, which must NOT claim either
     * endpoint (see [SECTION_HEADING_ANY]).
     */
    private val SECTION_HEADING = Regex("""^##\s+Rollup\s+(\d{4}-\d{2}-\d{2})\s*$""")

    /**
     * ANY rollup section heading, including the `first..last` range form. Used
     * only by [injectableBody] — a heading is a processing label whether it
     * names one date or a range, so neither may reach the model.
     */
    private val SECTION_HEADING_ANY = Regex("""^##\s+Rollup\s+\S+\s*$""")

    /** Date shape accepted inside the ledger block. */
    private val DATE_LINE = Regex("""^\d{4}-\d{2}-\d{2}$""")

    /** Private machine block, never part of the injectable rule body. */
    const val VERSIONS_OPEN = "<!-- memory-rollup:versions-v1"

    /** A document commit is the durable publication checkpoint, not an approval. */
    data class VersionCommit(
        val attemptId: String,
        val generation: Long,
        val committedAtMs: Long,
        val sourceHashes: Map<String, String>,
        val disposition: String,
        val acceptedCount: Int = 0,
        val rejectedCount: Int = 0,
        val reasons: List<String> = emptyList(),
        /** JSON provenance stays private to the parser, outside [injectableBody]. */
        val provenance: String = "[]",
        /**
         * Which slice of the source this commit distilled.
         *
         * READ-ONLY COMPATIBILITY for documents written by the retired
         * automatic loop (2026-12-05/06): those files carry `sharded` commits
         * and these fields. Dropping them on the next rewrite would make a
         * sharded commit read as whole-source coverage. Nothing writes them
         * any more — the manual path records one whole-source `published`
         * commit.
         */
        val shardSource: String = "",
        val shardFrom: Int = 0,
        val shardTo: Int = 0,
        val shardTotal: Int = 0,
    ) {
        val isShard: Boolean get() = shardSource.isNotEmpty() && shardTotal > 0
    }

    data class VersionDecision(
        val disposition: String,
        val exactHash: String? = null,
        val attemptId: String? = null,
        val acceptedCount: Int? = null,
        val rejectedCount: Int? = null,
    ) {
        val complete: Boolean get() = disposition == "published" || disposition == "checked_no_rules"
        val maySendAutomatically: Boolean get() = disposition == "pending"
    }

    /**
     * Exact versions win over ALL old date headings/ledger lines. Any new record
     * for this name prevents a mismatching hash from falling back to legacy.
     * A legacy date has no historical hash; do not manufacture one here.
     */
    fun versionDecision(raw: String, sourceName: String, sourceHash: String): VersionDecision {
        val parsed = parse(raw)
        if (!parsed.versionsHealthy) return VersionDecision("unknown")
        val versions = parsed.commits.filter { sourceName in it.sourceHashes }
        val exact = versions.lastOrNull { it.sourceHashes[sourceName] == sourceHash }
        if (exact != null) {
            // A shard proves only its slice: reading it as coverage would stop
            // the source after its first shard (the 12-05 defect). The offset
            // lived in the retired state file, so a sharded source reads as
            // pending and the user decides when to distill it again.
            if (exact.isShard && exact.shardTo < exact.shardTotal) {
                return VersionDecision("pending", sourceHash, exact.attemptId, exact.acceptedCount, exact.rejectedCount)
            }
            return VersionDecision(
                exact.disposition, sourceHash, exact.attemptId, exact.acceptedCount, exact.rejectedCount,
            )
        }
        if (versions.isNotEmpty()) return VersionDecision("pending")
        return VersionDecision(
            if (sourceName.removeSuffix(".md") in parsed.ledgerDates) "legacy_covered" else "pending",
        )
    }

    /**
     * [ledgerDates] retains date-only history; [commits] is the version protocol.
     * They must never be unioned into a claim of exact completion.
     */
    data class Parsed(
        val ledgerDates: List<String>,
        val body: String,
        val commits: List<VersionCommit> = emptyList(),
        /**
         * False when the version block exists but could not be decoded.
         *
         * [parse] is also on the PROMPT path ([MemoryRollupEngine.isRollupCandidate]),
         * so it must never throw: a chat turn must not fail because the ledger
         * is damaged. Instead the caller learns the ledger is unusable, which
         * [versionDecision] turns into "unknown, do not send" — the honest
         * answer, and the one that cannot buy a paid request.
         */
        val versionsHealthy: Boolean = true,
    )

    // ── Parsing ──────────────────────────────────────────────────────────

    /**
     * Split [raw] into its coverage ledger and its body.
     *
     * Coverage comes from BOTH sources and is unioned: the explicit ledger
     * block (new format) and the `## Rollup <date>` headings (every format — a
     * new-format file keeps its headings so the body stays readable and a
     * rollback stays possible). Reading only one would make a migrated file
     * either re-distil old logs or forget them, depending on which half a
     * future edit touched.
     */
    fun parse(raw: String): Parsed {
        if (raw.isBlank()) return Parsed(emptyList(), "")
        val dates = LinkedHashSet<String>()
        val commits = ArrayList<VersionCommit>()
        var healthy = true
        val body = StringBuilder()
        val lines = raw.split('\n')
        var idx = 0
        while (idx < lines.size) {
            val trimmed = lines[idx].trim()
            if (trimmed == VERSIONS_OPEN) {
                idx++
                val json = StringBuilder()
                while (idx < lines.size && lines[idx].trim() != COMMENT_CLOSE) {
                    json.append(lines[idx++]).append('\n')
                }
                if (idx >= lines.size) {
                    // An unterminated block is damage, not a rule: report it and
                    // keep whatever coverage the rest of the file still proves.
                    return Parsed(dates.toList(), body.toString().removeSuffix("\n"), commits, false)
                }
                val decoded = runCatching {
                    val array = org.json.JSONArray(json.toString())
                    (0 until array.length()).map { decodeCommit(array.getJSONObject(it)) }
                }
                if (decoded.isSuccess) commits.addAll(decoded.getOrThrow()) else healthy = false
                idx++
                continue
            }
            if (isLedgerOpen(trimmed)) {
                // Consume the ledger block; its date lines join the coverage.
                idx++
                while (idx < lines.size) {
                    val inner = lines[idx].trim()
                    if (DATE_LINE.matches(inner)) dates.add(inner)
                    val done = inner.contains(COMMENT_CLOSE)
                    idx++
                    if (done) break
                }
                continue
            }
            if (trimmed == RULES_MARKER) {
                idx++
                continue
            }
            SECTION_HEADING.find(trimmed)?.let { dates.add(it.groupValues[1]) }
            body.append(lines[idx]).append('\n')
            idx++
        }
        // `split` leaves a trailing "" for a file ending in a newline.
        return Parsed(dates.toList(), body.toString().removeSuffix("\n"), commits, healthy)
    }

    private fun decodeCommit(o: org.json.JSONObject): VersionCommit {
        val hashes = o.getJSONObject("sourceHashes")
        val map = hashes.keys().asSequence().associateWith { hashes.getString(it) }
        require(map.isNotEmpty() && map.values.all { it.isNotBlank() }) { "invalid source versions" }
        val disposition = o.getString("disposition")
        require(
            disposition in setOf(
                "published", "checked_no_rules", "partial", "invalid_output",
                "blocked", "outcome_unknown",
                // Written only by the retired automatic loop; still readable so
                // an upgrade does not turn a real ledger into "damaged".
                "sharded",
            )
        )
        return VersionCommit(
            o.getString("attemptId"), o.getLong("generation"), o.getLong("committedAtMs"), map,
            disposition, o.optInt("acceptedCount"), o.optInt("rejectedCount"),
            o.optJSONArray("reasons")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
            o.optJSONArray("provenance")?.toString() ?: "[]",
            o.optString("shardSource", ""), o.optInt("shardFrom"), o.optInt("shardTo"), o.optInt("shardTotal"),
        )
    }

    private fun encodeCommit(c: VersionCommit): org.json.JSONObject = org.json.JSONObject().apply {
        put("attemptId", c.attemptId); put("generation", c.generation); put("committedAtMs", c.committedAtMs)
        put("sourceHashes", org.json.JSONObject(c.sourceHashes)); put("disposition", c.disposition)
        put("acceptedCount", c.acceptedCount); put("rejectedCount", c.rejectedCount)
        put("reasons", org.json.JSONArray(c.reasons)); put("provenance", org.json.JSONArray(c.provenance))
        // Only shard commits carry these; omitting them for whole-source
        // commits keeps the written format identical to before.
        if (c.isShard) {
            put("shardSource", c.shardSource); put("shardFrom", c.shardFrom)
            put("shardTo", c.shardTo); put("shardTotal", c.shardTotal)
        }
    }

    private fun isLedgerOpen(trimmed: String): Boolean =
        trimmed == LEDGER_OPEN ||
            trimmed.startsWith("$LEDGER_OPEN ") ||
            trimmed.startsWith("$LEDGER_OPEN>")

    /** Dates this file claims to have covered — the ledger decision. */
    fun coveredDates(raw: String): Set<String> = parse(raw).ledgerDates.toSet()

    /** Whether [dateStr] has already been distilled according to [raw]. */
    fun covers(raw: String, dateStr: String): Boolean {
        if (raw.isBlank()) return false
        return dateStr in coveredDates(raw)
    }

    // ── Injection view ───────────────────────────────────────────────────

    /**
     * What the model is allowed to see: the rules body with every piece of
     * metadata removed —
     *
     *  - the coverage ledger block (machine bookkeeping),
     *  - the `<!-- memory-rollup:rules -->` marker,
     *  - every HTML maintenance comment, including multi-line ones,
     *  - every `## Rollup <date>` heading (a processing label, not a rule).
     *
     * Everything else (`### 约定与纪律`, bullets, continuation lines) is kept
     * byte-for-byte, so the filter can never silently rewrite a rule. Returns
     * null when nothing survives (a file that only ever held processing
     * history) — the caller then injects nothing rather than an empty header.
     */
    fun injectableBody(raw: String): String? {
        if (raw.isBlank()) return null
        val lines = parse(raw).body.split('\n')
        val kept = StringBuilder()
        var inComment = false
        for (line in lines) {
            val trimmed = line.trim()
            if (inComment) {
                if (trimmed.contains(COMMENT_CLOSE)) inComment = false
                continue
            }
            if (trimmed.startsWith("<!--")) {
                if (!trimmed.contains(COMMENT_CLOSE)) inComment = true
                continue
            }
            if (SECTION_HEADING_ANY.containsMatchIn(trimmed)) continue
            kept.append(line).append('\n')
        }
        val out = kept.toString().trim()
        return out.ifEmpty { null }
    }

    // ── Rendering ────────────────────────────────────────────────────────

    /**
     * Render the v2 file from a coverage ledger plus an already-rendered rules
     * body. [rulesBody] is normally the concatenation of every `## Rollup …`
     * section (see [MemoryRollupEngine.buildRollupText]); it is stored verbatim
     * so a rollback is "write the previous bytes back".
     */
    fun render(ledgerDates: List<String>, rulesBody: String, commits: List<VersionCommit> = emptyList()): String {
        val sb = StringBuilder()
        if (commits.isNotEmpty()) {
            val json = org.json.JSONArray()
            commits.forEach { json.put(encodeCommit(it)) }
            // JSON is one line; escaping < prevents source quotes closing the HTML block.
            sb.append(VERSIONS_OPEN).append('\n')
                .append(json.toString().replace("<", "\\u003c")).append('\n')
                .append(COMMENT_CLOSE).append("\n\n")
        }
        val distinct = ledgerDates.distinct()
        if (distinct.isNotEmpty()) {
            sb.append(LEDGER_OPEN).append('\n')
            for (d in distinct) sb.append(d).append('\n')
            sb.append(COMMENT_CLOSE).append("\n\n")
        }
        sb.append(RULES_MARKER).append("\n\n")
        sb.append(rulesBody.trimEnd()).append('\n')
        return sb.toString()
    }

    /**
     * Add [dateStr] to an existing file's coverage ledger without touching the
     * rules body — used when a section was appended, or when a legacy file is
     * upgraded in place.
     *
     * Idempotent: a date already covered returns the input unchanged (the
     * same object), so callers can tell "nothing to do" from "rewritten".
     */
    fun withCoverage(raw: String, dateStr: String): String {
        val parsed = parse(raw)
        if (dateStr in parsed.ledgerDates) return raw
        return render(parsed.ledgerDates + dateStr, parsed.body, parsed.commits)
    }

    /**
     * Commit and rules are replaced atomically in ONE file; replay is a no-op.
     *
     * A COMPLETE disposition (published / checked_no_rules) also advances the
     * legacy date ledger: every existing reader — the manual tool's
     * `hasRollupForDate`, the prompt-side size hint, backups — still asks
     * "is this date done?" by date. A partial or invalid answer must NOT add
     * the date (that would read as full coverage); its exact record lives in
     * the version block, which wins over any date for the new readers.
     */
    fun withCommit(raw: String, commit: VersionCommit, section: String): String {
        val p = parse(raw)
        if (p.commits.any { it.attemptId == commit.attemptId }) return raw
        val body = (p.body.trimEnd() + "\n\n" + section.trimEnd()).trim()
        val complete = commit.disposition == "published" || commit.disposition == "checked_no_rules"
        val dates = if (complete) {
            (p.ledgerDates + commit.sourceHashes.keys.map { it.removeSuffix(".md") }).distinct()
        } else {
            p.ledgerDates
        }
        return render(dates, body, p.commits + commit)
    }

    /**
     * Record a MANUAL distillation: append [section] (the caller's missing
     * whole rules, if any) and write one whole-source `published` commit for
     * exactly these bytes. A date heading alone cannot prove that rules from
     * an edited source are already present.
     *
     * Why a record and not just a heading: the legacy path only appended a
     * `## Rollup <date>` section, which is a LEGACY coverage anchor. Any exact
     * record already present for that source (a `partial`, `invalid_output` or
     * `sharded` one left by the retired loop) overrode it — so the next run
     * neither reported completion nor could prove it had already written the
     * rules. One honest record removes that ambiguity without a state machine.
     */
    fun withManualCompletion(
        raw: String,
        dateStr: String,
        sourceHash: String,
        nowMs: Long,
        section: String? = null,
    ): String {
        val p = parse(raw)
        val body = if (section.isNullOrBlank()) p.body else
            (p.body.trimEnd() + "\n\n" + section.trimEnd()).trim()
        val generation = (p.commits.maxOfOrNull { it.generation } ?: 0L) + 1
        val commit = VersionCommit(
            attemptId = "manual-$dateStr-$nowMs",
            generation = generation,
            committedAtMs = nowMs,
            sourceHashes = mapOf("$dateStr.md" to sourceHash),
            disposition = "published",
        )
        return render((p.ledgerDates + dateStr).distinct(), body, p.commits + commit)
    }
}
