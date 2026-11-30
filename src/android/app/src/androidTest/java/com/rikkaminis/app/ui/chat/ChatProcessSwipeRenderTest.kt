package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Actual production modifier inside the original Material3 drawer. CI compiles, DOES NOT RUN. */
@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalMaterial3Api::class)
class ChatProcessSwipeRenderTest {
    @get:Rule val compose = createComposeRule()
    private var blocked by mutableStateOf(false)
    private var folded by mutableStateOf(true)
    private var session by mutableStateOf("session")
    private var epoch by mutableStateOf(1L)
    private var messages by mutableStateOf(listOf(ChatMessage("current", "assistant", "", isStreaming = true,
        toolBlocks = listOf(AssistantBlock("tool", "tool_use", toolName = "shell_execute", toolStatus = ToolBlockStatus.SUCCESS)))))
    private var opened: String? by mutableStateOf(null)
    private var opens = 0
    private var taps = 0
    private var longs = 0
    private lateinit var drawer: DrawerState
    private lateinit var horizontal: androidx.compose.foundation.ScrollState
    private lateinit var vertical: androidx.compose.foundation.ScrollState

    private fun show(scrollContent: Boolean = false, markdown: String? = null) {
        compose.setContent {
            MaterialTheme {
                drawer = rememberDrawerState(DrawerValue.Closed)
                horizontal = rememberScrollState()
                vertical = rememberScrollState()
                val density = LocalDensity.current
                val history = remember(drawer) { ProcessSwipeHistoryGate() }
                val closed = drawer.isClosed
                val targetClosed = drawer.targetValue == DrawerValue.Closed
                val animating = drawer.isAnimationRunning
                val historyOffset = drawer.currentOffset
                SideEffect { history.observe(closed, targetClosed, animating, historyOffset) }
                Column(Modifier.fillMaxSize()) {
                    Text("top outside", Modifier.fillMaxWidth().height(48.dp).testTag("top"))
                    ModalNavigationDrawer(
                        drawerState = drawer,
                        drawerContent = { ModalDrawerSheet(Modifier.width(300.dp).testTag("history")) { Text("History") } },
                        modifier = Modifier.weight(1f),
                    ) {
                        Box(Modifier.fillMaxSize().testTag("viewport").processSwipe(
                            session = session, direction = -1f, distancePx = with(density) { 56.dp.toPx() },
                            leftInsetPx = with(density) { 24.dp.toPx() }, rightInsetPx = with(density) { 24.dp.toPx() },
                            target = {
                                if (!folded || blocked || opened != null ||
                                    !history.ready(drawer.isClosed, drawer.targetValue == DrawerValue.Closed, drawer.isAnimationRunning, drawer.currentOffset)) null
                                else processSwipeMessage(messages, true)?.let { ProcessSwipeTarget(session, epoch, it.id) }
                            },
                            open = { if (opened == null) { opened = it.message; opens++ } },
                        )) {
                            if (markdown != null) CompositionLocalProvider(LocalMarkdownUrlClickHandler provides { _ -> taps++ }) {
                                StreamingMarkdownText(markdown, false, Modifier.fillMaxSize().testTag("markdown"))
                            } else if (scrollContent) Column(Modifier.fillMaxSize().verticalScroll(vertical)) {
                                Row(Modifier.fillMaxWidth().height(150.dp).testTag("code").horizontalScroll(horizontal)) {
                                    Text("wide code ".repeat(200), Modifier.width(2500.dp))
                                }
                                Text("vertical\n".repeat(250))
                            } else Text("normal text/link", Modifier.fillMaxSize().testTag("text").pointerInput(Unit) {
                                detectTapGestures(onTap = { taps++ }, onLongPress = { longs++ })
                            })
                        }
                    }
                    Text("composer outside", Modifier.fillMaxWidth().height(72.dp).testTag("composer"))
                }
            }
        }
    }
    private fun left(tag: String = "viewport") = compose.onNodeWithTag(tag).performTouchInput {
        swipe(percentOffset(0.78f, 0.5f), percentOffset(0.24f, 0.5f), 240L)
    }
    private fun right() = compose.onNodeWithTag("viewport").performTouchInput {
        swipe(percentOffset(0.24f, 0.5f), percentOffset(0.78f, 0.5f), 240L)
    }

