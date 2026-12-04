package com.rikkaminis.app.service

/**
 * [gpt62-chat-state S3] Monotonic revision of "the transcript / run state that
 * the PAUSED badge is derived from".
 *
 * Why a revision and not just a re-read: `MinisApp` derives the interrupted set
 * by a SUSPENDing DB query and then writes the badge map. Between the query and
 * the write the world can move — the model can finish (final assistant row
 * lands, tracker drops the session), a new send can start, or the user can
 * delete the tail. The old code wrote the pre-query answer anyway, so a task
 * that COMPLETED during the read came back as PAUSED (the reported symptom).
 *
 * Reading state again after the query is not enough on its own: the two reads
 * are separate snapshots, and "the tail query said interrupted" is still the
 * stale input. What must be proven is "nothing that could invalidate the
 * derived set happened in between", which is exactly what a counter bumped by
 * every such event answers — one comparison, no second query.
 *
 * Bumped by: message append, message delete, run start, run end, session load,
 * and any explicit canResume transition. Read-only consumers compare
 * [current] before/after their suspend work.
 *
 * Process-local by design: it guards an in-process interleaving. A cold start
 * has no prior badge write to invalidate (the persisted map is the input, not
 * a stale derivation), so nothing needs to survive the process.
 */
object SessionBadgeRevision {

    @Volatile
    private var revision: Long = 0L

    fun current(): Long = revision

    /** Record that derived badge state may have changed. */
    @Synchronized
    fun bump() {
        revision++
    }

    /**
     * True when [snapshot] is still the current revision — i.e. a badge
     * derivation started at [snapshot] has not been invalidated.
     */
    fun isCurrent(snapshot: Long): Boolean = revision == snapshot
}
