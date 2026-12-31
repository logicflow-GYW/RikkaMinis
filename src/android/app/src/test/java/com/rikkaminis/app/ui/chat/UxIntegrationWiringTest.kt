package com.rikkaminis.app.ui.chat

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source wiring only. These assertions are not a Compose/GPU/visual performance test. */
class UxIntegrationWiringTest {
    private fun source(path: String): String {
        val explicitRoot = System.getProperty("minis.test.sourceRoot")
        if (explicitRoot != null) {
            val file = File(explicitRoot, "src/android/app/src/main/java/com/rikkaminis/app/$path")
            check(file.isFile) { "explicit source not found: $file" }
            return withoutComments(file.readText())
        }
        var dir: File? = File(System.getProperty("user.dir") ?: error("user.dir unset"))
        while (dir != null) {
            for (prefix in listOf("src/android/app", "app")) {
                val file = File(dir, "$prefix/src/main/java/com/rikkaminis/app/$path")
                if (file.isFile) return withoutComments(file.readText())
            }
            dir = dir.parentFile
        }
        error("production source not found: $path")
    }

    private fun withoutComments(text: String): String = text
        .replace(Regex("(?ms)^\\h*/\\*.*?\\*/"), "")
        .replace(Regex("(?m)^\\h*//[^\\n]*"), "")

    /** Same walk-up contract as [source], for a file under `src/main/res`. */
    private fun resource(relative: String): String {
        System.getProperty("minis.test.sourceRoot")?.let { root ->
            return File(root, "src/android/app/src/main/res/$relative").readText()
        }
        var dir: File? = File(System.getProperty("user.dir") ?: error("user.dir unset"))
        while (dir != null) {
            for (prefix in listOf("src/android/app", "app")) {
                val file = File(dir, "$prefix/src/main/res/$relative")
                if (file.isFile) return file.readText()
            }
            dir = dir.parentFile
        }
        error("production resource not found: $relative")
    }

    private fun assetExists(relative: String): Boolean {
        System.getProperty("minis.test.sourceRoot")?.let { root ->
            return File(root, "src/android/app/src/main/assets/$relative").isFile
        }
        var dir: File? = File(System.getProperty("user.dir") ?: error("user.dir unset"))
        while (dir != null) {
            for (prefix in listOf("src/android/app", "app")) {
                if (File(dir, "$prefix/src/main/assets/$relative").isFile) return true
            }
            dir = dir.parentFile
        }
        return false
    }

    @Test fun `compact display is a projection not a scroll or settlement decision`() {
        val screen = source("ui/chat/ChatScreen.kt")
        val row = screen.substringAfter("is FlatChatItem.AssistantMessageItem -> {")
        assertTrue(row.contains("AssistantMessageView("))
        val ui = source("ui/chat/ChatAssistantMessageUI.kt")
        val view = ui.substringAfter("internal fun AssistantMessageView(").substringBefore("internal fun BoundsTrackedBlock(")
        assertFalse(view.contains("ChatProcessFoldPlanner"))
        assertFalse(view.contains("isBrowsingHistory"))
        assertFalse(view.contains("requestScrollToItem("))
        assertFalse(view.contains("onFoldAnchor"))
        assertTrue(screen.contains("collapseAllEpoch"))
    }

    @Test fun `tool shimmer is an isolated sibling and never rerecords static content`() {
        val ui = source("ui/chat/ChatAssistantMessageUI.kt")
        assertTrue(ui.contains("internal fun ToolCallPill("))
        assertTrue(ui.contains("internal fun ThinkingBlock("))
        val pill = ui.substringAfter("internal fun ToolCallPill(").substringBefore("internal fun ThinkingBlock(")
        val overlay = pill.substringAfter("if (shimmerTick != null) {").substringBefore("MinisMenu(")
        assertTrue(pill.contains("val shimmerTick = if (isRunning) rememberDecorativeTick() else null"))
        assertTrue(overlay.contains("Modifier.matchParentSize()"))
        val layer = overlay.indexOf(".animationLayer()")
        val cache = overlay.indexOf(".drawWithCache {")
        val draw = overlay.indexOf("onDrawBehind {")
        val tick = overlay.indexOf("shimmerTick.value")
        assertTrue(layer >= 0 && cache > layer && draw > cache && tick > draw)
        assertTrue(pill.indexOf(".combinedClickable(") < pill.indexOf("if (shimmerTick != null) {"))
        assertFalse(overlay.contains("drawContent()"))
        assertFalse(overlay.contains(".clickable("))
        assertFalse(overlay.contains(".pointerInput("))
        assertFalse(pill.contains("rememberInfiniteTransition("))
        assertFalse(pill.contains("animateContentSize("))
    }

