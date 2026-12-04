package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [gpt62-chat-state] The three decisions behind "a finished task still shows
 * paused / a deleted prompt keeps showing paused".
 *
 * What is checked is the DECISION, not the plumbing: which indicator a drawer
 * row renders, which rows a bubble stands for, whether a delete reached the
 * tail, and whether a compact summary still describes something the user
 * deleted. The wiring around them (the store, the DAO, Compose) is covered by
 * the static probe and by CI.
 *
 * Every case here is derived from the reported symptom or from a shape the
 * audit named, so a mutation that reverts the fix must turn one of them red.
 */
class SessionStatusLogicTest {

    private fun row(id: String, order: Int, role: String = "assistant") =
        TurnRow(id = id, sortOrder = order, role = role, partsJson = "p")

    // ── S1: running beats paused ────────────────────────────────────────────

    @Test
    fun aLiveRunWinsOverAStalePausedBadge() {
        // The reported shape: the tracker says streaming, the persisted map
        // still carries PAUSED from an earlier reconcile.
        assertEquals(SessionStatusIndicator.RUNNING, sessionStatusIndicator(isRunning = true, isPaused = true))
    }

    @Test
    fun pausedOnlyShowsWhenNothingIsRunning() {
        assertEquals(SessionStatusIndicator.PAUSED, sessionStatusIndicator(isRunning = false, isPaused = true))
    }

    @Test
    fun aFinishedSessionWithNoBadgeRendersNothing() {
        // "A completed task must not keep showing paused": once the run ended
        // and the badge is clear, the row is clean — no third 'done' marker.
        assertEquals(SessionStatusIndicator.NONE, sessionStatusIndicator(isRunning = false, isPaused = false))
    }

    @Test
    fun runningAloneRendersTheRunningDot() {
        assertEquals(SessionStatusIndicator.RUNNING, sessionStatusIndicator(isRunning = true, isPaused = false))
    }

    // ── S2: which rows does a bubble stand for ──────────────────────────────

    @Test
    fun aRestoredBubbleAnswersWithItsPersistedSources() {
        assertEquals(
            listOf("r1", "r2"),
            sourceIdsFor("ui-1", sourceDbIds = listOf("r1", "r2"), liveRows = mapOf("ui-1" to listOf("zzz"))),
        )
    }

    @Test
    fun aLiveBubbleAnswersWithTheRowsItsInsertsReturned() {
        // The AS-01 shape: the bubble id is a runtime `assistant_<millis>` that
        // exists in no table. Without this mapping the delete matched nothing.
        assertEquals(
            listOf("s1:t1:0", "s1:t1:1"),
            sourceIdsFor("assistant_1700000000", sourceDbIds = emptyList(), liveRows = mapOf("assistant_1700000000" to listOf("s1:t1:0", "s1:t1:1"))),
        )
    }

    @Test
    fun aBubbleWithNoRowAtAllFallsBackToItsOwnId() {
        // Queued prompts and notices are UI-only: their id is the honest
        // answer, and it will simply never match a deleted set.
        assertEquals(
            listOf("queued_msg_1"),
            sourceIdsFor("queued_msg_1", sourceDbIds = emptyList(), liveRows = emptyMap()),
        )
    }

    @Test
    fun anEmptyLiveEntryIsNotAnIdentity() {
        assertEquals(
            listOf("assistant_5"),
            sourceIdsFor("assistant_5", sourceDbIds = emptyList(), liveRows = mapOf("assistant_5" to emptyList())),
        )
    }

    // ── S2: a merged bubble leaves only when every row behind it leaves ─────

    @Test
    fun aMergedBubbleSurvivesWhileAnySourceRowSurvives() {
        assertFalse(isFullyDeleted(listOf("r1", "r2"), doomed = setOf("r1")))
    }

    @Test
    fun aMergedBubbleLeavesWhenEverySourceRowIsDeleted() {
        assertTrue(isFullyDeleted(listOf("r1", "r2"), doomed = setOf("r1", "r2")))
    }

    @Test
    fun aLiveBubblesRowsAreJudgedByTheirRealIds() {
        // Both halves together: the live bubble's identity comes from the
        // insert record, and that identity is what decides removal.
        val sources = sourceIdsFor("assistant_7", emptyList(), mapOf("assistant_7" to listOf("s:t:0")))
        assertTrue(isFullyDeleted(sources, setOf("s:t:0")))
        assertFalse(isFullyDeleted(sources, setOf("assistant_7")))
    }

    // ── S2: did the delete reach the tail ───────────────────────────────────

    @Test
    fun deletingTheLastPersistedRowReachesTheTail() {
        val rows = listOf(row("u0", 0, "user"), row("a0", 1), row("u1", 2, "user"), row("a1", 3))
        assertTrue(tailRowIsDeleted(rows, setOf("u1", "a1")))
    }

