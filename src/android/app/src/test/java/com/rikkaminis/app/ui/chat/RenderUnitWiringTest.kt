package com.rikkaminis.app.ui.chat

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Source contracts complement actual parser, reader and range tests on the JVM. */
class RenderUnitWiringTest {
    private val base = "src/android/app/src/main/java/com/rikkaminis/app/ui/"
    private fun source(path: String): String {
        val start = File(System.getProperty("user.dir"))
        val file = generateSequence(start) { it.parentFile }.map { File(it, base + path) }.first { it.isFile }
        // Strip comment lines, not URL literals. Do not count examples in KDoc.
        return file.readText().replace(Regex("/\\*[\\s\\S]*?\\*/|(?m)^\\s*//[^\\n]*"), "")
    }
    private fun between(src: String, start: String, end: String): String {
        val a = src.indexOf(start)
        val b = src.indexOf(end, a + start.length)
        assertTrue("Missing source anchors: $start / $end", a >= 0 && b > a)
        return src.substring(a, b)
    }
    private fun before(src: String, first: String, second: String) {
        val a = src.indexOf(first)
        val b = src.indexOf(second)
        assertTrue("Expected $first before $second", a >= 0 && b > a)
    }

    @Test fun markdownDocumentActuallyMaterializesEachRangeSeparately() {
        val s = between(source("chat/StreamingMarkdownText.kt"), "fun MarkdownDocument(", "private fun RenderBlock(")
        assertTrue(s.contains("markdownReadUnits(blocks)"))
        val items = s.substringAfter("items(count = units.size", "")
        assertTrue(items.contains("unit.block.raw.substring(range.first, range.last + 1)"))
        assertTrue(items.contains("MdText(text = AnnotatedString(text)"))
        assertFalse(items.contains("joinToString"))
        assertTrue(items.contains("if (range == null)"))
        assertTrue(items.contains("RenderBlock(unit.block)"))
    }
    @Test fun chatFinalRendererAndBothPrewarmPathsBudgetBeforeAnnotation() {
        val s = source("chat/StreamingMarkdownText.kt")
        val render = between(s, "private fun RenderBlock(block: MdBlock)", "is MdBlock.Heading ->")
        assertTrue(render.contains("block !is MdBlock.CodeBlock && needsBoundedTextReader(block.raw)"))
        before(render, "BoundedTextReader(block.raw)", "MarkdownParseCaches.inline")
        before(render, "return", "MarkdownParseCaches.inline")
        val warm = between(s, "fun prewarm(blocks:", "fun prewarmLiveTail(")
        before(warm, "if (needsBoundedTextReader(b.raw)) continue", "when (b)")
        val live = s.substringAfter("fun prewarmLiveTail(", "")
        before(live, "if (needsBoundedTextReader(last.raw)) return", "inlineIncremental(")
    }
    @Test fun codeBodyIsBoundedIndependentlyOfCopyAndLineFold() {
        val s = source("chat/StreamingMarkdownText.kt")
        val start = s.indexOf("clipboardManager.setText(androidx.compose.ui.text.AnnotatedString(block.code))")
        assertTrue(start >= 0)
        val code = s.substring(start).substringBefore("R.string.code_collapse")
        before(code, "if (needsBoundedTextReader(visibleCode))", "text = visibleCode")
        assertTrue(code.contains("BoundedTextReader("))
        assertTrue(code.contains("content = visibleCode"))
    }
    @Test fun promptAndPasteRemainIndependentlyBudgetedAndIdentified() {
        val s = source("chat/ChatUserMessageUI.kt")
        val prompt = between(s, "if (split.prompt.isNotBlank())", "content = split.paste")
        assertTrue(prompt.contains("LargeContentGuard("))
        assertTrue(prompt.contains("content = split.prompt"))
        assertTrue(prompt.contains("stableKey = \"prompt:${'$'}{message.id}\""))
        assertTrue(prompt.contains("collapseThresholdChars = USER_MESSAGE_COLLAPSE_THRESHOLD_CHARS"))
        assertTrue(prompt.contains("previewChars = USER_MESSAGE_PREVIEW_CHARS"))
        assertTrue(s.contains("stableKey = \"paste:${'$'}{message.id}\""))
        assertTrue(s.contains("splitMessageBody(message.content, message.pasteStartIndex)"))
    }
    @Test fun expandedUserPromptAndPasteKeepBubbleStyleWithBoundedText() {
        val s = source("chat/ChatUserMessageUI.kt")
        val bubble = between(s, "internal fun UserMessageBubble(", "internal fun UserAttachmentList(")
        for (part in listOf("message.content", "split.prompt", "split.paste")) {
            val guard = between(bubble, "LargeContentGuard(\n", "Text(text = $part, style = bodyStyle, modifier = bodyModifier)")
                .substringAfterLast("LargeContentGuard(\n")
            assertTrue(guard.contains("content = $part,"))
            assertTrue(guard.contains("expandedTextStyle = bodyStyle,"))
            assertTrue(guard.contains("expandedTextModifier = bodyModifier,"))
        }
        assertTrue(bubble.contains("color = textColor, fontSize = 16.5.sp * LocalMarkdownFontScale.current"))
        assertTrue(bubble.contains("Modifier.background(bubbleBg, shape).clip(shape)"))
        assertTrue(bubble.contains(".then(dashedStroke).padding(horizontal = 16.dp, vertical = 10.dp)"))
    }

