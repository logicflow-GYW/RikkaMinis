package com.rikkaminis.app.workspace

import java.util.Locale

/** Keyword matching uses the SAME whole entries / IDs as the injection view. */
object MemoryRuleSearch {
    data class Result(
        val entries: List<MemoryRuleProjection.Entry>,
        val matchedCount: Int,
        val omittedCount: Int,
        val text: String,
        val lineCount: Int,
        val utf8Bytes: Int,
    )

    fun keywords(text: String): List<String> = text.trim().lowercase(Locale.ROOT)
        .split(Regex("\\s+")).filter { it.isNotEmpty() }

    fun search(raw: String, query: String, maxLines: Int, maxBytes: Int): Result =
        searchEntries(MemoryRuleProjection.parse(raw), keywords(query), maxLines, maxBytes)

    fun searchEntries(
        entries: List<MemoryRuleProjection.Entry>,
        keywords: List<String>,
        maxLines: Int,
        maxBytes: Int,
    ): Result {
        // An empty query is NOT permission to dump the entire rule history.
        val matches = if (keywords.isEmpty()) emptyList() else entries.filter { entry ->
            val text = entry.text.lowercase(Locale.ROOT)
            keywords.all { text.contains(it) }
        }
        val selected = mutableListOf<MemoryRuleProjection.Entry>()
        val chunks = mutableListOf<String>()
        var usedLines = 0
        var usedBytes = 0
        for (entry in MemoryRuleProjection.roundRobin(matches)) {
            // Labels are grouping hints only; never expose raw ledger/hash/quote/receipt.
            val labels = entry.sources.take(2).joinToString("; ") {
                it.documentGroup.replace(Regex("[\\[\\]\\r\\n]"), " ").take(80)
            }
            val extra = (entry.sources.size - 2).coerceAtLeast(0)
            val chunk = "[MEMORY-ROLLUP.md | $labels${if (extra > 0) "; +$extra groups" else ""}; provenance=unknown]\n" + entry.rendered()
            val separator = if (chunks.isEmpty()) 0 else 2
            val lines = chunk.lines().size + separator
            val bytes = MemoryRuleProjection.bytes(chunk) + separator
            if (usedLines.toLong() + lines <= maxLines.coerceAtLeast(0) &&
                usedBytes.toLong() + bytes <= maxBytes.coerceAtLeast(0)) {
                chunks.add(chunk)
                selected.add(entry)
                usedLines += lines
                usedBytes += bytes
            }
        }
        val text = chunks.joinToString("\n\n")
        return Result(selected, matches.size, matches.size - selected.size, text,
            if (text.isEmpty()) 0 else text.lines().size, MemoryRuleProjection.bytes(text))
    }
}