    @Test fun `shared spinners preserve progress semantics and full viewer dimensions`() {
        val ui = source("ui/chat/ChatAssistantMessageUI.kt")
        // Three live sites remain after removing the process drawer's separate
        // thinking reader. The count is pinned so a new ad-hoc indicator fails;
        // the point is to keep one shared spinner implementation.
        assertEquals(3, Regex("DecorativeSpinner\\(").findAll(ui).count())
        assertFalse(ui.contains("CircularProgressIndicator("))
        assertTrue(ui.contains("DecorativeSpinner(color = textColor, modifier = Modifier.padding(24.dp).size(40.dp))"))
        val decorative = source("ui/components/DecorativeAnimation.kt")
        assertTrue(decorative.substringAfter("fun DecorativeSpinner(").contains(".progressSemantics()"))
    }

    @Test fun `full-content entry exists only after the thinking body is expanded`() {
        val ui = source("ui/chat/ChatAssistantMessageUI.kt")
        val start = ui.indexOf("internal fun ThinkingBlock(")
        val block = ui.substring(start, ui.indexOf("private fun ThinkingFullContentDialog(", start))
        val occurrences = Regex("R\\.string\\.thinking_view_full").findAll(block).toList()
        // 1) >100K header entry (inline body can never render), 2) expanded-body link.
        assertEquals(2, occurrences.size)
        val expand = block.indexOf("visibleState = thinkingBodyVisible")
        assertTrue(block.contains("MutableTransitionState(expanded && !overHardCap)"))
        assertTrue(block.contains("thinkingBodyVisible.targetState = expanded && !overHardCap"))
        assertFalse(block.contains("visible = expanded && !overHardCap"))
        assertTrue(expand > 0)
        assertTrue(occurrences[1].range.first > expand)
        assertTrue(block.substring(expand).contains("if (!isStreaming && isTruncated)"))
        // The collapsed path must not add a row after the header.
        assertFalse(block.substring(0, expand).contains("MinisTextButton("))
    }

    @Test fun `process display only offers inline modes and migrates legacy panel values`() {
        val ui = source("ui/chat/ChatAssistantMessageUI.kt")
        assertTrue(ui.contains("processDisplay: ProcessDisplay,"))
        assertTrue(ui.contains("val foldedProcess = processDisplay == ProcessDisplay.FOLDED"))
        assertFalse(ui.contains("ProcessDisplay.PANEL"))
        assertTrue(ui.contains("ToolFoldPlanner.liveFoldedRuns(message.toolBlocks)"))
        assertTrue(ui.contains("rememberSaveable(message.id)"))
        assertTrue(ui.contains("collapseAllEpoch"))
        val planner = source("ui/chat/ToolFoldPlanner.kt")
        assertTrue(planner.contains("const val MINIMUM_TOOL_COUNT = 2"))
        assertTrue(planner.contains("const val LIVE_TAIL_COUNT = 3"))
        assertTrue(planner.contains("fun planLive"))
        val display = source("ui/chat/ProcessDisplay.kt")
        assertTrue(display.contains("enum class ProcessDisplay"))
        assertFalse(display.contains("PANEL"))
        assertTrue(display.contains("FOLDED(\"folded\")"))
        assertTrue(display.contains("EXPANDED(\"expanded\")"))
        assertTrue(display.contains("if (stored == \"panel\") return ProcessDisplay.FOLDED"))
        assertTrue(display.contains("legacyPresent && !legacyValue -> ProcessDisplay.EXPANDED"))
        val settings = source("ui/settings/AppearanceScreen.kt")
        assertTrue(settings.contains("const val KEY_TOOL_PROCESS_DISPLAY = \"chat.toolProcessDisplay\""))
        assertTrue(settings.contains("DEFAULT_TOOL_PROCESS_DISPLAY = \"folded\""))
        assertTrue(settings.contains("prefs.contains(KEY_TOOL_FOLD_ENABLED)"))
        assertTrue(settings.contains("putString(KEY_TOOL_PROCESS_DISPLAY, processDisplay.wireToken)"))
        assertFalse(settings.contains("appearance_tool_process_panel"))
        val config = source("config/ConfigBuiltins.kt")
        assertTrue(config.contains("path = \"chat.toolProcessDisplay\""))
        assertTrue(config.contains("ConfigSchema.StrEnum(listOf(\"folded\", \"expanded\"))"))
        assertFalse(config.contains("\"panel\""))
        assertTrue(config.contains("putString(com.rikkaminis.app.ui.settings.KEY_TOOL_PROCESS_DISPLAY"))
    }

