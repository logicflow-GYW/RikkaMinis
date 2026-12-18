package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Upstream ToolFoldLiveTest (11 cases) adapted to Android's block model.
 * T finished, F failed, C cancelled, R still running, K thinking, t text of
 * two lines or more, o one-line text, e empty text, B barrier.
 */
class ToolFoldLiveTest {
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

    private fun live(s: String, enabled: Boolean = true): String {
        val notes = ToolFoldPlanner.markingNotes(parse(s)) { s[it] == 'o' }
        val inputs = ToolFoldPlanner.markingRemarks(notes) { if (s[it] == 'o') 1 else 2 }
        val g = ToolFoldPlanner.planLive(inputs, enabled)
        if (g.isEmpty()) return "none"
        return g.joinToString(",") { "${it.range.first}-${it.range.last}:${it.toolCount}/${it.failedCount}" }
    }

    @Test fun `the run still going keeps its latest three and folds from the fifth tool on`() {
        assertEquals("none", live("TT"))
        assertEquals("none", live("TTTT"))
        assertEquals("0-1:2/0", live("TTTTT"))
        assertEquals("0-2:3/0", live("TTTTTT"))
        assertEquals("0-6:7/0", live("T".repeat(10)))
        assertEquals("0-1:2/1", live("FTTTT"))
    }

    @Test fun `the fold only grows from the front, so no row opens again`() {
        var previousEnd = -1
        for (n in 5..40) {
            val end = live("T".repeat(n)).substringAfter('-').substringBefore(':').toInt()
            assertTrue(end >= previousEnd)
            assertEquals(n - 1 - ToolFoldPlanner.LIVE_TAIL_COUNT, end)
            previousEnd = end
        }
    }

    @Test fun `a running call is never folded and ends the live run where it stands`() {
        assertEquals("0-1:2/0", live("TTTTTR"))
        assertEquals("0-1:2/0", live("TTTTTRR"))
        assertEquals("none", live("TTRTTTT"))
        assertEquals("none", live("R"))
    }

    @Test fun `a run that is over folds whole at once`() {
        assertEquals("0-1:2/0", live("TTt"))
        assertEquals("0-1:2/0", live("TTBTT"))
        assertEquals("0-1:2/0", live("TTC"))
        assertEquals("0-1:2/0,3-4:2/0", live("TTtTTt"))
        assertEquals("none", live("Tt"))
    }

    @Test fun `a one-line text after the last call is a remark - the run does not fold on it`() {
        assertEquals("none", live("TTo"))
        assertEquals("0-1:2/0", live("TTTTTo"))
        assertEquals("0-1:2/0", live("TTt"))
        assertEquals("0-1:2/0", live("TToo"))
        assertEquals("none", live("TToT"))
        assertEquals("0-2:3/0", live("TTTToTT"))
        assertEquals("0-3:3/0", live("TTToTTT"))
    }

    @Test fun `thinking only - leading thinking folds with the run, later thinking does not end it`() {
        assertEquals("0-2:2/0", live("KTTTTT"))
        assertEquals("0-1:2/0", live("TTTTTK"))
        assertEquals("0-4:3/0", live("TKTKTKTKTKT"))
        assertEquals("0-1:2/0", live("TTTeTT"))
    }

    @Test fun `off means no folds`() {
        assertEquals("none", live("TTTTTTt", enabled = false))
    }

    @Test fun `while reading above, a shown fold that would grow is kept as shown`() {
        assertTrue(ToolFoldPlanner.holdsGrowth(browsing = true, shownMembers = 2, plannedMembers = 3))
        assertFalse(ToolFoldPlanner.holdsGrowth(browsing = false, shownMembers = 2, plannedMembers = 3))
        assertFalse(ToolFoldPlanner.holdsGrowth(browsing = true, shownMembers = null, plannedMembers = 3))
        assertFalse(ToolFoldPlanner.holdsGrowth(browsing = true, shownMembers = 3, plannedMembers = 3))
    }

    private var n = 0
    private fun tool(status: ToolBlockStatus = ToolBlockStatus.SUCCESS) =
        AssistantBlock(id = "tu${n++}", kind = "tool_use", toolStatus = status, toolName = "shell_execute", toolArgs = "{\"n\":$n}")
    private fun text(s: String) = AssistantBlock(id = "x${n++}", kind = "text", content = s)

    @Test fun `a running message folds as it goes and whole once its task has ended`() {
        val tools = List(6) { tool() }
        val running = ChatMessage(
            id = "m", role = "assistant", content = "", isStreaming = true,
            toolBlocks = tools + tool(ToolBlockStatus.RUNNING),
        )
        assertEquals(
            listOf(tools.take(3).map { it.id }),
            ToolFoldPlanner.foldedRuns(running).map { it.memberIds },
        )
        val reply = running.copy(toolBlocks = tools + text("Done.\nAll six passed."))
        assertEquals(
            listOf(tools.map { it.id }),
            ToolFoldPlanner.foldedRuns(reply).map { it.memberIds },
        )
        val ended = running.copy(isStreaming = false, toolBlocks = tools)
        assertEquals(
            listOf(tools.map { it.id }),
            ToolFoldPlanner.foldedRuns(ended).map { it.memberIds },
        )
    }

    @Test fun `the live and settled planners disagree about a growing run`() {
        val tools = List(6) { tool() }
        val live = ToolFoldPlanner.liveFoldedRuns(tools)
        val settled = ToolFoldPlanner.foldedRuns(tools, turnEnded = true)
        assertEquals(1, live.size)
        assertEquals(1, settled.size)
        assertTrue(live.single().memberIds.size < settled.single().memberIds.size)
    }
}
