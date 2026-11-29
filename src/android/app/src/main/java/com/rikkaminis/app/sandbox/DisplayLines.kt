package com.rikkaminis.app.sandbox

/**
 * Display-line plumbing for streamed shell output.
 *
 * The persistent-shell reader hands the display layer one *read chunk* at a
 * time, and a chunk boundary routinely falls in the middle of a line: the
 * marker scan withholds the trailing `markerPattern.length - 1` characters of
 * every chunk so a completion marker split across reads is still detected
 * (see [internalScanMarker]). Feeding that truncated text straight to a
 * "here is a line" callback therefore emitted the unterminated tail as if it
 * were a complete line, and the next chunk's continuation started a new one —
 * phantom line breaks in the middle of words ("Deleted branch fix/audi" /
 * "t-0909-b22 (was 54e" / "ade2)."). See [splitDisplayLines].
 *
 * [DisplayLineBuffer] is also the ONE place the *size* of the display window is
 * bounded. The 2026-11-30 device regression: a command printed 300,000
 * characters with no newline; the tool result was correctly truncated to
 * 256,000 bytes, but the *display* path fed the untruncated single row into a
 * `Text`, and `LineBreaker.nComputeLineBreaksWithHelperIndex` grew native RSS
 * by ~2.4 GB in 9 s until the process was killed (stall log). Line-count
 * limiting alone cannot prevent that — one row can be arbitrarily long.
 *
 * Bounds (all UTF-8 bytes, cuts on code-point boundaries so a surrogate pair
 * is never split):
 *  - [TOOL_OUTPUT_DISPLAY_LINE_MAX_BYTES] per row, inside the row with a
 *    visible marker that keeps both the head and the tail (the tail carries
 *    the shell's `[... bytes omitted ...]` notice and the exit trailer);
 *  - [TOOL_OUTPUT_DISPLAY_WINDOW_MAX_BYTES] for everything rendered as one
 *    `Text`, dropping the oldest rows and saying how many were dropped.
 *
 * These bound only what is laid out / stored for display. The command's real
 * output, the offload files and the model-facing tool result are untouched.
 *
 * No Android imports, so [PersistentShellTest] covers this on the JVM.
 */

/** Complete lines of a chunk plus its unterminated tail. */
internal data class DisplayLineChunk(
    val complete: List<String>,
    val pendingPartial: String,
)

/** Widest single display row. Two such rows still fit a phone screen's height
 *  budget when the window cap below allows only a handful. */
const val TOOL_OUTPUT_DISPLAY_LINE_MAX_BYTES: Int = 4 * 1024

/** Largest text handed to one `Text` for a tool block (≈16 rows at the line
 *  cap, ~800 normal log rows). Chosen so a pathological block cannot exceed
 *  the ~10 KB lazy-reveal budget by more than a few chunks. */
const val TOOL_OUTPUT_DISPLAY_WINDOW_MAX_BYTES: Int = 64 * 1024

private const val DISPLAY_TRUNCATION_MARKER = "truncated for display"

private fun utf8Length(text: String): Int = text.toByteArray(Charsets.UTF_8).size

/** Byte offset of the longest prefix of [text] whose UTF-8 size is ≤ [maxBytes]. */
private fun byteSafePrefixEnd(text: String, maxBytes: Int): Int {
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        val width = when {
            cp < 0x80 -> 1
            cp < 0x800 -> 2
            cp < 0x10000 -> 3
            else -> 4
        }
        if (bytes + width > maxBytes) return i
        bytes += width
        i += Character.charCount(cp)
    }
    return text.length
}

/** Char offset of the shortest suffix of [text] whose UTF-8 size is ≤ [maxBytes]. */
private fun byteSafeSuffixStart(text: String, maxBytes: Int): Int {
    var bytes = 0
    var i = text.length
    while (i > 0) {
        val start = text.offsetByCodePoints(i, -1)
        val cp = text.codePointAt(start)
        val width = when {
            cp < 0x80 -> 1
            cp < 0x800 -> 2
            cp < 0x10000 -> 3
            else -> 4
        }
        if (bytes + width > maxBytes) return i
        bytes += width
        i = start
    }
    return 0
}

/**
 * Bound one display row to [maxBytes] of UTF-8.
 *
 * Over-long rows keep their head AND tail around a visible marker: the head is
 * what the user started reading, the tail is where shells put
 * `[... N bytes omitted ...]` and the exit-code trailer, which must not be
 * silently cut. Cuts land between code points, so a paired surrogate survives.
 * Rows already within budget are returned unchanged (same instance).
 */