    @Test fun `both modes preserve text ordering and the original tool actions`() {
        val ui = source("ui/chat/ChatAssistantMessageUI.kt")
        val aggregate = ui.substringAfter("internal fun AssistantMessageView(").substringBefore("internal fun BoundsTrackedBlock(")
        val loop = aggregate.indexOf("message.toolBlocks.forEachIndexed")
        val keyedBlock = aggregate.indexOf("key(message.id, block.uiKey)")
        assertTrue(loop >= 0 && keyedBlock > loop)
        assertFalse(aggregate.contains("compactProcess"))
        assertTrue(aggregate.contains("FallbackInfoBlock(block, onRevert = onRevert)"))
        assertTrue(aggregate.contains("InlineErrorBanner(error = message.error"))
        val screen = source("ui/chat/ChatScreen.kt")
        val assistantRow = screen.substringAfter("val ownsContinue = fallbackContinue.belongsTo(item.message.id)")
            .substringBefore("processDisplay = processDisplay,")
        assertTrue(assistantRow.contains("val retryInFlight = item.message.isStreaming"))
        assertTrue(assistantRow.contains("isRetrying = retryInFlight"))
        assertFalse(assistantRow.contains("isRetrying = isStreaming"))
        assertTrue(aggregate.contains("if (!hasAnyTextBlock && message.content.isNotEmpty())"))
        assertTrue(aggregate.contains("val actions = toolPillActions(block)"))
        assertTrue(screen.contains("toolPillActions = { block -> processToolActions(item.message, block) }"))
        assertTrue(screen.contains("FloatingToolStatusBar("))
        assertTrue(screen.contains("onOpenDetail = { viewModel.openToolDetail(it) }"))
    }

    @Test fun `expanded inline mode keeps the original reasoning card`() {
        // Regression (2026-11-26 user report: "启动那个折叠的，思考胶囊就变回原版
        // 没有背景了"). The segment renderer used to pass inProcessSegment=true and
        // strip the card, so turning folding ON silently changed the look of
        // every reasoning block. The reasoning is a member of the run for
        // ORDERING purposes only — its card is presentation the user already had.
        val ui = source("ui/chat/ChatAssistantMessageUI.kt")
        assertFalse(ui.contains("inProcessSegment"))
        val thinking = ui.substringAfter("internal fun ThinkingBlock(").substringBefore("private fun ThinkingFullContentDialog(")
        assertTrue(thinking.contains(".background(thinkingBlue.copy(alpha = 0.06f), RoundedCornerShape(12.dp))"))
        assertTrue(thinking.contains(".border(0.5.dp, thinkingBlue.copy(alpha = 0.15f), RoundedCornerShape(12.dp))"))
        // The card must not be behind a condition that a fold mode can flip.
        assertFalse(thinking.contains("if (segment"))
    }

    @Test fun `legacy floating bar and its space share one decision`() {
        val screen = source("ui/chat/ChatScreen.kt")
        assertTrue(screen.contains("val hasFloatingTools = toolStatusBarEnabled && legacyToolBlocks.isNotEmpty()"))
        assertTrue(screen.contains("val bottomReserve = if (hasFloatingTools) 79.dp else 20.dp"))
        assertTrue(Regex("if \\(hasFloatingTools\\) \\{[\\s\\S]*?FloatingToolStatusBar\\(").containsMatchIn(screen))
        assertTrue(screen.contains("val upBaseBottom = if (hasFloatingTools)"))
        assertTrue(screen.contains("val fabBottomPadding = if (hasFloatingTools)"))
    }

