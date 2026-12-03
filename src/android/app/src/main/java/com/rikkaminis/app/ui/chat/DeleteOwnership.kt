package com.rikkaminis.app.ui.chat

/**
 * [D-01/AS-03] Ownership of a transcript rewrite that spans suspend points.
 *
 * `deleteUserTurn` reads the transcript, deletes rows and rebuilds history —
 * three suspends with UI-visible consequences. The entry check
 * (`if (isStreaming) return`) only decides whether the menu could be opened; it
 * does not freeze the window. A send/retry/resume/compact that starts inside
 * that window used to be swallowed: the delete resumed with its PRE-send
 * snapshot and assigned it back to `_messages`, so the new user bubble vanished
 * from the screen while its row stayed in the DB, and the unconditional
 * `agentHistory.clear()` + rebuild dropped the new turn's in-memory context.
 *
 * Re-reading `isStreaming` once after the suspend is NOT the fix — it answers
 * "is something running now", not "did anything change while I was reading".
 *
 * The identity used here is the transcript's own bubble-id sequence, compared
 * before and after each suspend. A hand-maintained counter would need every
 * future writer to remember to bump it, and the forgetful writer is exactly the
 * bug being fixed; the id sequence is written by the same assignment that
 * publishes the change, so it cannot drift. These functions are pure, so the
 * interleavings are testable without Android or a database.
 */

/** What the delete may do after its FIRST suspend (the range read). */
internal enum class DeleteReadVerdict {
    /** Nothing else touched the transcript — the measured range is still valid. */
    PROCEED,

    /**
     * A send/retry/resume/compact changed the transcript while the range was
     * being read. No destructive write has happened yet, so the whole operation
     * aborts: the rows the user asked to delete are still there, and the new
     * turn keeps its bubble and its history entry.
     */
    ABORT_STALE_READ,
}

/**
 * Decide whether the delete may proceed past its range read.
 *
 * @param idsAtEntry the bubble-id sequence captured before the first suspend.
 * @param idsAfterRead the sequence observed once the range read returned.
 */
internal fun planDeleteRead(idsAtEntry: List<String>, idsAfterRead: List<String>): DeleteReadVerdict =
    if (idsAtEntry == idsAfterRead) DeleteReadVerdict.PROCEED
    else DeleteReadVerdict.ABORT_STALE_READ

/**
 * Did a bubble appear that was not in the pre-delete list?
 *
 * That is a turn (or a compact divider) that started while the delete was
 * suspended. It now owns the tail affordances — Resume / fallback-continue /
 * the error banner all describe the LAST turn — so this delete must not clear
 * them out from under it.
 *
 * Deliberately "appeared", not "changed": a bubble that only LEFT is this
 * delete's own doing and says nothing about ownership.
 */
internal fun newBubblesAppeared(idsAtEntry: List<String>, idsNow: List<String>): Boolean {
    val before = idsAtEntry.toHashSet()
    return idsNow.any { it !in before }
}

/**
 * The bubbles a publish must drop from the transcript it is holding RIGHT NOW.
 *
 * Takes the CURRENT list, never a pre-suspend snapshot: assigning a snapshot is
 * the defect. Because the list is current, a turn that started during the
 * window is present and survives — only what actually left the database is
 * removed.
 *
 * Same "all sources" rule as [isFullyDeleted]: a merged bubble leaves only when
 * every row behind it is gone, so this cannot delete a turn the user did not
 * touch.
 *
 * @param bubbles each live bubble's id paired with every DB row id it stands
 *   for (see [sourceIdsFor]).
 */
internal fun bubbleIdsToDrop(
    bubbles: List<Pair<String, List<String>>>,
    doomed: Set<String>,
): Set<String> = bubbles
    .filter { (_, sources) -> isFullyDeleted(sources, doomed) }
    .mapTo(mutableSetOf()) { (bubbleId, _) -> bubbleId }

/**
 * Rebuild `agentHistory` after a delete without discarding a turn still in
 * flight.
 *
 * The historical contract was "clear, then reload every row". That is right
 * when nothing else is running, and destructive when something is: a turn that
 * started during the delete window has entries with no `dbMessageId` yet (its
 * rows have not been written), so clearing drops the context of a request the
 * user already sent.
 *
 * Persisted rows come from the database (authoritative); entries with no
 * `dbMessageId` are the in-flight turn and are re-appended after them, which is
 * where they were. Rows belonging to the deleted set are already absent from
 * [fromDb].
 *
 * Generic over the entry type with an explicit id projection so this stays pure
 * Kotlin (the real caller passes `LLMMessage` and `{ it.dbMessageId }`).
 */
internal fun <T> rebuildHistoryPreservingInFlight(
    currentHistory: List<T>,
    fromDb: List<T>,
    dbIdOf: (T) -> String?,
): List<T> = fromDb + currentHistory.filter { dbIdOf(it) == null }