fun truncateToolOutputLineForDisplay(
    text: String,
    maxBytes: Int = TOOL_OUTPUT_DISPLAY_LINE_MAX_BYTES,
): String {
    if (maxBytes <= 0) return ""
    val total = utf8Length(text)
    if (total <= maxBytes) return text
    val marker = " …[$DISPLAY_TRUNCATION_MARKER: $total bytes > $maxBytes]… "
    val markerBytes = utf8Length(marker)
    val budget = maxBytes - markerBytes
    if (budget <= 0) return text.substring(0, byteSafePrefixEnd(text, maxBytes))
    val headBytes = budget / 2
    val tailBytes = budget - headBytes
    val headEnd = byteSafePrefixEnd(text, headBytes)
    val tailStart = byteSafeSuffixStart(text, tailBytes)
    if (tailStart <= headEnd) return text.substring(0, byteSafePrefixEnd(text, maxBytes))
    return text.substring(0, headEnd) + marker + text.substring(tailStart)
}

/**
 * The shell_execute tool-block content that may be persisted for display.
 *
 * Keeps the long-standing "prefer the longer of {streamed preview, final
 * result}" rule (the streamed preview is what the user saw finishing), but
 * bounds every row of the winner. Applied to shell_execute only — other tools
 * carry metadata banners whose shape this cap was not designed for.
 *
 * The model-facing result is a separate string and is never passed through
 * here. Old rows already in SQLite are re-bounded at render time by
 * `chunkToolOutput` / [truncateToolOutputLineForDisplay]; no migration.
 */
fun toolOutputForStorage(existingContent: String, resultContent: String): String {
    val chosen = if (existingContent.length > resultContent.length) existingContent else resultContent
    if (utf8Length(chosen) <= TOOL_OUTPUT_DISPLAY_LINE_MAX_BYTES && !chosen.contains('\n')) return chosen
    return chosen.lineSequence()
        .joinToString("\n") { truncateToolOutputLineForDisplay(it) }
}

/**
 * Split [text] into display lines, prepending [previousPartial] (the
 * unterminated tail of the previous chunk) so a line straddling a chunk
 * boundary is reassembled rather than split in two.
 *
 * **The carried tail is bounded here, before any concatenation** — the reader
 * feeds this in ~4 KB read chunks, and an unbounded `pendingPartial` made
 * every call allocate `previousPartial + text` again: a 4 MB single-line
 * command is O(N²) in allocations (2026-11-30 measurement: ~1.96 GB). Both
 * the incoming [previousPartial] and the returned tail pass
 * [truncateToolOutputLineForDisplay], so the per-call working string is at
 * most `cap + read-chunk`. A complete line is returned whole only if it fits
 * the same cap; the caller ([DisplayLineBuffer]) bounds what is displayed.
 *
 * @return the `'\n'`-terminated lines plus the new unterminated tail (empty
 *   when [text] ends with `'\n'`). An empty [text] changes nothing.
 */
internal fun splitDisplayLines(previousPartial: String, text: String): DisplayLineChunk {
    val previous = truncateToolOutputLineForDisplay(previousPartial)
    if (text.isEmpty()) return DisplayLineChunk(emptyList(), previous)
    val combined = previous + text
    val parts = combined.split('\n')
    return if (combined.endsWith('\n')) {
        // split() leaves an empty element after the final '\n'.
        DisplayLineChunk(parts.dropLast(1), "")
    } else {
        DisplayLineChunk(parts.dropLast(1), truncateToolOutputLineForDisplay(parts.last()))
    }
}

/**
 * Rolling window of the last [maxLines] display lines of one tool block.
 *
 * [onPartialLine] *replaces* the trailing fragment — a terminal appends to the
 * current line, it never starts a new one. [onCompleteLine] commits a line and
 * supersedes any pending fragment, which is that same line's prefix. Both
 * entry points store the row already bounded by
 * [truncateToolOutputLineForDisplay], so a growing no-newline tail cannot
 * re-allocate the full raw line on every read chunk.
 */
internal class DisplayLineBuffer(private val maxLines: Int = 50) {
    private class Row(val text: String, val bytes: Int)

    private val committed = ArrayDeque<Row>()
    private var committedBytes = 0
    private var partial: Row? = null

    private fun row(line: String): Row {
        val bounded = truncateToolOutputLineForDisplay(line)
        return Row(bounded, utf8Length(bounded))
    }

    fun onCompleteLine(line: String) {
        partial = null // completed form supersedes it
        val r = row(line)
        committed.addLast(r)
        committedBytes += r.bytes
        while (committed.size > maxLines) committedBytes -= committed.removeFirst().bytes
    }

    fun onPartialLine(line: String) {
        partial = row(line)
    }

    fun render(): String {
        if (committed.isEmpty() && partial == null) return ""
        val rows = ArrayList<Row>(committed.size + 1)
        rows.addAll(committed)
        partial?.let(rows::add)
        var start = (rows.size - maxLines).coerceAtLeast(0)
        var bytes = 0
        for (i in start until rows.size) bytes += rows[i].bytes + 1
        // Keep at least the newest row; reserve a little room for the notice.
        while (bytes > TOOL_OUTPUT_DISPLAY_WINDOW_MAX_BYTES - 64 && rows.size - start > 1) {
            bytes -= rows[start].bytes + 1
            start++
        }
        val body = rows.subList(start, rows.size).joinToString("\n") { it.text }
        return if (start > 0) "…[$start earlier display lines omitted]\n$body" else body
    }
}
