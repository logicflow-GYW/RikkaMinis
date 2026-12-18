package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Upstream ToolFoldPlannerTest cases adapted to Android's block model. */
class ToolFoldPlannerTest {
    private fun parse(s: String): List<ToolFoldPlanner.Input> = s.map { c ->
        when (c) {
            'T' -> ToolFoldPlanner.Input.Tool(ToolFoldPlanner.ToolOutcome.SUCCEEDED)
            'F' -> ToolFoldPlanner.Input.Tool(ToolFoldPlanner.ToolOutcome.FAILED)
            'C' -> ToolFoldPlanner.Input.Tool(ToolFoldPlanner.ToolOutcome.CANCELLED)
            'R' -> ToolFoldPlanner.Input.Tool(ToolFoldPlanner.ToolOutcome.UNFINISHED)
            'K' -> ToolFoldPlanner.Input.Thinking
            't', 'o' -> ToolFoldPlanner.Input.Text(isEmpty = false)
            'e' -> ToolFoldPlanner.Input.Text(isEmpty = true)
            else -> ToolFoldPlanner.Input.Barrier
        }
    }
    private fun show(s: String, enabled: Boolean = true, ended: Boolean = false): String {
        val inputs = ToolFoldPlanner.markingNotes(parse(s)) { s[it] == 'o' }
        return ToolFoldPlanner.plan(inputs, enabled, ended).joinToString(",") {
            "${it.range.first}-${it.range.last}:${it.toolCount}/${it.failedCount}/${it.cancelledCount}"
        }.ifEmpty { "none" }
    }
    private val cases = mapOf(
        "three" to ("TTTt" to "0-2:3/0/0"), "two" to ("TTt" to "0-1:2/0/0"),
        "one" to ("Tt" to "none"), "oneThink" to ("TKKt" to "none"),
        "leadText" to ("tTTTTt" to "1-4:4/0/0"), "interleaved" to ("KTKTTt" to "0-4:3/0/0"),
        "thinkOnly" to ("TKKTt" to "0-3:2/0/0"), "thinkMid" to ("TKTKTt" to "0-4:3/0/0"),
        "emptyMid" to ("TTeTt" to "0-3:3/0/0"), "infoMid" to ("TTBTTt" to "3-4:2/0/0"),
        "delegateSplit" to ("TTTBTTTt" to "4-6:3/0/0"), "noReply" to ("tTTTT" to "none"),
        "noReplyEmpty" to ("TTTe" to "none"), "running" to ("TTTRt" to "none"),
        "runningFirst" to ("RTTTt" to "1-3:3/0/0"), "failCancel" to ("TFCTt" to "none"),
        "afterCancel" to ("CTTt" to "1-2:2/0/0"), "noteThenCancel" to ("TToCt" to "0-2:2/0/0"),
        "twoRuns" to ("TTTtTTTTt" to "0-2:3/0/0,4-7:4/0/0"), "trailingThink" to ("TTTKt" to "0-2:3/0/0"),
        "allThinking" to ("KKKt" to "none"), "noteExample" to ("ToTo" to "0-2:2/0/0"),
        "noteThenReply" to ("ToTt" to "0-2:2/0/0"), "notesLong" to ("ToToTTt" to "0-5:4/0/0"),
        "multiLineMid" to ("TTtTTt" to "0-1:2/0/0,3-4:2/0/0"), "noteLive" to ("TToR" to "0-2:2/0/0"),
        "noteNoReply" to ("TToTT" to "0-2:2/0/0"), "noteOneTool" to ("ToR" to "none"),
        "noteLead" to ("oTTt" to "1-2:2/0/0"), "noteBeforeBarrier" to ("TToBt" to "0-1:2/0/0"),
        "noteThink" to ("TKoTt" to "0-3:2/0/0"), "noteAfterSoftEnd" to ("TToTTR" to "0-2:2/0/0"),
        "leadThink" to ("KTTt" to "0-2:2/0/0"), "leadThinks" to ("KKeTTt" to "0-4:2/0/0"),
        "leadThinkAfterText" to ("tKTTt" to "1-3:2/0/0"), "leadThinkSecondRun" to ("TTtKTTt" to "0-1:2/0/0,3-5:2/0/0"),
        "leadThinkOneTool" to ("KTt" to "none"), "leadThinkNote" to ("KoTTt" to "2-3:2/0/0"),
        "leadThinkBarrier" to ("KBTTt" to "2-3:2/0/0"), "leadThinkRunning" to ("KRTTt" to "2-3:2/0/0"),
        "subagentTurn" to ("KTTTBTTBTTt" to "8-9:2/0/0"), "barrierThenOne" to ("TTBT" to "none"),
        "oneThenBarrier" to ("TBTB" to "none"), "endTrailingThink" to ("TTK" to "none"),
    )
    private val endedCases = mapOf(
        "subagentTurn" to "0-3:3/0/0,5-6:2/0/0,8-9:2/0/0", "infoMid" to "0-1:2/0/0,3-4:2/0/0",
        "delegateSplit" to "0-2:3/0/0,4-6:3/0/0", "noReply" to "1-4:4/0/0", "noReplyEmpty" to "0-2:3/0/0",
        "noteNoReply" to "0-4:4/0/0", "noteAfterSoftEnd" to "0-4:4/0/0", "running" to "0-2:3/0/0",
        "failCancel" to "0-1:2/1/0", "barrierThenOne" to "0-1:2/0/0", "endTrailingThink" to "0-1:2/0/0",
    )
    @Test fun `all upstream settled planner cases match`() {
        for ((name, c) in cases) assertEquals(name, c.second, show(c.first))
        for ((name, c) in cases) assertEquals("ended $name", endedCases[name] ?: c.second, show(c.first, ended = true))
        assertEquals("none", show("TTTTt", enabled = false))
        assertEquals(2, ToolFoldPlanner.MINIMUM_TOOL_COUNT)
        assertEquals(2, ToolFoldPlanner.SEPARATOR_MINIMUM_LINES)
    }
    @Test fun `text line and separator helpers match upstream`() {
        assertTrue(ToolFoldPlanner.isSingleLine("  One line. \n")); assertFalse(ToolFoldPlanner.isSingleLine("one\ntwo"))
        assertEquals(0, ToolFoldPlanner.nonEmptyLineCount("")); assertEquals(2, ToolFoldPlanner.nonEmptyLineCount("a\r\nb"))
        assertFalse(ToolFoldPlanner.isFoldSeparator("One line")); assertTrue(ToolFoldPlanner.isFoldSeparator("First\nSecond"))
        assertEquals(3, ToolFoldPlanner.foldHorizon(listOf("a", "b", "c"), setOf("c")))
        assertTrue(ToolFoldPlanner.holdsBack(true, false, true) { false })
        assertFalse(ToolFoldPlanner.holdsBack(false, false, true) { true })
        assertTrue(ToolFoldPlanner.holdsGrowth(true, 2, 3)); assertFalse(ToolFoldPlanner.holdsGrowth(false, 2, 3))
    }
    @Test fun `block adapter maps boundaries and dedupe as success`() {
        fun tool(status: ToolBlockStatus?, name: String = "shell_execute") = AssistantBlock("t", "tool_use", toolStatus = status, toolName = name)
        assertEquals(ToolFoldPlanner.Input.Barrier, ToolFoldPlanner.input(AssistantBlock("i", "info")))
        for (name in listOf("spawn_agent", "subagent_task", "delegate_task", "user_ask", "ask_user"))
            assertEquals(ToolFoldPlanner.Input.Barrier, ToolFoldPlanner.input(tool(ToolBlockStatus.SUCCESS, name)))
        assertEquals(ToolFoldPlanner.Input.Tool(ToolFoldPlanner.ToolOutcome.FAILED), ToolFoldPlanner.input(tool(ToolBlockStatus.TIMEOUT)))
        assertEquals(ToolFoldPlanner.Input.Tool(ToolFoldPlanner.ToolOutcome.CANCELLED), ToolFoldPlanner.input(tool(ToolBlockStatus.CANCELLED)))
        assertEquals(ToolFoldPlanner.Input.Tool(ToolFoldPlanner.ToolOutcome.SUCCEEDED), ToolFoldPlanner.input(tool(ToolBlockStatus.DEDUPLICATED)))
        assertEquals(ToolFoldPlanner.Input.Tool(ToolFoldPlanner.ToolOutcome.UNFINISHED), ToolFoldPlanner.input(tool(null)))
        assertEquals(ToolFoldPlanner.Input.Text(true), ToolFoldPlanner.input(AssistantBlock("x", "text", content = " \n")))
    }
    @Test fun `folded run adapter carries identity duration and occurrence numbering`() {
        val a = AssistantBlock("a", "tool_use", toolStatus = ToolBlockStatus.SUCCESS, toolName = "shell_execute", toolArgs = "{}", durationMs = 1200)
        val b = a.copy(id = "b", toolStatus = ToolBlockStatus.FAILED, durationMs = 800)
        val reply = AssistantBlock("r", "text", content = "done\nnext")
        val runs = ToolFoldPlanner.foldedRuns(listOf(a,b,reply), true)
        assertEquals(1, runs.size); assertEquals(listOf("a","b"), runs.single().memberIds)
        assertEquals(2000L, runs.single().durationMs); assertEquals(1, runs.single().group.failedCount)
        assertEquals(ToolFoldPlanner.callIdentity(a.toolName,a.toolArgs), runs.single().key)
        val seen = HashMap<String,Int>(); val once = ToolFoldPlanner.numbered(runs, seen).single()
        val twice = ToolFoldPlanner.numbered(runs, seen).single()
        assertEquals(once.key + "#2", twice.key)
        assertEquals(ToolFoldPlanner.normalizedInputHash("{\"a\":1,\"b\":2}"), ToolFoldPlanner.normalizedInputHash("{\"b\":2, \"a\":1}"))
        assertEquals("af63dc4c8601ec8c", ToolFoldPlanner.normalizedInputHash("a"))
    }
}