    @Test fun `a header reopen starts at the top but drag does not restart the scroller`() {
        val ui = source("ui/chat/ChatAssistantMessageUI.kt")
        val thinking = ui.substringAfter("internal fun ThinkingBlock(")
            .substringBefore("private fun ThinkingFullContentDialog(")
        val header = thinking.substringAfter(".clickable(role = Role.Button) {")
            .substringBefore("if (isStreaming && block.toolStatus")
        val body = thinking.substringAfter("visibleState = thinkingBodyVisible,")
        assertTrue(header.contains("if (!expanded) headerOpenGeneration++"))
        assertFalse(body.contains("headerOpenGeneration++"))
        assertTrue(body.contains("expandFrom = Alignment.Top"))
        assertTrue(body.contains("shrinkTowards = Alignment.Top"))
        assertTrue(body.contains("key(headerOpenGeneration) { rememberScrollState() }"))
        assertTrue(body.contains("remember(block.id, headerOpenGeneration)"))
        assertFalse(body.contains("scrollState.scrollTo(0)"))
        // A drag can keep an automatic block open without making it a manual reopen.
        assertTrue(body.contains("if (manualChoice == null && nextAnchor.isReadingHistory) manualChoice = true"))
        assertTrue(body.contains("val followThinkingTail = isStreaming && expanded && headerOpenGeneration == 0"))
        assertTrue(body.contains("if (readAnchor.isReadingHistory || currentDragging) return@collect"))
    }

    @Test fun `only approved skills and integrations are bundled`() {
        val prompt = source("ui/chat/ChatPromptAndTools.kt")
        assertTrue(prompt.contains("listOf(\"github-ops\")"))
        assertFalse(prompt.contains("cloudflare-fullright-ops"))
        assertFalse(prompt.contains("semantic-memory"))

        val repo = source("data/repository/SkillRepository.kt")
        assertTrue(repo.contains("BUILTIN_SKILL_IDS: Set<String> = setOf(\"skill-creator\", \"github-ops\")"))
        assertTrue(repo.contains("if (isBuiltinSkillId(dirName)) installBundledSkill(dirName)"))
        assertTrue(assetExists("skills/skill-creator/SKILL.md"))
        assertTrue(assetExists("skills/github-ops/SKILL.md"))
        assertFalse(assetExists("skills/memory-hygiene/SKILL.md"))
        assertFalse(assetExists("skills/semantic-memory/SKILL.md"))
        assertFalse(assetExists("skills/cloudflare-fullright-ops/SKILL.md"))
    }

    @Test fun `process setting exposes only inline folding and expansion`() {
        val settings = source("ui/settings/AppearanceScreen.kt")
        assertTrue(settings.contains("footer = stringResource(R.string.appearance_tool_fold_footer)"))
        assertFalse(settings.contains("appearance_tool_process_panel"))
        assertTrue(settings.contains("title = stringResource(R.string.appearance_tool_process_folded)"))
        assertTrue(settings.contains("title = stringResource(R.string.appearance_tool_process_expanded)"))
        val config = source("config/ConfigBuiltins.kt")
        assertTrue(config.contains("ConfigSchema.StrEnum(listOf(\"folded\", \"expanded\"))"))
        assertFalse(config.contains("panel shows the process drawer"))
        for (locale in listOf("values", "values-de", "values-ja", "values-ko", "values-ru", "values-zh", "values-zh-rTW")) {
            val strings = resource("$locale/strings.xml")
            assertFalse("$locale retains the removed panel label", strings.contains("name=\"appearance_tool_process_panel\""))
            val footer = Regex("<string name=\"appearance_tool_fold_footer\">(.*?)</string>")
                .find(strings)?.groupValues?.get(1) ?: error("$locale: missing process footer")
            assertFalse("$locale retains drawer wording", footer.contains("drawer") || footer.contains("抽屜") || footer.contains("抽屉") || footer.contains("パネル表示") || footer.contains("패널 표시") || footer.contains("separates Fenster"))
            assertTrue("$locale retains the independent floating-bar switch", footer.contains("switch") || footer.contains("Schalter") || footer.contains("スイッチ") || footer.contains("스위치") || footer.contains("отдельно") || footer.contains("独立开关") || footer.contains("獨立開關"))
        }
    }

}