    @Test fun expandedAndBadgeBodiesNeverReenterWholeRenderer() {
        val s = source("chat/LargeContentGuard.kt")
        val expanded = between(s, "if (expanded)", "CollapseBackRow(")
        assertTrue(expanded.contains("BoundedTextReader(content, expandedTextModifier, expandedTextStyle)"))
        assertTrue(expanded.contains("MarkdownDocument(content, Modifier.heightIn(max = EmbeddedReaderMaxHeight)"))
        assertFalse(expanded.contains("renderer()"))
        val badge = s.substringAfter("val preview = remember(content, previewChars)", "")
        assertTrue(badge.contains("minOf(previewChars, RENDER_UNIT_MAX_CHARS - 1)"))
        assertTrue(badge.contains("text = preview"))
        before(badge, "text = preview", "Row(")
        assertFalse(badge.substringBefore("Row(").contains("BoundedTextReader"))
        assertTrue(s.contains("exportLargeContentToFile(context, content, stableKey)"))
        assertTrue(s.contains("text = boundedDisplayTail(content)"))
    }
    @Test fun readerHasBoundedViewportAndNeverRejoinsRangesForLayout() {
        val s = source("chat/BoundedTextReader.kt")
        assertTrue(s.contains("ThinkingReadPlanner.chunks(content)"))
        assertTrue(s.contains("maxHeight: Dp? = EmbeddedReaderMaxHeight"))
        assertTrue(s.contains("modifier.heightIn(max = maxHeight)"))
        val items = s.substringAfter("items(count = ranges.size", "")
        assertTrue(items.contains("readerDisplayChunk(content, range, index == ranges.lastIndex)"))
        assertTrue(items.contains("Text(text = chunk"))
        assertFalse(s.contains("joinToString"))
        assertFalse(s.contains("Text(text = content"))
        val helper = source("chat/RenderUnitPolicy.kt")
        val fn = between(helper, "internal fun readerDisplayChunk(", "internal fun boundedDisplayTail(")
        assertTrue(fn.contains("text.endsWith(\"\\n\")"))
        assertTrue(fn.contains("if (!isLast &&"))
    }
    @Test fun textJsonAndCsvDecideBeforeEagerControls() {
        val s = source("sandbox/FilePreviewScreen.kt")
        val txt = between(s, "private fun TextPreview(", "private fun RawPreviewDocument(")
        before(txt, "if (needsBoundedTextReader(content!!))", "text = content!!")
        assertTrue(txt.contains("RawPreviewDocument(content!!, item.file)"))
        val json = s.substringAfter("private fun JsonPreview(", "")
        before(json, "if (needsBoundedTextReader(pretty!!))", "text = pretty!!")
        assertTrue(json.contains("RawPreviewDocument(pretty!!, item.file)"))
        val csv = between(s, "private fun CsvPreview(", "internal data class CsvPreviewSlice")
        assertTrue(csv.contains("if (slice.source != null)"))
        before(csv, "RawPreviewDocument(slice.source, item.file)", "cols.forEach")
        val reader = between(s, "private fun RawPreviewDocument(", "private fun MarkdownPreview(")
        assertTrue(reader.contains("key(file)"))
        assertTrue(reader.contains("BoundedTextReader("))
        assertTrue(s.contains("key(item.file) { MarkdownPreview(item) }"))
        assertTrue(s.contains("source = if (csvNeedsSourceReader(parsed)) csvSourcePrefix(text, kept.size) else null"))
    }
    @Test fun toolTitlesBrowserAndCompactUseDisplayOnlyBounds() {
        val assistant = source("chat/ChatAssistantMessageUI.kt")
        assertTrue(assistant.contains("text = boundedDisplayLabel(block.toolTitle.ifEmpty { block.toolName })"))
        val detail = source("chat/ChatToolDetailUI.kt")
        assertTrue(detail.contains("text = boundedDisplayLabel(block.toolTitle.ifEmpty { block.toolName })"))
        assertTrue(detail.contains("text = boundedDisplayLabel(\"${'$'} ${'$'}command\")"))
        assertTrue(detail.contains("onOpenTerminalWithCommand(command)"))
        val floating = source("chat/ChatComposerWidgets.kt")
        assertTrue(floating.contains("text = boundedDisplayLabel(block.toolTitle.ifEmpty { block.toolName })"))
        assertTrue(floating.contains("text = boundedDisplayLabel(\"${'$'} ${'$'}command\")"))
        assertTrue(floating.contains("boundedDisplayTail(block.content, 12)"))
        assertFalse(floating.contains("block.content.lines().takeLast(12)"))
        val browser = detail.substringAfter("stableKey = \"tooldetail:${'$'}{block.uiKey}\"", "")
        before(browser, "if (needsBoundedTextReader(block.content))", "Text(text = block.content")
        assertTrue(browser.contains("BoundedTextReader(block.content, bodyModifier, style)"))
        val compact = source("chat/ChatMiscViews.kt").substringAfter("private fun CompactSummarySheet(", "")
        assertTrue(compact.contains("val bounded = needsBoundedTextReader(summary)"))
        assertTrue(compact.contains("summary, modifier = Modifier.fillMaxSize(), maxHeight = null"))
        assertTrue(compact.contains("AnnotatedString(summary)"))
    }
    @Test fun expandedBrowserKeepsSameMonospaceStyleAsItsRegularBody() {
        val detail = source("chat/ChatToolDetailUI.kt")
        val key = "stableKey = \"tooldetail:${'$'}{block.uiKey}\""
        val style = detail.substringBefore(key).substringAfterLast("val style = androidx.compose.ui.text.TextStyle(")
        val body = between(detail, key, "Text(text = block.content, modifier = bodyModifier, style = style)")
        assertTrue(style.contains("fontSize = 13.sp, fontFamily = FontFamily.Monospace"))
        assertTrue(style.contains("lineHeight = 16.sp"))
        assertTrue(style.contains("val bodyModifier = Modifier.padding(14.dp)"))
        before(body, "expandedTextStyle = style", "BoundedTextReader(block.content, bodyModifier, style)")
        before(body, "expandedTextModifier = bodyModifier", "BoundedTextReader(block.content, bodyModifier, style)")
    }

    @Test fun actualSelectionCopyUsesOriginalCoordinatesBeforeFallbackJoin() {
        val s = source("chat/MinisTextKitSelection.kt")
        assertEquals(2, Regex("TextPosition\\(shard.id, offset, shard.rawReadSlice\\)").findAll(s).count())
        assertTrue(s.contains("start = pos.copy(charOffset = lo)"))
        val copy = s.substringAfter("fun selectedPlainText(", "")
        before(copy, "copyRawReadSpan(sel.start.rawReadSlice", "orderedEndpoints(")
        val markdown = source("chat/StreamingMarkdownText.kt")
        assertTrue(markdown.contains("rawReadSlice = rawSlice"))
        assertTrue(markdown.contains("MdText(text = AnnotatedString(text), rawSlice = unit.slice"))
    }
}
