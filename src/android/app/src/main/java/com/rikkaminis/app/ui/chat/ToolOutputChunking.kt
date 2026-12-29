package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.sandbox.truncateToolOutputLineForDisplay

/**
 * Chunking for the tool-detail sheet's lazy reveal.
 *
 * Kept as a pure file (no Compose) so the real code is JVM-testable. The
 * 2026-11-30 regression showed that line grouping alone is not a size bound:
 * one 300,021-character row was still one "chunk" and was handed to
 * `StaticLayout` in full. Every row now goes through
 * [truncateToolOutputLineForDisplay] (which also re-bounds rows already stored
 * by older app versions), and a chunk additionally caps its total bytes.
 * Ordinary rows keep the historical 40-line grouping byte-for-byte.
 */

internal const val LAZY_TOOL_CHUNK_LINES = 40
internal const val LAZY_TOOL_INITIAL_CHUNKS = 5 // ~200 lines
internal const val LAZY_TOOL_BATCH_CHUNKS = 5 // +200 lines per reveal
internal const val LAZY_TOOL_INITIAL_BYTE_CAP = 10 * 1024 // first window ~10KB

/** One layout `Text` is never larger than this. **Smaller than the 10 KiB
 *  first-reveal budget** — a single chunk can therefore never exceed the
 *  historical initial window, which is what makes the initial view bounded
 *  even when the very first row is over-long. At the per-row cap (4 KB) a
 *  chunk holds up to 2 rows; ordinary log rows still get their full 40. */
internal const val LAZY_TOOL_CHUNK_BYTE_CAP = 8 * 1024

/** Split [text] into ordered chunks of at most [LAZY_TOOL_CHUNK_LINES] rows,
 *  hard-capped at [LAZY_TOOL_CHUNK_BYTE_CAP] UTF-8 bytes. Rows are bounded
 *  individually first, so the old-database case (one giant stored row) cannot
 *  reintroduce an enormous `Text`. Chunks are joined with "\n" for display,
 *  which reproduces the source exactly for ordinary text. */
internal fun chunkToolOutput(text: String): List<String> {
    if (text.isEmpty()) return emptyList()
    val rows = text.split("\n")
    val out = ArrayList<String>((rows.size / LAZY_TOOL_CHUNK_LINES) + 1)
    val buffer = StringBuilder()
    var bufferedRows = 0
    var bufferedBytes = 0

    fun flush() {
        if (bufferedRows == 0) return
        out.add(buffer.toString())
        buffer.setLength(0)
        bufferedRows = 0
        bufferedBytes = 0
    }

    for (raw in rows) {
        val row = truncateToolOutputLineForDisplay(raw)
        val rowBytes = row.toByteArray(Charsets.UTF_8).size + 1 // '\n'
        if (bufferedRows > 0 && (bufferedRows >= LAZY_TOOL_CHUNK_LINES || bufferedBytes + rowBytes > LAZY_TOOL_CHUNK_BYTE_CAP)) {
            flush()
        }
        if (bufferedRows > 0) {
            buffer.append('\n')
            bufferedBytes += 1
        }
        buffer.append(row)
        bufferedRows += 1
        bufferedBytes += rowBytes - 1
    }
    flush()
    return out
}

/** Row totals at each chunk boundary (index 0 is the empty prefix). */
internal fun toolOutputLineOffsets(chunks: List<String>): IntArray {
    val offsets = IntArray(chunks.size + 1)
    chunks.forEachIndexed { i, chunk ->
        offsets[i + 1] = offsets[i] + 1 + chunk.count { it == '\n' }
    }
    return offsets
}

/**
 * The chunks that should be laid out right now.
 *
 * Each element is a separate bounded `Text` — the sheet NEVER joins the
 * revealed prefix into one long string. Joining `chunks.take(revealed)` back
 * together is exactly what made the 2026-11-30 fix incomplete: five 8 KiB
 * chunks produced one ~40 KiB `AnnotatedString`, and "Load all" rebuilt the
 * whole block as one string regardless of the per-chunk cap. Every element
 * returned here is already ≤ [LAZY_TOOL_CHUNK_BYTE_CAP].
 */
internal fun revealedChunks(chunks: List<String>, revealed: Int): List<String> {
    if (chunks.isEmpty()) return emptyList()
    val count = revealed.coerceIn(1, chunks.size)
    return chunks.take(count)
}

/** Initial reveal count: up to [LAZY_TOOL_INITIAL_CHUNKS], further clamped so
 *  the first window stays **at or under** [LAZY_TOOL_INITIAL_BYTE_CAP].
 *
 * The cap is checked *before* adding a chunk: returning the chunk that
 * crossed the budget made the initial window up to `cap + one chunk`. Chunks
 * are individually ≤ [LAZY_TOOL_CHUNK_BYTE_CAP] (< the cap), so at least the
 * first chunk is always shown — [coerceAtLeast(1)] cannot select an unbounded
 * row. Counts chunks, not source lines. */
internal fun initialRevealChunks(chunks: List<String>): Int {
    if (chunks.isEmpty()) return 0
    var count = 0
    var bytes = 0
    for (chunk in chunks.take(LAZY_TOOL_INITIAL_CHUNKS)) {
        val chunkBytes = chunk.toByteArray(Charsets.UTF_8).size
        if (count > 0 && bytes + chunkBytes > LAZY_TOOL_INITIAL_BYTE_CAP) break
        bytes += chunkBytes
        count++
    }
    return count.coerceAtLeast(1)
}

/** Equivalent to lines().takeLast(80).joinToString("\n"), including a
 * trailing empty line. Only split/normalize the retained suffix for CRs. */
internal fun toolOutputTail(output: String): String {
    var remaining = 80
    var start = 0
    var i = output.lastIndex
    while (i >= 0) {
        val c = output[i]
        if (c == '\n' || c == '\r') {
            if (--remaining == 0) {
                start = i + 1
                break
            }
            if (c == '\n' && i > 0 && output[i - 1] == '\r') i--
        }
        i--
    }
    val tail = output.substring(start)
    return if ('\r' in tail) tail.lineSequence().joinToString("\n") else tail
}
