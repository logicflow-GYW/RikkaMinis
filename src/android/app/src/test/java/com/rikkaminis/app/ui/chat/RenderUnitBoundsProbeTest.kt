package com.rikkaminis.app.ui.chat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RenderUnitBoundsProbeTest {
    private fun rendered(blocks: List<MdBlock>): List<String> = markdownReadUnits(blocks).map { unit ->
        unit.range?.let { unit.block.raw.substring(it.first, it.last + 1) } ?: unit.block.raw
    }
    @Test fun markdownSingleLongLineIsBoundedBeforeLayout() = runBlocking {
        val raw = "A".repeat(300_000)
        val chunks = rendered(parseMarkdownBlocks(raw))
        assertEquals(raw, chunks.joinToString(""))
        assertTrue(chunks.maxOf { it.length } <= 4_000)
    }
    @Test fun markdownNonBlankLinesAreOneParagraphButBoundedBeforeLayout() = runBlocking {
        val raw = List(3_000) { "z".repeat(99) }.joinToString("\n")
        val blocks = parseMarkdownBlocks(raw)
        assertEquals(1, blocks.size)
        val chunks = rendered(blocks)
        assertEquals(raw, chunks.joinToString(""))
        assertTrue(chunks.maxOf { it.length } <= 4_000)
    }
    @Test fun longHeadingUsesRawFallbackAndCodeKeepsItsHeader() = runBlocking {
        val heading = parseMarkdownBlocks("# " + "H".repeat(9_000))
        assertTrue(rendered(heading).maxOf { it.length } <= 4_000)
        val blocks = parseMarkdownBlocks("```txt\n" + "C".repeat(9_000) + "\n```")
        val code = blocks.single() as MdBlock.CodeBlock
        // Code uses its own copy header and delegates only its visible body.
        assertSame(code, markdownReadUnits(blocks).single().block)
        assertNull(markdownReadUnits(blocks).single().range)
        assertTrue(needsBoundedTextReader(code.code))
    }
    @Test fun sameSizeShortParagraphsStillUseStyledRenderer() = runBlocking {
        val body = List(3_000) { "**bold** " + "z".repeat(89) }.joinToString("\n\n")
        assertEquals(299_998, body.length)
        val blocks = parseMarkdownBlocks(body)
        assertEquals(3_000, blocks.size)
        val units = markdownReadUnits(blocks)
        assertTrue(units.indices.all { units[it].block === blocks[it] && units[it].range == null })
    }
    @Test fun copiesDistantSlicesOfOneRawBlockWithoutAddingNewlines() = runBlocking {
        val text = "水😀".repeat(5_000)
        val units = markdownReadUnits(parseMarkdownBlocks(text))
        val first = units.first().slice
        val last = units.last().slice
        val expected = text.substring(3, last!!.range.first + 6)
        assertEquals(expected, copyRawReadSpan(first, 3, last, 6))
        assertEquals(expected, copyRawReadSpan(last, 6, first, 3))
        val differentOccurrence = markdownReadUnits(parseMarkdownBlocks(text)).last().slice
        assertNull(copyRawReadSpan(first, 3, differentOccurrence, 6))
    }
    @Test fun toolTailKeepsOrdinaryRecentLinesAndCapsHugeEmojiText() {
        assertEquals("B\nC", boundedDisplayTail("A\r\nB\r\nC", 2))
        val raw = "x".repeat(6_000) + "😀" + "t".repeat(3_998)
        val tail = boundedDisplayTail(raw, 12)
        assertTrue(tail.length <= 4_000)
        assertEquals("…" + "t".repeat(3_998), tail)
        assertEquals(10_000, raw.length)
    }
    @Test fun csvSourceReaderKeepsOriginalSeparatorsAndOnlyKeptRows() {
        val file = java.io.File.createTempFile("render-budget", ".csv")
        try {
            val wide = "\"a,b\"," + List(32) { "$it" }.joinToString(",") + "\r\n"
            file.writeText(wide + "third\r\n")
            val slice = com.rikkaminis.app.ui.sandbox.readCsvPreviewSlice(file, ',', 1)
            assertEquals(wide, slice.source)
            assertEquals("a,b", slice.rows.single().first())
            assertTrue(slice.rowTruncated)
            assertFalse(slice.byteTruncated)
            val long = "中".repeat(5_000) + "\tq\r"
            file.writeText(long + "x".repeat(512_000))
            val tsv = com.rikkaminis.app.ui.sandbox.readCsvPreviewSlice(file, '\t', 3)
            assertEquals(long, tsv.source)
            assertTrue(tsv.byteTruncated)
            assertEquals(2, tsv.rows.single().size)
        } finally { file.delete() }
    }
    @Test fun csvColumnAndRowLayoutBudgetsHaveExactEdges() {
        assertFalse(csvNeedsSourceReader(listOf(List(32) { "" })))
        assertTrue(csvNeedsSourceReader(listOf(List(33) { "" })))
        assertFalse(csvNeedsSourceReader(listOf(listOf("a".repeat(2_000), "b".repeat(2_000)))))
        assertTrue(csvNeedsSourceReader(listOf(listOf("a".repeat(2_000), "b".repeat(2_001)))))
    }
    @Test fun ordinaryMarkdownBlocksKeepExactIdentityAndStyleRoute() = runBlocking {
        val blocks = parseMarkdownBlocks("# Title\n\n普通 **粗体** [link](https://example.com)\n\n```kt\nval x = 1\n```")
        val units = markdownReadUnits(blocks)
        assertEquals(blocks.size, units.size)
        for (i in blocks.indices) { assertSame(blocks[i], units[i].block); assertNull(units[i].range) }
    }
    @Test fun plainReaderBoundaryDoesNotUseReadCapAsLayoutCap() {
        assertFalse(needsBoundedTextReader("x".repeat(4_000)))
        assertTrue(needsBoundedTextReader("x".repeat(4_001)))
        assertTrue(needsBoundedTextReader("x".repeat(512_000)))
    }
    @Test fun readerRangesAreLosslessAtEveryUnicodeBoundary() {
        for (raw in listOf("x".repeat(3_999) + "😀" + "中".repeat(6_000), "a\r\nb\n\n".repeat(2_000))) {
            val ranges = ThinkingReadPlanner.chunks(raw)
            val chunks = ranges.map { raw.substring(it.first, it.last + 1) }
            assertEquals(raw, chunks.joinToString(""))
            for (chunk in chunks) {
                assertTrue(chunk.length <= 4_000)
                assertFalse(chunk.first().isLowSurrogate())
                assertFalse(chunk.last().isHighSurrogate())
            }
        }
    }
    @Test fun csvWideOrLongCellUsesSourceReaderBeforeEagerColumns() {
        assertFalse(csvNeedsSourceReader(listOf(listOf("a", "b"))))
        assertTrue(csvNeedsSourceReader(listOf(List(1_001) { "" })))
        assertTrue(csvNeedsSourceReader(listOf(listOf("x".repeat(300_000), "ok"))))
    }
    @Test fun titleIsBoundedWithoutChangingCommand() {
        val command = "x".repeat(3_999) + "😀" + "tail".repeat(1000)
        val label = boundedDisplayLabel(command)
        assertTrue(label.length <= 4_000)
        assertTrue(label.endsWith("…"))
        assertEquals(8_001, command.length)
        assertFalse(label.dropLast(1).last().isHighSurrogate())
    }
    @Test fun readerChunksReconstructSourceAcrossNewlineBoundaries() {
        // Paragraph text: every non-final chunk ends at a real newline.
        val raw = List(1_200) { "段落$it " + "文".repeat(40) }.joinToString("\n")
        val ranges = ThinkingReadPlanner.chunks(raw)
        assertTrue(ranges.size >= 4)
        val shown = ranges.mapIndexed { i, r -> readerDisplayChunk(raw, r, i == ranges.lastIndex) }
        assertEquals(raw, shown.joinToString("\n"))
        assertTrue(shown.dropLast(1).none { it.endsWith("\n") })
        // CRLF: dropping only the '\n' leaves the '\r' for the host join.
        val crlf = List(1_200) { "line$it " + "x".repeat(40) }.joinToString("\r\n")
        val crlfRanges = ThinkingReadPlanner.chunks(crlf)
        val crlfShown = crlfRanges.mapIndexed { i, r -> readerDisplayChunk(crlf, r, i == crlfRanges.lastIndex) }
        assertEquals(crlf, crlfShown.joinToString("\n"))
        // A final chunk keeps its own trailing newline; a mid-line split has none to trade.
        val tail = "a".repeat(10) + "\n"
        assertEquals("a".repeat(10) + "\n", readerDisplayChunk(tail, 0 until tail.length, true))
        val unbroken = "b".repeat(9_000)
        val u = ThinkingReadPlanner.chunks(unbroken)[0]
        assertEquals(unbroken.substring(u.first, u.last + 1), readerDisplayChunk(unbroken, u, false))
    }
    @Test fun boundedDisplayLabelKeepsOrdinaryUnicodeTitlesIdentical() {
        for (title in listOf("读文件", "Run tests 🚀", "translate 中文 to English")) {
            assertEquals(title, boundedDisplayLabel(title))
        }
        val unpaired = "a".repeat(3_998) + "😀" + "b".repeat(5_000)
        val label = boundedDisplayLabel(unpaired)
        assertTrue(label.length <= 4_000)
        assertTrue(label.endsWith("…"))
        assertFalse(label.dropLast(1).last().isHighSurrogate())
        assertEquals(unpaired, unpaired)
    }
    @Test fun promptPasteSplitKeepsOriginalSendingAndHistoryCoordinates() {
        val prompt = "P".repeat(12_000); val paste = "Q".repeat(6_000)
        val body = prompt + "\n\n" + paste
        val split = splitMessageBody(body, 12_002)
        assertEquals(prompt, split.prompt); assertEquals(paste, split.paste)
        assertTrue(shouldCollapseMessage(split.prompt.length, false, 4_000))
        assertTrue(shouldCollapseMessage(split.paste!!.length, false, 4_000))
        assertEquals(600, foldPreview(split.prompt, 599).length)
        assertEquals(prompt + "\n\n" + paste, body)
    }
}