    @Test fun same_region_left_opens_process_once_and_right_still_opens_original_history() {
        show(); left()
        compose.runOnIdle { assertEquals("current", opened); assertEquals(1, opens); opened = null }
        right()
        compose.runOnIdle { assertEquals(DrawerValue.Open, drawer.currentValue); assertNull(opened) }
        compose.onNodeWithTag("history").performTouchInput { swipeLeft() }
        compose.runOnIdle { assertEquals(1, opens); assertNull(opened) }
    }
    @Test fun real_content_horizontal_scroll_including_both_edges_is_not_stolen() {
        show(true)
        left("code")
        compose.runOnIdle { assertTrue(horizontal.value > 0); assertEquals(0, opens) }
        repeat(24) { left("code") }
        compose.runOnIdle { assertEquals(horizontal.maxValue, horizontal.value); assertEquals(0, opens) }
        // Same stroke starts at the horizontal scroll boundary, still belongs to its child.
        left("code")
        compose.runOnIdle { assertEquals(0, opens) }
    }
    @Test fun real_markdown_code_and_table_keep_horizontal_drag_even_at_boundary() {
        show(markdown = "```text\n" + "wideCode".repeat(100) + "\n```\n\n| Column A | Column B |\n|---|---|\n| " + "wideCell".repeat(80) + " | data |")
        val rows = compose.onAllNodes(hasScrollAction() and hasAnyAncestor(hasTestTag("markdown")), useUnmergedTree = true)
        assertTrue(rows.fetchSemanticsNodes().size >= 2)
        for (index in 0..1) repeat(30) {
            rows[index].performTouchInput { swipe(percentOffset(0.8f, 0.5f), percentOffset(0.2f, 0.5f), 240L) }
        }
        compose.runOnIdle { assertEquals(0, opens) }
    }
    @Test fun real_markdown_link_tap_routes_once_without_opening_process() {
        show(markdown = "[Open link](https://example.com)")
        compose.onNodeWithText("Open link", useUnmergedTree = true).performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, taps); assertEquals(0, opens) }
    }
    @Test fun real_vertical_scroll_and_diagonal_do_not_open_process() {
        show(true)
        compose.onNodeWithTag("viewport").performTouchInput { swipeUp() }
        compose.runOnIdle { assertTrue(vertical.value > 0); assertEquals(0, opens) }
        compose.onNodeWithTag("viewport").performTouchInput {
            swipe(percentOffset(0.75f, 0.75f), percentOffset(0.3f, 0.25f), 240L)
        }
        compose.runOnIdle { assertEquals(0, opens) }
    }
    @Test fun text_tap_and_long_press_are_unchanged_and_long_press_cannot_turn_into_swipe() {
        show()
        compose.onNodeWithTag("text").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, taps); assertEquals(0, opens) }
        compose.onNodeWithTag("text").performTouchInput {
            down(center); advanceEventTime(800); moveBy(Offset(-150f, 0f)); up()
        }
        compose.runOnIdle { assertEquals(1, longs); assertEquals(0, opens) }
    }
    @Test fun outside_viewport_system_edge_short_reverse_multitouch_and_cancel_do_not_open() {
        show(); left("top"); left("composer")
        compose.onNodeWithTag("viewport").performTouchInput {
            down(percentOffset(0.99f, 0.5f)); moveBy(Offset(-180f, 0f)); up()
        }
        compose.onNodeWithTag("viewport").performTouchInput {
            down(center); moveBy(Offset(-30f, 0f)); up()
            down(center); moveBy(Offset(-180f, 0f)); moveBy(Offset(170f, 0f)); up()
            down(0, center); down(1, center + Offset(20f, 0f)); moveBy(0, Offset(-180f, 0f)); up(1); up(0)
            down(center); moveBy(Offset(-180f, 0f)); cancel()
        }
        compose.runOnIdle { assertEquals(0, opens) }
    }
    @Test fun blockers_fold_off_and_new_user_block_but_empty_live_round_opens() {
        show()
        compose.runOnIdle { blocked = true }; left()
        compose.runOnIdle { blocked = false; folded = false }; left()
        compose.runOnIdle {
            assertEquals(0, opens)
            folded = true
            messages = messages.map { it.copy(isStreaming = false) } + ChatMessage("user", "user", "next")
        }
        left()
        compose.runOnIdle {
            assertEquals(0, opens)
            messages = messages + ChatMessage("new", "assistant", "", isStreaming = true)
        }
        left()
        compose.runOnIdle { assertEquals("new", opened); assertEquals(1, opens) }
    }
    @Test fun switching_session_round_or_overlay_while_pressed_cancels_the_stroke() {
        show()
        for (change in listOf<() -> Unit>({ session = "other" }, { epoch++ }, { blocked = true })) {
            compose.onNodeWithTag("viewport").performTouchInput { down(center); moveBy(Offset(-80f, 0f)) }
            compose.runOnIdle(change)
            compose.onNodeWithTag("viewport").performTouchInput { moveBy(Offset(-120f, 0f)); up() }
            compose.runOnIdle { assertEquals(0, opens); blocked = false }
        }
    }
}
