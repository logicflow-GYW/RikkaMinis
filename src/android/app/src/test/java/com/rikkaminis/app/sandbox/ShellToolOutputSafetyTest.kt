package com.rikkaminis.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.rikkaminis.app.ui.chat.LAZY_TOOL_CHUNK_BYTE_CAP
import com.rikkaminis.app.ui.chat.chunkToolOutput
import com.rikkaminis.app.ui.chat.initialRevealChunks
import com.rikkaminis.app.ui.chat.revealedChunks
import com.rikkaminis.app.ui.chat.resetDisplayBuffer
import com.rikkaminis.app.ui.chat.streamedLinesForDisplay
import com.rikkaminis.app.ui.chat.toolOutputLineOffsets
import java.io.File

/**
 * Device regression for the 300,021-character unterminated shell row that
 * reached `StaticLayout`/`LineBreaker` and grew native memory by ~2.4 GB
 * (memspike/stall logs, 2026-11-30 01:27).
 *
 * Every expectation below is a literal. Nothing is derived from the constants
 * under test, so a mutation cannot move the expectation along with it.
 */
class ShellToolOutputSafetyTest {
    private val long = "A".repeat(300_021)
    private val rowMarker = "[truncated for display"
    private val windowMarker = "earlier display lines omitted"

    private fun source(rel: String): String {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            for (prefix in listOf("", "src/android/app/")) {
                val file = File(dir, prefix + rel)
                if (file.isFile) return file.readText()
            }
            dir = dir.parentFile
        }
        error("cannot locate $rel")
    }

    /** UTF-16 surrogate-pair validity: no lone high/low code unit anywhere. */
    private fun assertNoLoneSurrogate(text: String) {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue("lone high surrogate at $i", i + 1 < text.length && Character.isLowSurrogate(text[i + 1]))
                i += 2
            } else {
                assertFalse("lone low surrogate at $i", Character.isLowSurrogate(c))
                i++
            }
        }
    }

    private fun assertBounded(output: String) {
        val rows = output.split('\n')
        assertTrue("rows=${rows.size}", rows.size <= 50)
        for (row in rows) assertTrue("row UTF-8 bytes=${row.toByteArray(Charsets.UTF_8).size}", row.toByteArray(Charsets.UTF_8).size <= 4_096)
        assertNoLoneSurrogate(output)
        if (output.toByteArray(Charsets.UTF_8).size > 4_096) {
            assertTrue("visible truncation marker missing", output.contains(rowMarker) || output.contains(windowMarker))
        }
    }

    @Test
    fun `completed and unterminated 300k rows are capped identically`() {
        for (partial in listOf(false, true)) {
            val buf = DisplayLineBuffer()
            if (partial) buf.onPartialLine(long) else buf.onCompleteLine(long)
            val rendered = buf.render()
            assertBounded(rendered)
            assertFalse(rendered.contains(long))
            assertTrue(rendered.toByteArray(Charsets.UTF_8).size <= 4_096)
        }
    }

    @Test
    fun `streamed callback caps the no-newline frame before the host sees it`() {
        val displayed = streamedLinesForDisplay(long, "long-line-stream", isPartial = true)
        assertNotNull(displayed)
        assertBounded(displayed!!)
        assertFalse(displayed.contains(long))
        assertEquals(300_021, long.length)
        resetDisplayBuffer("long-line-stream")
    }

    @Test
    fun `growing partial never stacks markers or leaks the raw row`() {
        val buf = DisplayLineBuffer()
        buf.onPartialLine("B".repeat(4_200))
        assertEquals(1, Regex(Regex.escape(rowMarker)).findAll(buf.render()).count())
        buf.onPartialLine("B".repeat(9_000))
        assertEquals(1, Regex(Regex.escape(rowMarker)).findAll(buf.render()).count())
        buf.onCompleteLine("B".repeat(9_000))
        val rendered = buf.render()
        assertEquals(1, Regex(Regex.escape(rowMarker)).findAll(rendered).count())
        assertBounded(rendered)
        assertTrue(rendered.endsWith("B".repeat(16)))
    }

    @Test
    fun `multibyte boundaries keep valid surrogate pairs`() {
        for (prefix in listOf("é", "你", "🙂")) {
            val output = truncateToolOutputLineForDisplay("A".repeat(4_000) + prefix + long)
            assertBounded(output)
            assertTrue(output.toByteArray(Charsets.UTF_8).size <= 4_096)
        }
        val emojiOnly = truncateToolOutputLineForDisplay("🙂".repeat(3_000))
        assertBounded(emojiOnly)
        assertNoLoneSurrogate(emojiOnly)
        assertFalse(emojiOnly.contains("🙂".repeat(3_000)))
    }

    /**
     * Negative control: a naive cut by UTF-16 code units through a surrogate
     * pair produces a lone high surrogate (Java's UTF-8 *byte* decoder would
     * replace the malformed bytes with U+FFFD, so the control must be the
     * char-count cut the code under test used to make).
     */
    @Test
    fun `surrogate detector catches a naive char count slice`() {
        val text = "A".repeat(4_093) + "🙂"
        val naive = text.substring(0, 4_094)
        var lone = false
        var i = 0
        while (i < naive.length) {
            val c = naive[i]
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= naive.length || !Character.isLowSurrogate(naive[i + 1])) lone = true
                i += 2
            } else {
                if (Character.isLowSurrogate(c)) lone = true
                i++
            }
        }
        assertTrue("the control cut must split the pair", lone)
        val safe = truncateToolOutputLineForDisplay(text, maxBytes = 4_095)
        assertNoLoneSurrogate(safe)
        assertTrue(safe.toByteArray(Charsets.UTF_8).size <= 4_095)
        assertTrue(safe.endsWith("🙂"))
    }

    @Test
    fun `short rows including the exact byte boundary are untouched`() {
        for (text in listOf("", "abc\n", "A".repeat(3), "A".repeat(4_096), "你".repeat(1_365) + "A")) {
            assertEquals(text, truncateToolOutputLineForDisplay(text))
        }
        assertEquals("line1\nline2", toolOutputForStorage("line1\nline2", "x"))
    }

    @Test
    fun `fifty line window stays bounded with very long rows`() {
        val buf = DisplayLineBuffer()
        repeat(60) { buf.onCompleteLine("A".repeat(8_000) + it) }
        val rendered = buf.render()
        assertTrue(rendered.lines().size <= 50)
        assertBounded(rendered)
        assertTrue(rendered.toByteArray(Charsets.UTF_8).size <= 65_536)
        assertTrue(rendered.startsWith("…["))
    }

    @Test
    fun `storage keeps the longer source but bounds every row`() {
        for (existing in listOf(long, "safe\n" + long, long + "\n" + "tail")) {
            for (result in listOf(long, "short")) {
                val persisted = toolOutputForStorage(existing, result)
                assertBounded(persisted)
                assertFalse(persisted.contains(long))
            }
        }
        assertEquals("result", toolOutputForStorage("", "result"))
        assertEquals("same", toolOutputForStorage("same", "same"))
        val ordinary = (1..80).joinToString("\n") { "log line $it" }
        assertEquals(ordinary, toolOutputForStorage(ordinary, "shorter"))
        assertTrue(toolOutputForStorage(long, "short").length < 9_000)
    }

    @Test
    fun `legacy database row is re-bounded at render time`() {
        val chunks = chunkToolOutput(long)
        assertEquals(1, chunks.size)
        assertTrue(chunks[0].toByteArray(Charsets.UTF_8).size <= 4_096)
        assertTrue(chunks[0].contains(rowMarker))
        assertEquals(1, initialRevealChunks(chunks))
        val joined = chunks.take(initialRevealChunks(chunks)).joinToString("\n")
        assertTrue(joined.toByteArray(Charsets.UTF_8).size <= 10 * 1024)
        assertFalse(joined.contains(long))
    }

    @Test
    fun `ordinary forty line chunking and reveal counts are unchanged`() {
        val sixty = (1..60).joinToString("\n") { "line $it" }
        val chunks = chunkToolOutput(sixty)
        assertEquals(2, chunks.size)
        assertEquals(60, chunks.sumOf { it.lines().size })
        assertEquals(2, initialRevealChunks(chunks))
        assertEquals(sixty, chunks.joinToString("\n"))
        assertEquals(1, chunkToolOutput((1..40).joinToString("\n") { "line $it" }).size)
        assertEquals(0, initialRevealChunks(emptyList()))
    }

    @Test
    fun `many medium rows cannot exceed a chunk budget`() {
        val raw = (0 until 120).joinToString("\n") { "row$it " + "x".repeat(2_000) }
        val chunks = chunkToolOutput(raw)
        assertTrue(chunks.size > 3)
        for (chunk in chunks) {
            assertTrue("chunk bytes=${chunk.toByteArray(Charsets.UTF_8).size}", chunk.toByteArray(Charsets.UTF_8).size <= LAZY_TOOL_CHUNK_BYTE_CAP)
            assertNoLoneSurrogate(chunk)
        }
        assertEquals(raw, chunks.joinToString("\n"))
    }

    @Test
    fun `non BMP rows survive chunking`() {
        val raw = "🙂".repeat(5_000) + "\nTAIL"
        val chunks = chunkToolOutput(raw)
        for (chunk in chunks) assertNoLoneSurrogate(chunk)
        assertTrue(chunks.joinToString("\n").endsWith("TAIL"))
    }

    @Test
    fun `four MB single line keeps the carried partial bounded at every read boundary`() {
        val raw = "x".repeat(4_000_000)
        var pending = ""
        var naive = ""
        var maxPartial = 0
        var maxComplete = 0
        var i = 0
        while (i < raw.length) {
            val end = minOf(i + 4_096, raw.length)
            val text = raw.substring(i, end)
            i = end
            val chunk = splitDisplayLines(pending, text)
            pending = chunk.pendingPartial
            naive += text
            maxPartial = maxOf(maxPartial, pending.toByteArray(Charsets.UTF_8).size)
            for (line in chunk.complete) {
                maxComplete = maxOf(maxComplete, line.toByteArray(Charsets.UTF_8).size)
            }
        }
        // The unbounded accumulation this replaces really is the 4 MB string.
        assertEquals(4_000_000, naive.length)
        assertTrue("pending bytes=${pending.toByteArray(Charsets.UTF_8).size}", pending.toByteArray(Charsets.UTF_8).size <= 4_096)
        assertTrue("max partial bytes=$maxPartial", maxPartial <= 4_096)
        assertTrue("max complete line bytes=$maxComplete", maxComplete <= 4_096)
        assertNoLoneSurrogate(pending)
    }

    @Test
    fun `reveal emits each chunk as its own bounded text and never joins them`() {
        val five = (1..5).map { "A".repeat(8 * 1024) } // each exactly at the chunk cap
        val initial = revealedChunks(five, initialRevealChunks(five))
        assertEquals(1, initial.size) // first ~8 KiB; the second pushes past the 10 KiB window
        assertTrue("initial window bytes=${initial.sumOf { it.toByteArray(Charsets.UTF_8).size }}", initial.sumOf { it.toByteArray(Charsets.UTF_8).size } <= 10 * 1024)
        for (chunk in initial) assertTrue(chunk.toByteArray(Charsets.UTF_8).size <= 8 * 1024)
        val all = revealedChunks(five, five.size)
        assertEquals(five, all)
        assertEquals(5, all.size) // five Texts, never one ~40 KiB AnnotatedString
        for (chunk in all) assertTrue("text bytes=${chunk.toByteArray(Charsets.UTF_8).size}", chunk.toByteArray(Charsets.UTF_8).size <= 8 * 1024)
        assertTrue(revealedChunks(emptyList(), 5).isEmpty())
        assertNoLoneSurrogate(all.joinToString("\n"))
    }

    @Test
    fun `wiring reaches the real render and persistence sites`() {
        val display = source("src/android/app/src/main/java/com/rikkaminis/app/sandbox/DisplayLines.kt")
        assertTrue(display.contains("truncateToolOutputLineForDisplay(line)"))
        assertTrue(display.contains("TOOL_OUTPUT_DISPLAY_WINDOW_MAX_BYTES"))
        val shell = source("src/android/app/src/main/java/com/rikkaminis/app/sandbox/PersistentShell.kt")
        assertTrue(shell.contains("val osc = drainOscMarkers(cb.pendingOscCarry, text)"))
        assertTrue(shell.contains("val chunk = splitDisplayLines(cb.pendingPartial, osc.visible)"))
        // Order is the fix: the protocol pass must run BEFORE the display split,
        // otherwise the row cap cuts a marker out of an over-long row.
        assertTrue(
            "OSC extraction must precede the display split",
            shell.indexOf("drainOscMarkers(cb.pendingOscCarry, text)") <
                shell.indexOf("splitDisplayLines(cb.pendingPartial, osc.visible)"),
        )
        assertTrue(shell.contains("if (partial.isNotEmpty()) callback(partial, true)"))
        val stream = source("src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatShellExecution.kt")
        assertTrue(stream.contains("if (isPartial) buf.onPartialLine(cleanedLine) else buf.onCompleteLine(cleanedLine)"))
        val engine = source("src/android/app/src/main/java/com/rikkaminis/app/ui/chat/AgentLoopEngine.kt")
        assertTrue(engine.contains("toolOutputForStorage(existingContent, resultContent)"))
        assertTrue(engine.contains("content = outputForLLM"))
        val detail = source("src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatToolDetailUI.kt")
        assertTrue(detail.contains("val chunks = remember(bodyText) { chunkToolOutput(bodyText) }"))
        assertTrue(detail.contains("val shownChunks = remember(bodyText, revealed) { revealedChunks(chunks, revealed) }"))
        assertTrue(detail.contains("shownChunks.forEach"))
        assertTrue(detail.contains("linkifyUrls("))
        assertFalse("the revealed prefix must not be joined into one Text", detail.contains("chunks.take(revealed).joinToString"))
        assertFalse(detail.contains("private fun chunkToolOutput("))
    }

    @Test
    fun `osc marker extraction and partial replacement semantics are unchanged`() {
        resetDisplayBuffer("short-stream")
        assertEquals("abc", streamedLinesForDisplay("abc", "short-stream"))
        assertEquals(null, streamedLinesForDisplay("\u001b]1337;MinisOpenURL=https://example.com\u0007", "short-stream"))
        val key = "partial-replace"
        resetDisplayBuffer(key)
        streamedLinesForDisplay("Wed", key, isPartial = true)
        assertEquals("Wed Sep  9 16:43:51 UTC 2026", streamedLinesForDisplay("Wed Sep  9 16:43:51 UTC 2026", key, isPartial = false))
        resetDisplayBuffer(key)
        resetDisplayBuffer("short-stream")
    }

    @Test
    fun `line window alone does not add an omission notice row`() {
        val buf = DisplayLineBuffer()
        val done = List(50) { "log ${it + 1}" }
        for (line in done) buf.onCompleteLine(line)
        buf.onPartialLine("live partial")
        val rendered = buf.render()
        assertEquals(done.drop(1).plus("live partial").joinToString("\n"), rendered)
        assertFalse(rendered.contains(windowMarker))
    }

    @Test
    fun `byte budget eviction still announces the rows it dropped`() {
        val buf = DisplayLineBuffer()
        repeat(50) { buf.onCompleteLine("r".repeat(3_500)) }
        val rendered = buf.render()
        assertTrue(rendered.contains(windowMarker))
        assertTrue("preview ${rendered.toByteArray(Charsets.UTF_8).size} UTF8 bytes", rendered.toByteArray(Charsets.UTF_8).size <= 64 * 1024)
    }

    @Test
    fun `osc protocol payload survives an over-long row before display truncation`() {
        // The takeover review regression: the marker sits in the middle of a
        // row wider than the display cap, so extraction must run first.
        val url = "https://example.invalid/object?opaque=" + "x".repeat(3_500)
        val raw = "z".repeat(5_200) + "\u001B]1337;MinisOpenURL=$url\u0007" + "\nafter\n"
        var carry = ""
        val urls = mutableListOf<String>()
        val visible = StringBuilder()
        for (slab in raw.chunked(4096)) {
            val d = drainOscMarkers(carry, slab)
            carry = d.carry
            urls += d.urls
            visible.append(d.visible)
        }
        assertEquals("URL delivery count=${urls.size}", listOf(url), urls)
        assertTrue(visible.toString().endsWith("\nafter\n"))
        assertFalse("raw marker leaked into display text", visible.contains("MinisOpenURL"))
        val buf = DisplayLineBuffer()
        for (line in splitDisplayLines("", visible.toString()).complete) buf.onCompleteLine(line)
        assertBounded(buf.render())
    }

    @Test
    fun `osc bel and st terminators are delivered across read boundaries`() {
        for (terminator in listOf("\u0007", "\u001B\\")) {
            val url = "https://example.invalid/path?q=ok"
            val raw = "before\n\u001B]1337;MinisOpenURL=$url$terminator\nafter\n"
            var carry = ""
            val urls = mutableListOf<String>()
            val visible = StringBuilder()
            for (slab in raw.chunked(17)) {
                val d = drainOscMarkers(carry, slab)
                carry = d.carry
                urls += d.urls
                visible.append(d.visible)
            }
            assertEquals("terminator=$terminator", listOf(url), urls)
            // The marker sat on its own line, so removal leaves a blank row;
            // the display caller drops empty rows, the buffer never sees one.
            assertEquals("before\n\nafter\n", visible.toString())
            val buf = DisplayLineBuffer()
            for (line in splitDisplayLines("", visible.toString()).complete) {
                if (line.isNotEmpty()) buf.onCompleteLine(line)
            }
            assertEquals("before\nafter", buf.render())
        }
    }

    @Test
    fun `byte capped chunks report their actual rows including a short last page`() {
        val body = List(21) { "row $it: " + "a".repeat(3_000) }.joinToString("\n")
        val chunks = chunkToolOutput(body)
        val offsets = toolOutputLineOffsets(chunks)
        assertEquals(listOf(0, 2, 4, 6, 8, 10, 12, 14, 16, 18, 20, 21), offsets.toList())
        assertEquals(10, offsets[6] - offsets[1])
        assertEquals(19, offsets.last() - offsets[1])
        assertEquals(listOf(0), toolOutputLineOffsets(emptyList()).toList())
        assertEquals(listOf(0, 41), toolOutputLineOffsets(chunkToolOutput("r\n".repeat(40))).let { listOf(it.first(), it.last()) })
    }

    @Test
    fun `unterminated osc cannot hide the next line or swallow the next marker`() {
        val url = "https://example.invalid/object?opaque=" + "x".repeat(3_500)
        val unfinished = "\u001B]1337;MinisOpenURL=unfinished"
        val valid = "\u001B]1337;MinisOpenURL=$url\u0007"
        for (separator in listOf("", "\nnormal stdout\n")) {
            val visible = StringBuilder()
            val urls = mutableListOf<String>()
            var carry = ""
            val prefix = "z".repeat(5_200) + unfinished + separator
            for (slab in (prefix + valid + "\nafter\n").chunked(4_096)) {
                val parsed = drainOscMarkers(carry, slab)
                carry = parsed.carry
                visible.append(parsed.visible)
                urls += parsed.urls
            }
            assertEquals("one exact URL must survive", 1, urls.size)
            assertTrue(url == urls.single())
            assertEquals("", carry)
            assertEquals(prefix + "\nafter\n", visible.toString())
        }
        val plain = drainOscMarkers(unfinished, "\nnormal stdout\n")
        assertEquals(unfinished + "\nnormal stdout\n", plain.visible)
        assertEquals("", plain.carry)
        assertTrue(plain.urls.isEmpty())
    }

    @Test
    fun `unterminated osc payload is dropped after the protocol carry cap`() {
        var carry = ""
        val visible = StringBuilder()
        var delivered = 0
        val payload = "\u001B]1337;MinisOpenURL=https://example.invalid/" + "y".repeat(20_000)
        for (slab in payload.chunked(4_096)) {
            val d = drainOscMarkers(carry, slab)
            assertTrue("carry=${d.carry.length} > cap", d.carry.length <= MAX_OSC_PROTOCOL_CARRY_CHARS)
            carry = d.carry
            delivered += d.urls.size
            visible.append(d.visible)
        }
        assertEquals(0, delivered)
        assertTrue("carry should be released once past the cap", carry.isEmpty())
        assertFalse(visible.contains("MinisOpenURL"))
    }
}
