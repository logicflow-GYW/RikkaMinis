package com.rikkaminis.app.ui.chat

/**
 * [T-android-delete-user-message] Range arithmetic for "delete this user turn".
 *
 * Deleting a user message is not deleting a row: a turn is the user's message
 * PLUS every assistant row that answers it, and the rest of the conversation
 * has to stay well-formed afterwards. Two rules do that, and both live here as
 * pure functions so they can be tested without a ViewModel, a database or a
 * device:
 *
 *  1. the deleted UI range ends at the next VISIBLE user turn (a synthetic
 *     `<system-reminder>` row, an XML-only attachment inventory or a
 *     tool_result row does not start a turn — the same predicate the retry and
 *     edit cutoffs use);
 *  2. the deleted DB range is the same span expressed in `sort_order`, so a
 *     row that exists on disk but was never rendered still travels with the
 *     turn it belongs to.
 *
 * Why the turn and not the single row: removing only the user row leaves two
 * consecutive user turns behind, which Anthropic's
 * `mergeConsecutiveSameRole` silently folds into one message — the model would
 * read two separate asks as a single turn. Keeping the assistant rows alone is
 * the mirror-image defect: a reply to a question that no longer exists.
 */

/**
 * One persisted message row, reduced to the three fields the turn walk reads.
 *
 * Deliberately NOT the Room entity: this file is pure Kotlin so the range
 * arithmetic is unit-testable in a plain JVM.
 */
internal data class TurnRow(
    val id: String,
    val sortOrder: Int,
    val role: String,
    val partsJson: String,
)

/**
 * The persisted rows belonging to the turn that [targetId] opens, or null when
 * the delete must not happen.
 *
 * Null is the fail-closed answer, and there are two ways to get it:
 *
 *  - the target row is not on disk (a UI-only bubble — e.g. one the reload
 *    path re-attached from the queue). Nothing to delete, and guessing a
 *    neighbouring range would delete something the user never pointed at;
 *  - the target row is not a USER row. The menu only exists on user bubbles,
 *    so a mismatch means the UI list and the table disagree about which row
 *    the user acted on — deleting an assistant turn on that basis would be a
 *    silent destructive action taken on a contradiction.
 */
internal fun userTurnRowIds(
    rows: List<TurnRow>,
    targetId: String,
    isVisibleUserRow: (TurnRow) -> Boolean,
): List<String>? {
    val target = rows.firstOrNull { it.id == targetId } ?: return null
    if (target.role != "user") return null
    var boundary = Int.MAX_VALUE
    for (row in rows) {
        if (row.sortOrder <= target.sortOrder) continue
        if (row.role == "user" && isVisibleUserRow(row)) {
            boundary = row.sortOrder
            break
        }
    }
    return rows
        .filter { it.sortOrder >= target.sortOrder && it.sortOrder < boundary }
        .map { it.id }
}
