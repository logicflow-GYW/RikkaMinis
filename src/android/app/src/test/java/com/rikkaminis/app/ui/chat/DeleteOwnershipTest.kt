package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [D-01/AS-03] The delete's ownership rules across its suspend points.
 *
 * AS-03's shape: the entry check decides whether the MENU opens, not whether
 * the window is frozen. A send/retry/resume/compact that starts inside the
 * window used to be swallowed — the delete resumed with its pre-send snapshot,
 * assigned it back, and the new user bubble vanished from the screen while its
 * row stayed in the database; the unconditional `agentHistory.clear()` also
 * dropped the new turn's context.
 *
 * Every case here is an interleaving the audit named, expressed against the
 * pure decisions the production path now calls.
 */
class DeleteOwnershipTest {

    private data class Entry(val text: String, val dbId: String?)

    // ── the range read ──────────────────────────────────────────────────────

    @Test
    fun anUntouchedTranscriptLetsTheDeleteProceed() {
        assertEquals(
            DeleteReadVerdict.PROCEED,
            planDeleteRead(listOf("u1", "a1"), listOf("u1", "a1")),
        )
    }

    @Test
    fun aSendThatLandsDuringTheReadAbortsTheDelete() {
        // Nothing destructive has happened yet: the rows the user asked to
        // delete are still there, and the new turn keeps its bubble.
        assertEquals(
            DeleteReadVerdict.ABORT_STALE_READ,
            planDeleteRead(listOf("u1", "a1"), listOf("u1", "a1", "u2", "assistant_9")),
        )
    }

    @Test
    fun aRetryThatTruncatesDuringTheReadAlsoAborts() {
        assertEquals(
            DeleteReadVerdict.ABORT_STALE_READ,
            planDeleteRead(listOf("u1", "a1", "u2", "a2"), listOf("u1", "a1")),
        )
    }

    // ── did a new turn claim the tail ───────────────────────────────────────

    @Test
    fun aBubbleThatAppearedDuringTheWindowIsANewTurn() {
        assertTrue(newBubblesAppeared(listOf("u1", "a1"), listOf("u1", "a1", "u2")))
    }

    @Test
    fun theDeletesOwnRemovalIsNotANewTurn() {
        // Only bubbles that LEFT: this delete's own doing, no ownership claim.
        assertFalse(newBubblesAppeared(listOf("u1", "a1", "u2"), listOf("u2")))
    }

    @Test
    fun anUnchangedTranscriptIsNotANewTurn() {
        assertFalse(newBubblesAppeared(listOf("u1", "a1"), listOf("u1", "a1")))
    }

    // ── publishing: transform the current list, never assign a snapshot ─────

    @Test
    fun onlyBubblesWhoseEveryRowLeftAreDropped() {
        val doomed = setOf("r1", "r2")
        val bubbles = listOf(
            "b-merged" to listOf("r1", "r2"),
            "b-partial" to listOf("r2", "r3"),
            "b-untouched" to listOf("r9"),
        )
        assertEquals(setOf("b-merged"), bubbleIdsToDrop(bubbles, doomed))
    }

    @Test
    fun aLiveBubbleIsDroppedThroughItsRealRowIds() {
        // The bubble id is a runtime `assistant_<millis>`; the rows are the
        // ones its inserts returned. Judging by the bubble id would keep it.
        val bubbles = listOf("assistant_7" to listOf("s:t:0"))
        assertEquals(setOf("assistant_7"), bubbleIdsToDrop(bubbles, setOf("s:t:0")))
        assertEquals(emptySet<String>(), bubbleIdsToDrop(bubbles, setOf("assistant_7")))
    }

    @Test
    fun aBubbleThatAppearedDuringTheWindowIsNeverInTheDropSet() {
        // The current list is what gets transformed, so the turn that started
        // mid-delete (u2, rows r5) has nothing in the deleted set and survives
        // — while the bubble the user actually deleted (u1, row r1) still goes.
        val current = listOf("u1" to listOf("r1"), "u2" to listOf("r5"))
        assertEquals(setOf("u1"), bubbleIdsToDrop(current, setOf("r1", "r2")))
    }

    @Test
    fun aBubbleWithNoRowsAtAllIsNotDroppedByAnUnrelatedDelete() {
        val current = listOf("queued_msg_1" to listOf("queued_msg_1"))
        assertEquals(emptySet<String>(), bubbleIdsToDrop(current, setOf("r1")))
    }

    // ── history rebuild keeps the in-flight turn ────────────────────────────

    @Test
    fun theInFlightTurnSurvivesTheHistoryRebuild() {
        val before = listOf(
            Entry("old user", "r1"),
            Entry("old answer", "r2"),
            Entry("new user (not yet persisted)", null),
        )
        val fromDb = listOf(Entry("old user", "r1"))
        val rebuilt = rebuildHistoryPreservingInFlight(before, fromDb) { it.dbId }
        assertEquals(
            listOf("old user", "new user (not yet persisted)"),
            rebuilt.map { it.text },
        )
    }

    @Test
    fun persistedRowsComeFromTheDatabaseNotTheOldList() {
        // The deleted row is gone from `fromDb`; the old list still has it, and
        // it must NOT come back through the in-flight branch (it has an id).
        val before = listOf(Entry("deleted turn", "r1"), Entry("kept", "r2"))
        val fromDb = listOf(Entry("kept", "r2"))
        val rebuilt = rebuildHistoryPreservingInFlight(before, fromDb) { it.dbId }
        assertEquals(listOf("kept"), rebuilt.map { it.text })
    }

    @Test
    fun anIdleDeleteRebuildsExactlyFromTheDatabase() {
        val before = listOf(Entry("a", "r1"), Entry("b", "r2"))
        val fromDb = listOf(Entry("a", "r1"))
        assertEquals(
            listOf("a"),
            rebuildHistoryPreservingInFlight(before, fromDb) { it.dbId }.map { it.text },
        )
    }
}
