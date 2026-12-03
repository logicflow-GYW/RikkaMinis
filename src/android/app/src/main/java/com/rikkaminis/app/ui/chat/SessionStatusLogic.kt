package com.rikkaminis.app.ui.chat

/**
 * [gpt62-chat-state] Session status / transcript identity decisions.
 *
 * Three reported defects share one root: the transcript's UI list, its
 * persisted rows and the drawer's badge each derived "which turn is this / is
 * it still there / is it running" independently, from different sources, and
 * the three answers were allowed to disagree. These functions are the single
 * derivation. Every consumer (delete, memory-revoke selection, tail
 * affordances, drawer rendering) calls them instead of re-deriving.
 *
 * Pure Kotlin on purpose — no Android, no Compose, no Room — so the decisions
 * are unit-testable in a plain JVM (see `SessionStatusLogicTest`). The
 * `ChatMessage` extensions that wrap them live in `ChatModels.kt`, which cannot
 * be compiled off-device.
 */

/**
 * Which leading indicator a drawer row renders.
 *
 * Order is the contract: **Running > Paused > None**.
 *
 * The old drawer shape was `if (badgePaused) Pause else if (isActive) dot`,
 * with a comment claiming the two states are "logically exclusive". They are
 * not: `isActive` comes from the live tracker and the PAUSED badge from a
 * persisted map that `reconcileInterruptedSessions` writes from a DB tail
 * scan. A stale PAUSED therefore covered a session that was demonstrably
 * streaming, and a task that had just finished kept showing paused until
 * something else cleared the badge. Liveness wins because it is measured,
 * not inferred.
 */
internal enum class SessionStatusIndicator { RUNNING, PAUSED, NONE }

internal fun sessionStatusIndicator(isRunning: Boolean, isPaused: Boolean): SessionStatusIndicator =
    when {
        isRunning -> SessionStatusIndicator.RUNNING
        isPaused -> SessionStatusIndicator.PAUSED
        else -> SessionStatusIndicator.NONE
    }

/**
 * Every DB row id a bubble stands for.
 *
 * A restored bubble carries the union in `ChatMessage.sourceDbIds` (the
 * transcript rebuild merges consecutive assistant rows and records each source
 * id). A LIVE bubble — created by `addAssistantPlaceholder` with a runtime id
 * like `assistant_<millis>` — carries nothing: its rows only exist after the
 * engine persists them, and their ids are the deterministic
 * `TranscriptCommit.rowIdFor` values, not anything derivable from the bubble
 * id. [liveRows] is the bubble-id → row-ids record the persistence path fills
 * in, so the live bubble answers with its real identity instead of falling
 * back to a name that is not in the table.
 *
 * The fallback `listOf(bubbleId)` is the honest answer for a bubble that
 * genuinely has no row (queued prompt, system notice, in-flight placeholder
 * whose rows never landed): it is a UI-only row, not a persisted one.
 */
internal fun sourceIdsFor(
    bubbleId: String,
    sourceDbIds: List<String>,
    liveRows: Map<String, List<String>>,
): List<String> {
    if (sourceDbIds.isNotEmpty()) return sourceDbIds
    val live = liveRows[bubbleId]
    if (!live.isNullOrEmpty()) return live
    return listOf(bubbleId)
}

/**
 * True when EVERY DB row behind a bubble is in [doomed].
 *
 * Deliberately "all", not "any": a merged assistant bubble can hold several
 * persisted rows, and removing it because one of them matched would delete
 * content the user did not ask to delete. The mirror error — keeping a bubble
 * whose rows are all gone — is AS-01, and it is why a live bubble must answer
 * through [sourceIdsFor] rather than its runtime id.
 */
internal fun isFullyDeleted(sources: List<String>, doomed: Set<String>): Boolean =
    sources.isNotEmpty() && sources.all { it in doomed }

/**
 * Did the deletion reach the transcript's tail?
 *
 * Judged on the DB's ordered rows and the deleted set, NOT on "did the UI
 * list's last id change". The UI list can hold bubbles the DB does not have
 * (queued prompts) and can be missing bubbles the DB does have (rows without
 * visible content), so the two disagree exactly when it matters. Resume and
 * the fallback-continue chip are TAIL affordances: they describe the last
 * persisted turn, so the question is whether that turn left.
 */
internal fun tailRowIsDeleted(rows: List<TurnRow>, doomed: Set<String>): Boolean {
    val tail = rows.maxByOrNull { it.sortOrder } ?: return false
    return tail.id in doomed
}

/**
 * Does a compact marker's folded range contain any row being deleted?
 *
 * The marker's summary covers everything up to (and including) its anchor —
 * `lastCompactedMessageId` for the v2 shape, `firstKeptMessageId` for the
 * legacy v1 shape. Deleting a row at or before that boundary means the summary
 * now describes content the user removed, and the anchor-liveness check
 * (`compactMarkerIsOrphaned`) answers NO precisely because the anchor is a
 * LATER row that survives the delete. Hence this separate question.
 *
 * Unresolvable anchor ⇒ conservative `true` when anything is being deleted:
 * "I cannot bound what this summary folded" must not be read as "it folded
 * nothing the user touched".
 */
internal fun compactMarkerCoversDeletedRows(
    lastCompactedMessageId: String?,
    firstKeptMessageId: String?,
    rowsBeforeDelete: List<TurnRow>,
    doomedIds: Set<String>,
): Boolean {
    if (doomedIds.isEmpty()) return false
    // The two anchors are NOT interchangeable, and treating them as one
    // boundary is wrong in the conservative direction for the legacy shape:
    //
    //  - v2 `lastCompactedMessageId` is the LAST row the fold covers, so the
    //    fold is `sortOrder <= boundary` and deleting the anchor itself
    //    invalidates the summary;
    //  - v1 `firstKeptMessageId` is the FIRST row that SURVIVES the fold, so
    //    the fold is `sortOrder < boundary` and deleting the anchor row does
    //    NOT invalidate anything — that row was never folded.
    //
    // Answering `true` there would throw away a still-valid summary, so the
    // distinction is kept rather than collapsed.
    val v2 = lastCompactedMessageId?.takeIf { it.isNotEmpty() }
    if (v2 != null) {
        val boundary = rowsBeforeDelete.firstOrNull { it.id == v2 }?.sortOrder ?: return true
        return rowsBeforeDelete.any { it.id in doomedIds && it.sortOrder <= boundary }
    }
    val v1 = firstKeptMessageId?.takeIf { it.isNotEmpty() } ?: return false
    val boundary = rowsBeforeDelete.firstOrNull { it.id == v1 }?.sortOrder ?: return true
    return rowsBeforeDelete.any { it.id in doomedIds && it.sortOrder < boundary }
}
