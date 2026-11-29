package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.ThinkingLevel
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** Real production selector/drag state; literal expectations, no fallback helper in the test. */
class ChatProcessSwipeTest {
    private val tool = AssistantBlock(id = "tool", kind = "tool_use", toolStatus = ToolBlockStatus.SUCCESS)
    private fun assistant(id: String, live: Boolean = false, blocks: List<AssistantBlock> = listOf(tool)) =
        ChatMessage(id, "assistant", "answer", isStreaming = live, toolBlocks = blocks)
    private val old = assistant("old")
    private val key = ProcessSwipeTarget("session", 7L, "current")
    private fun drag(direction: Float = -1f) = ProcessSwipeDrag(key, direction, 10f, 56f)

    @Test fun idle_uses_latest_assistant_process() {
        assertEquals("recent", processSwipeMessage(listOf(old, ChatMessage("u", "user", "go"), assistant("recent")), false)?.id)
    }
    @Test fun new_running_placeholder_opens_current_round_without_falling_back() {
        assertEquals("new", processSwipeMessage(listOf(old, ChatMessage("u", "user", "go"), assistant("new", true, emptyList())), true)?.id)
    }
    @Test fun new_user_waiting_without_assistant_never_opens_old_process() {
        assertNull(processSwipeMessage(listOf(old, ChatMessage("u", "user", "go")), true))
        assertNull(processSwipeMessage(listOf(old, ChatMessage("u", "user", "go")), false))
    }
    @Test fun latest_completed_text_only_never_falls_back() {
        assertNull(processSwipeMessage(listOf(old, assistant("text", blocks = emptyList())), false))
    }
    @Test fun queued_user_is_not_current_execution_round() {
        val queued = ChatMessage("q", "user", "later", isQueued = true, queuedPromptId = "queue")
        assertEquals("running", processSwipeMessage(listOf(old, assistant("running", true), queued), true)?.id)
        assertEquals("old", processSwipeMessage(listOf(old, queued), false)?.id)
    }
    @Test fun queued_injection_ends_old_round_and_empty_new_round_blocks_fallback() {
        val live = assistant("running", true)
        assertEquals("running", processSwipeMessage(listOf(old, live), true)?.id)
        assertEquals("next", processSwipeMessage(listOf(old, live.copy(isStreaming = false), ChatMessage("u2", "user", "next"), assistant("next", true, emptyList())), true)?.id)
        assertNull(processSwipeMessage(listOf(old, live.copy(isStreaming = false), ChatMessage("u2", "user", "next"), assistant("next", false, emptyList())), false))
    }
    @Test fun bridge_and_system_rows_do_not_create_a_fake_round() {
        val bridge = ChatMessage("bridge", "assistant", "(Interrupted mid-task to handle your new message. Will return to the prior task after.)")
        assertEquals("old", processSwipeMessage(listOf(old, bridge, ChatMessage("sys", "system", "internal")), false)?.id)
    }
    @Test fun disabled_thinking_and_info_or_text_follow_the_same_live_entry_rule() {
        val hidden = assistant("new", true, listOf(AssistantBlock("think", "thinking", content = "hidden"))).copy(thinkingLevel = ThinkingLevel.OFF)
        val textOnly = assistant("new", true, listOf(AssistantBlock("info", "info"), AssistantBlock("text", "text")))
        for (message in listOf(hidden, textOnly)) {
            assertEquals("new", processSwipeMessage(listOf(old, message), true)?.id)
            assertNull(processSwipeMessage(listOf(old, message.copy(isStreaming = false)), false))
        }
    }
    @Test fun real_stream_overlay_first_tool_makes_only_current_round_available() {
        val waiting = assistant("new", true, emptyList())
        val list = listOf(old, waiting)
        assertEquals("new", processSwipeMessage(list, true)?.id)
        val merged = mergeStreamingOverlay(list, mapOf("new" to StreamingDelta("", listOf(tool), false, 7L)), 7L)
        assertEquals("new", processSwipeMessage(merged, true)?.id)
        val stale = mergeStreamingOverlay(list, mapOf("new" to StreamingDelta("", listOf(tool), false, 6L)), 7L)
        assertEquals("new", processSwipeMessage(stale, true)?.id)
        assertTrue("an old epoch must not contribute tools", stale.last().toolBlocks.isEmpty())
        assertEquals(listOf("tool"), merged.last().toolBlocks.map { it.id })
    }
    @Test fun running_claim_with_only_completed_assistant_is_unavailable() {
        assertNull(processSwipeMessage(listOf(old), true))
    }
    @Test fun left_claims_at_platform_slop_and_opens_once_on_real_release() {
        val d = drag()
        assertFalse(d.move(-9f, 1f, false, key))
        assertTrue(d.move(-3f, 0f, false, key))
        assertFalse(d.release(true, key))
        assertTrue(d.move(-46f, 0f, false, key))
        assertTrue(d.release(true, key))
    }
    @Test fun right_and_rtl_are_exact_mirrors() {
        val right = drag()
        assertFalse(right.move(60f, 0f, false, key))
        assertFalse(right.release(true, key))
        val rtl = drag(1f)
        assertTrue(rtl.move(60f, 0f, false, key))
        assertTrue(rtl.release(true, key))
    }
    @Test fun vertical_diagonal_and_wrong_direction_never_rejoin_later() {
        for ((x, y) in listOf(0f to 60f, -18f to 18f, 12f to 0f)) {
            val d = drag()
            assertFalse(d.move(x, y, false, key))
            assertFalse(d.move(-100f, 0f, false, key))
            assertFalse(d.release(true, key))
        }
    }
    @Test fun consumed_child_horizontal_scroll_and_boundary_cannot_be_stolen() {
        val d = drag()
        assertFalse(d.move(-12f, 0f, true, key))
        assertFalse(d.move(-80f, 0f, false, key))
        assertFalse(d.release(true, key))
    }
    @Test fun cancellation_never_opens_even_beyond_threshold() {
        val d = drag()
        assertTrue(d.move(-90f, 0f, false, key))
        assertFalse(d.release(false, key))
    }
    @Test fun return_swipe_short_drag_and_final_diagonal_do_not_open() {
        for ((dx, dy) in listOf(40f to 0f, 0f to 100f, 80f to 0f)) {
            val d = drag()
            d.move(-90f, 0f, false, key)
            d.move(dx, dy, false, key)
            assertFalse(d.release(true, key))
        }
    }
    @Test fun lost_target_or_blocker_is_sticky_for_entire_stroke() {
        val d = drag()
        d.move(-20f, 0f, false, key)
        d.move(0f, 0f, false, null)
        assertFalse(d.move(-80f, 0f, false, key))
        assertFalse(d.release(true, key))
    }
    @Test fun session_epoch_and_assistant_changes_cancel_independently() {
        for (other in listOf(key.copy(session = "other"), key.copy(epoch = 8L), key.copy(message = "next"))) {
            val d = drag()
            d.move(-90f, 0f, false, key)
            assertFalse(d.release(true, other))
            assertFalse(d.move(-1f, 0f, false, other))
            assertFalse(d.release(true, key))
        }
    }
    @Test fun history_offset_must_be_exactly_at_closed_anchor_not_just_closed_enum() {
        val gate = ProcessSwipeHistoryGate()
        assertFalse(gate.ready(true, true, false, Float.NaN))
        gate.observe(true, true, false, -900f)
        assertTrue(gate.ready(true, true, false, -900f))
        gate.observe(true, true, false, -890f) // small in-flight drag, target still Closed
        assertFalse(gate.ready(true, true, false, -890f))
        assertFalse(gate.ready(true, false, false, -900f))
        assertFalse(gate.ready(true, true, true, -900f))
        assertFalse(gate.ready(false, true, false, -900f))
        assertTrue(gate.ready(true, true, false, -900f))
    }
    @Test fun cached_round_index_reads_new_overlay_without_rewalking_the_transcript() {
        val base = listOf(old, assistant("live", true, emptyList()), ChatMessage("q", "user", "queue", isQueued = true))
        val index = processSwipeRoundIndex(base)
        assertEquals(1, index)
        assertEquals("live", processSwipeMessage(base, true, index)?.id)
        val live = mergeStreamingOverlay(base, mapOf("live" to StreamingDelta("", listOf(tool), false, 7L)), 7L)
        assertEquals("live", processSwipeMessage(live, true, index)?.id)
    }
    @Test fun status_row_and_swipe_are_wired_to_the_shared_predicate() {
        fun source(name: String): String {
            val rel = "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/$name"
            var dir: File? = File(".").absoluteFile
            while (dir != null) {
                for (prefix in listOf("", "src/android/app/")) {
                    val file = File(dir, prefix + rel)
                    if (file.isFile) return file.readLines().filterNot {
                        it.trimStart().let { line -> line.startsWith("//") || line.startsWith("*") || line.startsWith("/*") }
                    }.joinToString("\n")
                }
                dir = dir.parentFile
            }
            error("cannot locate $name")
        }
        val row = source("ChatAssistantMessageUI.kt")
        assertTrue(row.contains("processStatus.canOpenChatProcess(message.isStreaming)"))
        assertFalse(row.contains("processStatus.hasDetails || message.isStreaming"))
        val swipe = source("ChatProcessSwipe.kt")
        assertTrue(swipe.contains("chatProcessStatus(it.toolBlocks, it.canShowProcessThinking()).canOpenChatProcess(it.isStreaming)"))
        assertFalse(swipe.contains("chatProcessBlocks(it.toolBlocks, it.canShowProcessThinking()).isNotEmpty()"))
    }
    @Test fun completed_same_round_can_open_at_release() {
        val d = drag()
        d.move(-56f, 0f, false, key)
        assertTrue(d.release(true, key))
    }
}
