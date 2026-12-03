package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [T-android-delete-user-message] The turn-range arithmetic behind the user
 * bubble's long-press Delete.
 *
 * What is checked here is the decision, not the plumbing: which rows a delete
 * takes with it, and the one case where it must refuse to act. The DB write,
 * the history rebuild and the dialog are wiring around these two functions.
 */
class ChatTurnDeletionTest {

    private fun row(id: String, order: Int, role: String, visible: Boolean = true) =
        TurnRow(id = id, sortOrder = order, role = role, partsJson = if (visible) "v" else "h")

    private val visibleUser: (TurnRow) -> Boolean = { it.partsJson == "v" }

    // ── the DB range ───────────────────────────────────────────────────────

    @Test
    fun `the row set covers the target and every following row up to the next visible user row`() {
        val rows = listOf(
            row("u0", 0, "user"), row("a0", 1, "assistant"),
            row("u1", 2, "user"), row("a1", 3, "assistant"), row("a1b", 4, "assistant"),
            row("u2", 5, "user"), row("a2", 6, "assistant"),
        )
        assertEquals(listOf("u1", "a1", "a1b"), userTurnRowIds(rows, "u1", visibleUser))
    }

    @Test
    fun `the last turn takes every trailing row including tool_result rows`() {
        val rows = listOf(
            row("u0", 0, "user"), row("a0", 1, "assistant"),
            row("u1", 2, "user"), row("a1", 3, "assistant"),
            row("tr1", 4, "user", visible = false),
        )
        assertEquals(listOf("u1", "a1", "tr1"), userTurnRowIds(rows, "u1", visibleUser))
    }

    @Test
    fun `an invisible user row does not open a new turn`() {
        val rows = listOf(
            row("u0", 0, "user"), row("a0", 1, "assistant"),
            row("tr0", 2, "user", visible = false),
            row("u1", 3, "user"), row("a1", 4, "assistant"),
        )
        // Deleting u0 swallows the synthetic row and the assistant row, and
        // stops at the next REAL user bubble.
        assertEquals(listOf("u0", "a0", "tr0"), userTurnRowIds(rows, "u0", visibleUser))
    }

    @Test
    fun `an unknown target refuses instead of deleting a neighbouring turn`() {
        val rows = listOf(row("u0", 0, "user"), row("a0", 1, "assistant"))
        assertNull(userTurnRowIds(rows, "does-not-exist", visibleUser))
    }

    @Test
    fun `a non-user target refuses instead of deleting an assistant turn`() {
        // The menu only exists on user bubbles. A row mismatch means the UI and
        // the table disagree about which row was pointed at — refuse.
        val rows = listOf(row("u0", 0, "user"), row("a0", 1, "assistant"))
        assertNull(userTurnRowIds(rows, "a0", visibleUser))
    }

    @Test
    fun `deleting a turn leaves the surviving history alternating`() {
        // u0 a0 | u1 a1 | u2 a2 → delete u1: [u0, a0, u2, a2] still alternates.
        val rows = listOf(
            row("u0", 0, "user"), row("a0", 1, "assistant"),
            row("u1", 2, "user"), row("a1", 3, "assistant"),
            row("u2", 4, "user"), row("a2", 5, "assistant"),
        )
        val doomed = userTurnRowIds(rows, "u1", visibleUser)!!.toSet()
        val kept = rows.filterNot { it.id in doomed }.map { it.role }
        assertEquals(listOf("user", "assistant", "user", "assistant"), kept)
    }
}