    @Test
    fun deletingAMiddleTurnLeavesTheTailAlone() {
        val rows = listOf(row("u0", 0, "user"), row("a0", 1), row("u1", 2, "user"), row("a1", 3))
        assertFalse(tailRowIsDeleted(rows, setOf("u0", "a0")))
    }

    @Test
    fun aTrailingRowWithNoVisibleContentStillCountsAsTheTail() {
        // The UI list drops rows without visible content, so "the last UI
        // bubble" is NOT the last persisted row — this is why the answer is
        // taken from the DB order and not from the rendered list.
        val rows = listOf(row("u0", 0, "user"), row("a0", 1), row("tr0", 2, "user"))
        assertTrue(tailRowIsDeleted(rows, setOf("tr0")))
    }

    @Test
    fun anEmptyTranscriptHasNoTailToTouch() {
        assertFalse(tailRowIsDeleted(emptyList(), setOf("anything")))
    }

    // ── D-03: does the summary still describe a deleted row ─────────────────

    @Test
    fun deletingInsideTheFoldedRangeInvalidatesTheSummary() {
        // v2 anchor = the LAST row the fold covers. Deleting an EARLIER row
        // leaves the anchor alive, so the orphan check says "fine" while the
        // summary still folds content the user deleted.
        val rows = listOf(row("u0", 0, "user"), row("a0", 1), row("u1", 2, "user"), row("a1", 3))
        assertTrue(
            compactMarkerCoversDeletedRows(
                lastCompactedMessageId = "a1",
                firstKeptMessageId = null,
                rowsBeforeDelete = rows,
                doomedIds = setOf("u0", "a0"),
            ),
        )
    }

    @Test
    fun deletingTheAnchorItselfIsAlsoCovered() {
        val rows = listOf(row("u0", 0, "user"), row("a0", 1))
        assertTrue(
            compactMarkerCoversDeletedRows(
                lastCompactedMessageId = "a0",
                firstKeptMessageId = null,
                rowsBeforeDelete = rows,
                doomedIds = setOf("a0"),
            ),
        )
    }

    @Test
    fun deletingOnlyRowsAfterTheFoldLeavesTheSummaryValid() {
        val rows = listOf(row("u0", 0, "user"), row("a0", 1), row("u1", 2, "user"), row("a1", 3))
        assertFalse(
            compactMarkerCoversDeletedRows(
                lastCompactedMessageId = "a0",
                firstKeptMessageId = null,
                rowsBeforeDelete = rows,
                doomedIds = setOf("u1", "a1"),
            ),
        )
    }

    @Test
    fun theLegacyShapeUsesFirstKeptAsItsBoundary() {
        // v1 marker has no lastCompactedMessageId; everything before
        // firstKeptMessageId is folded.
        val rows = listOf(row("u0", 0, "user"), row("a0", 1), row("u1", 2, "user"))
        assertTrue(
            compactMarkerCoversDeletedRows(
                lastCompactedMessageId = null,
                firstKeptMessageId = "u1",
                rowsBeforeDelete = rows,
                doomedIds = setOf("a0"),
            ),
        )
        assertFalse(
            compactMarkerCoversDeletedRows(
                lastCompactedMessageId = null,
                firstKeptMessageId = "u1",
                rowsBeforeDelete = rows,
                doomedIds = setOf("u1"),
            ),
        )
    }

    @Test
    fun anUnresolvableAnchorIsTreatedAsCovering() {
        // "I cannot bound what this summary folded" must not read as "it
        // folded nothing the user touched".
        val rows = listOf(row("u0", 0, "user"))
        assertTrue(
            compactMarkerCoversDeletedRows(
                lastCompactedMessageId = "gone-row",
                firstKeptMessageId = null,
                rowsBeforeDelete = rows,
                doomedIds = setOf("u0"),
            ),
        )
    }

    @Test
    fun aDeleteThatTouchesNothingCannotInvalidateASummary() {
        val rows = listOf(row("u0", 0, "user"), row("a0", 1))
        assertFalse(
            compactMarkerCoversDeletedRows(
                lastCompactedMessageId = "a0",
                firstKeptMessageId = null,
                rowsBeforeDelete = rows,
                doomedIds = emptySet(),
            ),
        )
    }

    @Test
    fun aSessionWithNoMarkerIsUnaffected() {
        val rows = listOf(row("u0", 0, "user"), row("a0", 1))
        assertFalse(
            compactMarkerCoversDeletedRows(
                lastCompactedMessageId = null,
                firstKeptMessageId = null,
                rowsBeforeDelete = rows,
                doomedIds = setOf("u0", "a0"),
            ),
        )
    }
}
