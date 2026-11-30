package com.rikkaminis.app.ui.chat

/** Layout budgets, in UTF-16 code units (not the independent file UTF-8 read cap). */
internal const val RENDER_UNIT_MAX_CHARS = ThinkingReadPlanner.CHUNK_CHARS
internal const val CSV_EAGER_MAX_COLUMNS = 32

internal fun needsBoundedTextReader(text: String): Boolean = text.length > RENDER_UNIT_MAX_CHARS

/** One raw block's identity is per occurrence, even if two blocks have equal text. */
class RawReadSource internal constructor(internal val text: String)

/** Coordinates of one displayed slice; copying across slices never inserts a newline. */
data class RawReadSlice internal constructor(internal val source: RawReadSource, internal val range: IntRange)

internal fun copyRawReadSpan(a: RawReadSlice?, aOffset: Int, b: RawReadSlice?, bOffset: Int): String? {
    if (a == null || b == null || a.source !== b.source) return null
    val start = a.range.first + aOffset.coerceIn(0, a.range.last - a.range.first + 1)
    val end = b.range.first + bOffset.coerceIn(0, b.range.last - b.range.first + 1)
    return a.source.text.substring(minOf(start, end), maxOf(start, end))
}

/** Keep ordinary markdown on the original styled/link/media route. Only oversized
 * blocks use lossless raw ranges, before inline annotation, math or code layout. */
internal data class MarkdownReadUnit(val block: MdBlock, val slice: RawReadSlice? = null) {
    val range: IntRange? get() = slice?.range
}

internal fun markdownReadUnits(blocks: List<MdBlock>): List<MarkdownReadUnit> = blocks.flatMap { block ->
    if (block !is MdBlock.CodeBlock && needsBoundedTextReader(block.raw)) {
        val source = RawReadSource(block.raw)
        ThinkingReadPlanner.chunks(block.raw).map { MarkdownReadUnit(block, RawReadSlice(source, it)) }
    } else listOf(MarkdownReadUnit(block))
}

/** maxLines=1 does not bound either shaping work or the number of eager cells. */
internal fun csvNeedsSourceReader(rows: List<List<String>>): Boolean = rows.any { row ->
    row.size > CSV_EAGER_MAX_COLUMNS || row.sumOf { it.length.toLong() } > RENDER_UNIT_MAX_CHARS
}

/** A title is display-only. Execution, copy and terminal actions retain the original. */
internal fun boundedDisplayLabel(text: String): String =
    if (needsBoundedTextReader(text)) foldPreview(text, RENDER_UNIT_MAX_CHARS - 1) else text

/** Display text for one reader chunk. A non-final chunk that ends on a real
 *  newline drops it: the host's `SelectionContainer` re-inserts `\n` between
 *  selectables (Compose `SelectionManager.getSelectedText`), so a cross-chunk
 *  copy rebuilds the exact source bytes instead of doubling the line break.
 *  A mid-line split (unbroken run over the layout budget) has no separator to
 *  trade with; the host still copies the visible text, only that join point is
 *  not byte-identical to the source. */
internal fun readerDisplayChunk(content: String, range: IntRange, isLast: Boolean): String {
    val text = content.substring(range.first, range.last + 1)
    return if (!isLast && text.endsWith("\n")) text.dropLast(1) else text
}

/** Bound before splitting lines; preserve the old last-N-lines thumbnail for ordinary output. */
internal fun boundedDisplayTail(text: String, lineLimit: Int = Int.MAX_VALUE): String {
    var start = if (needsBoundedTextReader(text)) text.length - (RENDER_UNIT_MAX_CHARS - 1) else 0
    if (start > 0 && text[start].isLowSurrogate() && text[start - 1].isHighSurrogate()) start++
    val tail = text.substring(start)
    if (lineLimit == Int.MAX_VALUE) return if (start > 0) "…$tail" else tail
    val lines = tail.lines()
    if (lines.size > lineLimit) return lines.takeLast(lineLimit).joinToString("\n")
    val visible = lines.joinToString("\n")
    return if (start > 0) "…$visible" else visible
}
