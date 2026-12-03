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

    /**
     * The two halves of the file.
     *
     * [ledgerDates] are the daily-log dates this file claims to have covered,
     * in file order, de-duplicated. [body] is everything else — the rules
     * sections, still carrying their headings and comments.
     */
    data class Parsed(
        val ledgerDates: List<String>,
        val body: String,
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
        val body = StringBuilder()
        val lines = raw.split('\n')
        var idx = 0
        while (idx < lines.size) {
            val trimmed = lines[idx].trim()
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
        return Parsed(dates.toList(), body.toString().removeSuffix("\n"))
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
    fun render(ledgerDates: List<String>, rulesBody: String): String {
        val sb = StringBuilder()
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
        return render(parsed.ledgerDates + dateStr, parsed.body)
    }
}
