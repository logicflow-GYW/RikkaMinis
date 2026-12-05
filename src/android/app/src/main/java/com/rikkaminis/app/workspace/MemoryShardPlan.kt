package com.rikkaminis.app.workspace

/**
 * [maint-shard-1205] Split ONE daily log into the pieces a single model call can
 * finish, so an oversized answer degrades into several small publishes instead
 * of a permanent park.
 *
 * Why this exists: the loop used to treat "the model stopped at the output
 * ceiling" as "this source is unusable". The 2026-12-04 log (33 entries,
 * ~42.8k chars) then stayed parked forever, because the only release condition
 * is a byte change to the source — and the same bytes would be cut again. A
 * bigger answer ceiling cannot fix that (a reasoning model bills its thoughts
 * against the same ceiling); the batch has to become smaller.
 *
 * Progress is tracked by ABSOLUTE ENTRY OFFSET, not by shard index: when a
 * shard itself turns out to be too large the shard size halves, and an index
 * would then point at a different piece of text. The offset never moves.
 */
object MemoryShardPlan {

    /**
     * Entries per shard when a source first needs splitting.
     *
     * Derived from the observed failure: 33 entries produced an answer that
     * overran 8192 output tokens, so ~8 entries per call leaves a wide margin.
     * Not a user knob: too small multiplies paid calls, too large re-enters the
     * truncation this exists to avoid.
     */
    const val ENTRIES_PER_SHARD = 8

    /** Floor for adaptive halving — below one entry there is nothing to split. */
    const val MIN_ENTRIES_PER_SHARD = 1

    /**
     * One piece of a source, addressed by the entries it covers.
     *
     * [text] is a faithful re-render of those entries (timestamp marker + body),
     * so the validator's `quote` check — which looks for the quote inside the
     * batch text — behaves exactly as it does for a whole log.
     */
    data class Shard(
        val sourceName: String,
        val sourceHash: String,
        val from: Int,
        val to: Int,
        val total: Int,
        val text: String,
    ) {
        val entries: Int get() = to - from
        val last: Boolean get() = to >= total
        /** Stable for the same (source bytes, offset, end). */
        val id: String get() = "$sourceHash#$from-$to-of$total"
    }

    /**
     * The shard starting at [nextEntry].
     *
     * Returns null when the offset is past the end (nothing left) or the source
     * has no distillable entries at all.
     */
    fun at(
        sourceName: String,
        sourceHash: String,
        entries: List<MemoryRollupEngine.Entry>,
        nextEntry: Int,
        perShard: Int = ENTRIES_PER_SHARD,
    ): Shard? {
        if (entries.isEmpty()) return null
        val from = nextEntry.coerceIn(0, entries.size)
        if (from >= entries.size) return null
        val size = perShard.coerceAtLeast(MIN_ENTRIES_PER_SHARD)
        val to = minOf(from + size, entries.size)
        return Shard(
            sourceName = sourceName,
            sourceHash = sourceHash,
            from = from,
            to = to,
            total = entries.size,
            text = entries.subList(from, to).joinToString("\n\n") { render(it) },
        )
    }

    /** Whether a whole-log batch is worth splitting at all. */
    fun canSplit(entries: Int): Boolean = entries > MIN_ENTRIES_PER_SHARD

    /**
     * The shard size to try after one of [current] entries was still cut at the
     * output ceiling: halve it, never below one entry. Returns null when there
     * is nothing left to try — the caller then parks, because a single entry
     * that overruns the ceiling is a real limit, not a batching mistake.
     */
    fun smallerThan(current: Int): Int? {
        val next = (current / 2).coerceAtLeast(MIN_ENTRIES_PER_SHARD)
        return if (next >= current) null else next
    }

    /**
     * Re-render one entry the way the extractor read it, so a shard's text stays
     * a faithful copy: the timestamp marker (when the entry had one) followed by
     * the body. Nothing may be added or reordered — the validator's `quote`
     * lookup searches this exact text.
     */
    private fun render(e: MemoryRollupEngine.Entry): String =
        if (e.timestamp == null) e.body else "<!-- ${e.timestamp} -->\n${e.body}"
}
