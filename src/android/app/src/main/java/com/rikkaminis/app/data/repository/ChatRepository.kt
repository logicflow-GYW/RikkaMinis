package com.rikkaminis.app.data.repository

import android.database.sqlite.SQLiteBlobTooBigException
import android.database.sqlite.SQLiteConstraintException
import com.rikkaminis.app.agent.InterruptedTailDetector
import com.rikkaminis.app.agent.InterruptedTailPartKind
import com.rikkaminis.app.agent.InterruptedTailSnapshot
import com.rikkaminis.app.data.AnthropicReplayPublicProjection
import com.rikkaminis.app.diagnostics.MemorySpikeRecorder
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.ChatHistoryExportSnapshot
import com.rikkaminis.app.data.db.SESSION_IDS_WITH_MESSAGES_SQL
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.db.MessageSearchRow
import com.rikkaminis.app.data.db.UsageRecord
import com.rikkaminis.app.data.storage.SessionFileStore
import com.rikkaminis.app.provider.openai.stripOrphanThinkClosers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * @param sessionFiles owner of a session's on-disk footprint. Null only in
 *   unit-test construction (no Android Context, no real filesystem); deleting
 *   a session with a null store falls back to the legacy row-only behavior.
 *   MinisApp always injects the real SessionFileStore.
 */
class ChatRepository(
    internal val dao: ChatDao,
    private val sessionFiles: SessionFileStore? = null,
    // [fix/da1021-A] Cross-db session cleanup hook. Invoked after the session
    // row (and messages) are gone from EVERY delete entry point — user delete,
    // row-only delete and (since dv21-a2) the startup empty-session sweep — so
    // session-scoped tables in OTHER repositories (skill / mcp
    // session_skill_overrides / mcp_session_overrides) are reaped with the
    // session. Those clearSessionOverrides functions existed with zero
    // production callers — a deleted session's "Allow in this session" skill
    // toggles leaked into every later session that reused the id. runCatching:
    // a cleanup failure must never bubble into the delete itself (the rows are
    // already gone; failing the delete now would double-delete or surface a
    // spurious error for work that is already done).
    val onSessionDeleted: ((String) -> Unit)? = null,
    val onHistorySessionDeleted: ((String) -> Map<String, Boolean>)? = null,
    /** Always provided by MinisApp; nullable only for existing platform-free test construction. */
    val execution: ChatExecutionRepository? = null,
) {

    suspend fun historyMetadata(id: String? = null): List<com.rikkaminis.app.data.SessionHistoryMetadata> =
        dao.historyMetadata(com.rikkaminis.app.data.db.SessionHistorySql.query(id)).map { it.metadata() }

    suspend fun deleteColdHistory(id: String, invocationTime: Long): String? =
        dao.deleteColdHistory(id, invocationTime)

    fun cleanupHistorySession(id: String): Map<String, Boolean> =
        onHistorySessionDeleted?.invoke(id) ?: mapOf("cleanup_hook_unavailable" to false)

    fun observeSessions(): Flow<List<ChatSessionEntity>> = dao.observeSessions()

    fun observeSessionIdsWithMessages(): Flow<Set<String>> =
        dao.sessionIdsWithMessages(androidx.sqlite.db.SimpleSQLiteQuery(SESSION_IDS_WITH_MESSAGES_SQL))
            .map { it.toSet() }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    suspend fun createSession(
        modelId: String,
        title: String? = null,
        // [T-memory-global-toggle-settings-ui-android] honor the global
        // memory default at row-insert time. Caller (ChatViewModel) reads
        // MemoryGlobalPrefs.isGlobalEnabled and passes the value through
        // here; existing call sites that omit it keep the prior
        // memoryEnabled=1 behavior (legacy default).
        memoryEnabled: Boolean = true,
        // [T-empty-session-residue] Persist the thinking override together with
        // the row so a user who flipped /thinking on a draft chat (before the
        // first message) doesn't need a separate pre-materialisation write that
        // would spawn a message-less session. ensureSession() passes the
        // in-memory value here; the standalone update (persistThinkingOverride)
        // only runs once the session already exists.
        thinkingLevel: String? = null,
        // A headless request reserves capacity under this freshly minted UUID
        // before creating its session. No id from the wire is accepted here.
        newSessionId: UUID = UUID.randomUUID(),
    ): ChatSessionEntity {
        val now = System.currentTimeMillis()
        // [fix-audit-p0-1] Thinking override folds INTO the row at insert
        // time. The previous implementation ran a separate
        // updateThinkingOverride() BEFORE insertSession() — an UPDATE that
        // matched zero rows because the session didn't exist yet, silently
        // dropping the user's /thinking choice on draft chats. Folding it
        // into the entity makes the write atomic AND makes the "persist
        // together with the row" comment actually true.
        val session = ChatSessionEntity(
            id = newSessionId.toString(),
            title = title,
            modelId = modelId,
            createdAt = now,
            updatedAt = now,
            memoryEnabled = if (memoryEnabled) 1 else 0,
            thinkingOverride = thinkingLevel,
        )
        dao.insertSession(session)
        execution?.initializeSession(session.id)
        return session
    }

    suspend fun getSession(id: String): ChatSessionEntity? = dao.getSession(id)

    /**
     * [surgery-1120 A-01] Existence probe for the recovery's idempotency: the
     * transcript row may have landed while the commit marker did not (crash
     * between the two writes).
     *
     * Deliberately `sessionIdOf` (a short TEXT column projection) and not
     * `getMessage`: this runs at cold start on a possibly-large row, and
     * pulling `parts_json` through a CursorWindow is exactly the ceiling
     * `loadPageTolerant` exists to absorb — an existence check has no business
     * reading the body.
     */
    suspend fun messageExists(id: String): Boolean = dao.sessionIdOf(id) != null

    internal sealed interface DispatchAnswer {
        data class Found(val partsJson: String) : DispatchAnswer
        data object Missing : DispatchAnswer
        data object Oversized : DispatchAnswer
        data object Unavailable : DispatchAnswer
    }

    /** This already reads one projected row. The transcript pager's oversized
     * placeholder cannot be returned as a real answer or matched by position. */
    internal suspend fun readDispatchAnswer(sessionId: String, userId: String, answerId: String): DispatchAnswer =
        try {
            val body = dao.readDispatchAnswer(sessionId, userId, answerId)
            if (body == null) DispatchAnswer.Missing else DispatchAnswer.Found(body)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (isCursorWindowFailure(failure)) DispatchAnswer.Oversized else DispatchAnswer.Unavailable
        }

    /** All persisted token_usage JSON strings for a session (one per LLM call). */
    suspend fun sessionTokenUsages(sessionId: String): List<String> = dao.tokenUsages(sessionId)

    /**
     * Usage rows for the stats screen. Both bounds null → legacy full scan
     * ([ChatDao.allUsageRecords]); otherwise the time-windowed query
     * ([ChatDao.usageRecordsBetween], half-open [since, until)).
     */
    suspend fun usageRecords(since: Long?, until: Long?): List<UsageRecord> =
        if (since == null && until == null) dao.allUsageRecords()
        else dao.usageRecordsBetween(
            sinceMs = since ?: 0L,
            untilMs = until ?: Long.MAX_VALUE,
        )

    /**
     * [T-android-session-paused-badge-hardkill] Session ids whose agent loop was
     * left interrupted, derived purely from the persisted message tail — so the
     * PAUSED badge survives a hard process death (where the lifecycle-callback
     * push never runs). Lightweight: one query for the last message per session,
     * then the SAME interrupted-tail predicate as ChatViewModel.loadSession's
     * detection (kept in sync intentionally). Mirrors iOS
     * ChatStore.interruptedSessionIds.
     *
     * Returns `null` when the tail query itself failed — the caller must then
     * leave the persisted PAUSED badges alone rather than treat the failure as
     * "nothing is interrupted" (see [badgeReconcileInput]).
     */
    suspend fun interruptedSessionIds(): Set<String>? {
        // [fix/meta1028-d1 F-03] A FAILED read is not an empty answer. The
        // consumer (SessionBadgeStore.reconcileInterruptedSessions) is a
        // set-difference: everything it is not told about gets its PAUSED badge
        // dropped AND the pruned map persisted, so collapsing this failure into
        // an empty set silently cleared every badge in the app (cold start +
        // every foreground transition, forever, until each session is reopened).
        // The query materialises one `parts_json` per session for the whole
        // history in a single cursor, so a single oversized / corrupt row can
        // abort it — see [badgeReconcileInput] and the two MinisApp call sites,
        // which now SKIP the reconcile on null instead of reconciling to empty.
        val tails = try {
            dao.lastMessageTailPerSession()
        } catch (e: Exception) {
            android.util.Log.w(
                "ChatRepository",
                "interruptedSessionIds: tail query failed — reporting UNKNOWN " +
                    "(PAUSED badges left untouched): ${e.message}",
            )
            return null
        }
        val result = HashSet<String>()
        try {
            execution?.let { result.addAll(it.pausedSessionIds()) }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            AppLogger.warning("ChatRepository", "interruptedSessionIds: pause query failed: ${e.message}")
            return null
        }
        for (row in tails) {
            if (isInterruptedTail(row.role, row.partsJson)) result.add(row.sessionId)
        }
        return result
    }

    /**
     * [T-android-session-paused-badge-hardkill] The interrupted-tail predicate
     * over a raw `parts_json` string. The rule itself lives in
     * [com.rikkaminis.app.agent.InterruptedTailDetector] (shared with
     * ChatSessionLifecycle.loadSession); this method only maps the persisted
     * JSON onto its primitive input:
     *   - role USER + ALL parts are tool_result (tools ran, next model call never
     *     fired), OR the single synthetic "Continue" reminder text part, OR
     *   - role USER + a plain text part with no reply after it at all (Case D,
     *     GH#262/#263), OR
     *   - role ASSISTANT + any tool_use part (model asked for tools that never ran)
     * Part type discriminator is the JSON "type" field — the @SerialName values
     * from [com.rikkaminis.app.data.model.ContentPart]: "toolUse" / "toolResult"
     * / "text" (camelCase, NOT snake_case); text payload is the "value" field.
     *
     * Deliberately does NOT check `SessionActivityTracker.isActive`: that
     * liveness gate is applied by the CALLER (`MinisApp` reconciles
     * `interruptedSessionIds() - SessionActivityTracker.activeSessions.value`),
     * the same split as loadSession — predicate answers "what shape is the
     * tail", liveness is the caller's call. Folding it in here would re-flag
     * every live session as paused. Case D must stay in the SHARED detector:
     * this set is the input to SessionBadgeStore.reconcileInterruptedSessions,
     * a set-difference op, so a session missing here loses its PAUSED badge on
     * the next foreground transition even though the chat still offers Resume.
     */
    private fun isInterruptedTail(role: String, partsJson: String): Boolean {
        val arr = runCatching { org.json.JSONArray(partsJson) }.getOrNull() ?: return false
        val kinds = ArrayList<InterruptedTailPartKind>(arr.length())
        var firstText: String? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val type = obj.optString("type")
            kinds.add(
                when (type) {
                    "text" -> InterruptedTailPartKind.TEXT
                    "toolUse" -> InterruptedTailPartKind.TOOL_USE
                    "toolResult" -> InterruptedTailPartKind.TOOL_RESULT
                    else -> InterruptedTailPartKind.OTHER
                },
            )
            if (i == 0 && type == "text") firstText = obj.optString("value")
        }
        return InterruptedTailDetector.isInterrupted(
            InterruptedTailSnapshot(role, kinds, firstText),
        )
    }

    suspend fun updateSessionTitle(id: String, title: String) {
        dao.updateSessionTitle(id, title, System.currentTimeMillis())
    }

    suspend fun updateSessionTitleAndCategory(id: String, title: String, category: String?) {
        dao.updateSessionTitleAndCategory(id, title, category, System.currentTimeMillis())
    }

    suspend fun updateSessionModel(sessionId: String, modelId: String) {
        dao.updateSessionModel(sessionId, modelId)
    }

    suspend fun updateSessionBinding(sessionId: String, binding: String, modelId: String) {
        dao.updateSessionBinding(sessionId, binding, modelId)
    }

    /**
     * Toggle a session's pin state.
     *
     * Pinning records [pinnedAt] on the row; the drawer's
     * [com.rikkaminis.app.ui.sessions.groupSessionsByDate] lifts pinned
     * sessions into the PINNED section sorted by pin time (newest first),
     * and [com.rikkaminis.app.ui.chat.ChatHistoryDrawer] keeps pinned
     * sessions visible even when they have zero messages.
     *
     * @param pinned true = pin (timestamp set to now), false = unpin
     *   (pinned_at reset to null). Idempotent either way.
     * @return the written `pinned_at` (null when unpinned). Callers that pin
     *   on someone else's behalf (sub-agent dispatch auto-pin) compare this
     *   value before unpinning, so a manual pin taken during the window is
     *   not undone by the restore.
     */
    suspend fun pinSession(sessionId: String, pinned: Boolean): Long? {
        val now = System.currentTimeMillis()
        val value = if (pinned) now else null
        dao.updatePinnedAt(sessionId, value, now)
        return value
    }

    /**
     * Delete a session: DB rows first, then the on-disk files.
     *
     * [F-225/F-236] Returns the on-disk [SessionFileStore.DeleteResult] so the
     * caller can tell a clean delete from a partial one. The result used to be
     * dropped on the floor here, which made `DeleteResult.fullyDeleted` a dead
     * property with zero readers anywhere in the tree: when a file was held
     * open or a mount was read-only, `deleteRecursively()` failed silently and
     * the user saw a session disappear from the list while its bytes stayed on
     * disk. A null [sessionFiles] (unit-test construction only) reports
     * `null` — "nothing was reclaimed and we can't tell you more".
     */
    suspend fun deleteSession(id: String): SessionFileStore.DeleteResult? {
        dao.deleteMessages(id)
        dao.deleteSession(id)
        // [fix/da1021-A] Cross-db cleanup — must run AFTER the session row is
        // gone (the rows are the source of truth for "session exists"; a
        // cleanup that raced ahead could be seen as legit by a concurrent
        // session). Failures are contained: the DB rows are already deleted,
        // so propagating an exception would only mislead the caller.
        runCatching { onSessionDeleted?.invoke(id) }.onFailure {
            AppLogger.warning(
                "ChatRepository",
                "onSessionDeleted($id) cleanup failed: ${it.message}",
            )
        }
        // [A: session file reclamation] Dropping the DB rows previously leaked
        // the bind-mounted session dir (minis-sessions/<id>: workspace /
        // attachments / offloads / browser) and any media, which kept burning
        // disk invisibly — the exact runaway-accumulation that also feeds the
        // backup-OOM (ConfigBackup.export bundles live session content).
        // Deleting a session means deleting the whole session, not just its text.
        val store = sessionFiles
        if (store == null) {
            // [Bug 4 / opt-2] Only unit-test construction reaches here; a null
            // store means on-disk files are NOT reclaimed and would leak
            // silently. Surface it loudly so a missing injection is caught in
            // CI/logs rather than masquerading as a successful delete.
            android.util.Log.w(
                "ChatRepository",
                "deleteSession: sessionFiles is null, skipping on-disk reclamation for $id",
            )
            return null
        }
        val result = store.deleteSessionFiles(id)
        if (!result.fullyDeleted) {
            // [F-225] The storage page already re-measures after a failed delete
            // so the user sees the truth there; the session-delete path had no
            // such signal. Log it so the residue is at least observable.
            AppLogger.warning(
                "ChatRepository",
                "deleteSession($id): partial on-disk reclamation " +
                    "(sessionDeleted=${result.sessionDeleted}, mediaDeleted=${result.mediaDeleted})" +
                    " — bytes may still be on disk",
            )
        }
        return result
    }

    /**
     * Row-only delete: drops the DB rows (and messages) but leaves the session's
     * on-disk files (minis-sessions/<id>/ dir and media) untouched.
     *
     * Used by the empty-session sweep (`cleanupIfEmptyOnExit`) — an "empty"
     * session is one with zero persisted messages, but its dir may still hold a
     * user's uploaded attachments / workspace files that they attached before
     * ever sending. We reclaim only when the USER deletes a session
     * (deleteSession above); auto-swept dead rows leave files for the orphan
     * reclamation path, which the user is shown and confirms explicitly.
     */
    suspend fun deleteSessionRowOnly(id: String) {
        dao.deleteMessages(id)
        dao.deleteSession(id)
        // [fix/da1021-A] Same cross-db cleanup as deleteSession: an
        // empty-session sweep (cleanupIfEmptyOnExit) removes rows that only
        // ever held a thinking / memory toggle — that toggle may have written
        // a session_skill_overrides row, so it must be reaped with the session.
        runCatching { onSessionDeleted?.invoke(id) }.onFailure {
            AppLogger.warning(
                "ChatRepository",
                "onSessionDeleted($id) cleanup failed (rowOnly): ${it.message}",
            )
        }
    }

    /**
     * [B: reclaim] Remove on-disk leftovers of sessions that no longer exist in
     * the DB (deleted sessions whose dirs survive, draft sessions that never
     * materialised). Returns a report of what was reclaimed.
     */
    suspend fun reclaimOrphanSessionFiles(): SessionFileStore.ReclaimReport {
        val store = sessionFiles ?: return SessionFileStore.ReclaimReport()
        val live = observeSessions().first().map { it.id }.toSet()
        return withContext(Dispatchers.IO) { store.reclaimOrphans(live) }
    }

    /**
     * [T-empty-session-residue] Delete sessions that never received a message.
     *
     * Backstop for the empty-chat residue bug: `cleanupIfEmptyOnExit()` only
     * runs from Compose's `onDispose`, so process death / task-swipe / crash /
     * configuration changes leave message-less rows behind permanently. This
     * runs on app start, where no lifecycle callback is required.
     *
     * @param activeIds sessions currently open — never swept, even if empty.
     * @param graceMillis rows updated more recently than this are left alone,
     *   so a chat mid first-send (row inserted, message not yet committed) is
     *   never deleted out from under the sender.
     * @return number of rows removed.
     */
    suspend fun deleteEmptySessions(
        activeIds: List<String> = emptyList(),
        graceMillis: Long = 60_000L,
    ): Int {
        val guarded = guardActiveIds(activeIds)
        val staleBefore = System.currentTimeMillis() - graceMillis
        // [dv21-a2] Third delete entry point, same contract. This sweep drops
        // `sessions` rows, so each removed id owes the cross-db cleanup that
        // deleteSession / deleteSessionRowOnly already run — it used to be the
        // one entry point that skipped `onSessionDeleted`, which left the
        // skills.db / mcp.db session overrides, the session-list badge and the
        // session-scoped offload grants behind for whatever session later
        // reused the id (and the hook KDoc in MinisApp already claimed the
        // sweep was covered).
        //
        // Order: snapshot the candidate ids (same guards) → DELETE (its guards
        // still apply inside the statement, so no row that acquired a message
        // is removed) → notify only the candidates that are really gone. A
        // candidate that survived means a first message landed in the window:
        // notifying it would reap a live session's overrides.
        val candidates = dao.selectEmptySessionIds(guarded, staleBefore)
        val deleted = dao.deleteEmptySessions(guarded, staleBefore)
        if (candidates.isEmpty()) return deleted
        val survivors = dao.existingSessionIds(candidates).toSet()
        for (id in candidates) {
            if (id in survivors) continue
            runCatching { onSessionDeleted?.invoke(id) }.onFailure {
                AppLogger.warning(
                    "ChatRepository",
                    "onSessionDeleted($id) cleanup failed (empty sweep): ${it.message}",
                )
            }
        }
        return deleted
    }

    suspend fun searchSessions(query: String): List<ChatSessionEntity> =
        dao.searchSessions("%$query%")

    fun observeMessages(sessionId: String): Flow<List<MessageEntity>> =
        dao.observeMessages(sessionId)

    /**
     * Load all messages for a session in bounded pages instead of a
     * single SELECT * batch. The legacy `dao.loadMessages` path issued
     * one query whose Cursor result, once materialised, easily exceeded
     * the per-CursorWindow 2 MB ceiling on a session containing even one
     * large tool_result blob (Issue #17) — Android then aborted with
     * SQLiteBlobTooBigException and the chat loader hung the UI thread.
     *
     * This paginated loader keeps each underlying query small enough that
     * the CursorWindow can hold a normal-shaped page. If a single page
     * still contains an individual >2MB row we fall back to fetching
     * that range row-by-row and substitute a proxy MessageEntity for
     * any single row that genuinely can't be materialised — the
     * transcript stays continuous instead of crashing the load.
     *
     * Existing oversized rows are not migrated; new oversized inserts
     * are prevented by the cap in [appendMessage].
     */
    suspend fun loadMessages(sessionId: String): List<MessageEntity> =
        // [mem-spike-diag] 会话加载是「打开/发消息立刻飙」的头号嫌疑路径：
        // 318 条消息 + 大量工具输出在这里被物化进内存。包一层阶段打点，
        // 把 ΔRSS / native heap 前后写进 memspike 日志。
        MemorySpikeRecorder.measurePhaseSuspend(
            kind = "phase:load-messages",
            detail = "session=$sessionId",
        ) {
            loadMessagesInner(sessionId)
        }

    /** [loadMessages] 的实现体（外层只做内存归因打点）。 */
    private suspend fun loadMessagesInner(sessionId: String): List<MessageEntity> {
        // T-android-crash-safe-mode-v2: defensive guard. ChatViewModel.loadSession
        // is already gated upstream, but loadMessages has other call sites
        // (compaction, fork, regenerate-title, debug menu) that could fire
        // from a foreground retry or a Flow collector before the safe-mode
        // dialog is dismissed. Returning an empty list mirrors the "no rows
        // for this session" branch and is harmless for every caller.
        if (com.rikkaminis.app.crash.CrashFrequencyDetector.isSafeMode()) {
            android.util.Log.w(
                "ChatRepository",
                "loadMessages: safe-mode active, skipping (sessionId=$sessionId)",
            )
            return emptyList()
        }
        val total = dao.messageCountForSession(sessionId)
        if (total == 0) return emptyList()
        val out = ArrayList<MessageEntity>(total)
        var offset = 0
        while (offset < total) {
            val limit = LOAD_PAGE_SIZE
            val page = loadPageTolerant(sessionId, offset, limit)
            if (page.isEmpty()) break
            out.addAll(page)
            offset += limit
        }
        return out
    }

    /**
     * Paged read that survives the per-CursorWindow 2 MB ceiling.
     *
     * Both the legacy `dao.loadMessages` batch and a plain
     * `dao.loadMessagesPage` materialise their rows into a single
     * CursorWindow, so one row holding a large tool_result blob (>2 MB)
     * aborts the whole read with [SQLiteBlobTooBigException] (Issue #17).
     * Every production paged read funnels through here so the degradation
     * policy lives in exactly one place: try the normal page, then fall
     * back to single-row pages, substituting an [oversizedProxyRow] for any
     * row that genuinely cannot be materialised — the slice stays
     * continuous instead of failing the caller.
     */
    private suspend fun loadPageTolerant(
        sessionId: String,
        offset: Int,
        limit: Int,
        // [fix/da1019-partsjson-funnel] Optional created_at bounds, forwarded
        // verbatim from loadMessagePage. The date-filtered query reads the same
        // columns of the same table, so it is exposed to the very same
        // CursorWindow ceiling — it funnels through here too instead of taking
        // its own raw DAO path (1018 FIX-D R1 registered that raw read; this
        // closes it). null/null keeps the pre-existing unbounded query.
        startMs: Long? = null,
        endMs: Long? = null,
    ): List<MessageEntity> = try {
        loadPageSlice(sessionId, offset, limit, startMs, endMs)
    } catch (e: SQLiteBlobTooBigException) {
        // Fall back to single-row pages so we can isolate the
        // offending blob(s) and serve the rest of the slice.
        loadPageRowByRow(sessionId, offset, limit, startMs, endMs)
    } catch (e: IllegalStateException) {
        // Some Room/SQLite combinations wrap the CursorWindow
        // overflow in IllegalStateException("Couldn't read row N,
        // col N from CursorWindow"); treat the same way.
        if (e.message?.contains("CursorWindow", ignoreCase = true) == true) {
            loadPageRowByRow(sessionId, offset, limit, startMs, endMs)
        } else {
            throw e
        }
    }

    /**
     * The single place that picks which paged DAO shape a slice read uses
     * (unbounded vs created_at-bounded). Kept separate from
     * [loadPageTolerant] so the degradation policy and the query selection stay
     * independently readable — and so `dao.loadMessagesPage*` has exactly one
     * call site, which `scripts/scan/parts_json_funnel_check.py` pins.
     */
    private suspend fun loadPageSlice(
        sessionId: String,
        offset: Int,
        limit: Int,
        startMs: Long? = null,
        endMs: Long? = null,
    ): List<MessageEntity> = if (startMs == null && endMs == null) {
        dao.loadMessagesPage(sessionId, offset, limit)
    } else {
        dao.loadMessagesPageInRange(sessionId, offset, limit, startMs, endMs)
    }

    private suspend fun loadPageRowByRow(
        sessionId: String,
        baseOffset: Int,
        limit: Int,
        startMs: Long? = null,
        endMs: Long? = null,
    ): List<MessageEntity> {
        val result = ArrayList<MessageEntity>(limit)
        for (i in 0 until limit) {
            val row = try {
                loadPageSlice(sessionId, baseOffset + i, 1, startMs, endMs).firstOrNull()
            } catch (e: SQLiteBlobTooBigException) {
                // [fix/audit-s5h2] a genuinely un-materialisable oversized row
                // is now represented by a proxy MessageEntity instead of being
                // silently DROPPED. The KDoc promises "substitute a proxy …
                // transcript stays continuous"; the previous `null ?: continue`
                // skipped the row entirely, so compaction / fork / rerun /
                // regenerate-title operated on a transcript with a hole (and
                // `out.size < total` downstream invariants broke). Keep the
                // row's identity + sort_order so downstream joins stay
                // continuous, and mark the content as elided.
                oversizedProxyRow(sessionId, baseOffset + i)
            } catch (e: IllegalStateException) {
                if (e.message?.contains("CursorWindow", ignoreCase = true) == true) {
                    oversizedProxyRow(sessionId, baseOffset + i)
                } else throw e
            }
            if (row != null) result.add(row)
        }
        return result
    }

    /** Placeholder row for a row too large to materialise (see KDoc above). */
    private fun oversizedProxyRow(sessionId: String, sortOrder: Int): MessageEntity {
        return MessageEntity(
            id = "oversized-$sessionId-$sortOrder",
            sessionId = sessionId,
            role = "assistant",
            partsJson = """[{"type":"text","value":"[oversized content elided]"}]""",
            createdAt = 0L,
            sortOrder = sortOrder,
        )
    }

    /**
     * [fix/meta1028-d1 F-04] Result of [loadMessagesTailTolerant]: the rows that
     * COULD be materialised, plus how many could not.
     *
     * The count is the whole point. The backup packer receives an empty list for
     * a session it cannot read, which is indistinguishable from "this session has
     * no messages" — the exported document then carries the session header with
     * zero messages and NO truncation note, i.e. a backup that reports success
     * while dropping a conversation. Returning the miss count lets the export
     * account for it (readFailures / chatTruncated) instead.
     */
    data class MessageTailLoad(
        val messages: List<MessageEntity>,
        /** Rows that exist in the DB but could not be read (never silently 0-by-0). */
        val unreadableRows: Int,
    )

    /** A dispatch/clear/edit between separate ledger and tail reads must not
     * produce an apparently complete backup of two different database states. */
    suspend fun loadHistoryExportSnapshot(
        sessionId: String,
        messageLimit: Int,
        executionLimit: Int,
    ): ChatHistoryExportSnapshot = dao.withHistoryExportTransaction {
        val ledger = execution?.exportSnapshot(sessionId, executionLimit)
        val total = dao.messageCountForSession(sessionId)
        val tail = loadMessagesTailTolerant(sessionId, messageLimit)
        ChatHistoryExportSnapshot(ledger, total, tail.messages, tail.unreadableRows)
    }

    /**
     * [fix/meta1028-d1 F-04] Tail read for the backup path, with the same
     * CursorWindow degradation policy as [loadPageTolerant] (which only serves
     * the per-session transcript reads).
     *
     * `dao.messagesLast` materialises up to 200 full rows — `parts_json` +
     * `reasoning_content` per row, each capped at 500 KB but never SUM-capped —
     * into one cursor. A single row past the window ceiling aborts the whole
     * read with [SQLiteBlobTooBigException]; ConfigBackup used to
     * `getOrDefault(emptyList())` that, so the session silently lost its entire
     * history in the backup. Here the failure degrades to one-row reads: the
     * healthy rows still ship, and the ones that genuinely cannot be read are
     * counted back to the caller instead of vanishing.
     *
     * Order matches `messagesLast` (newest first) on both paths — the packer
     * packs newest-first so the most recent context survives the budget.
     *
     * [fix/r3-data-1119 F-06] Newest-first is the WHOLE contract: the budget
     * packer walks this list from the head and `break`s at the first message
     * that does not fit, so whatever sits at the head is what a truncated
     * backup keeps. `ChatDao.messagesLast` already orders
     * `sort_order DESC LIMIT :limit`, and the degraded path below reads
     * `(total - 1) downTo start` — i.e. DESC too. The fast path used to run an
     * extra `.asReversed()` on the DAO result, flipping it to ASC only on the
     * healthy path, so a backup cut short by the byte budget kept the 200
     * messages it fetched and then dropped the NEWEST ones — irreversibly,
     * since a restore cannot recover messages the file never carried
     * (regression from FIX-META1028-D1). The two paths must return the same
     * direction; do not re-add a reversal here.
     */
    suspend fun loadMessagesTailTolerant(sessionId: String, limit: Int): MessageTailLoad {
        try {
            return MessageTailLoad(dao.messagesLast(sessionId, limit), unreadableRows = 0)
        } catch (e: Exception) {
            if (!isCursorWindowFailure(e)) throw e
            android.util.Log.w(
                "ChatRepository",
                "loadMessagesTailTolerant: batch read hit the CursorWindow ceiling " +
                    "(session=$sessionId, limit=$limit) — degrading to one-row reads: ${e.message}",
            )
        }
        val total = dao.messageCountForSession(sessionId)
        if (total == 0) return MessageTailLoad(emptyList(), unreadableRows = 0)
        val start = maxOf(0, total - limit)
        val out = ArrayList<MessageEntity>(minOf(limit, total))
        var unreadable = 0
        // Newest first, matching messagesLast's contract on the fast path.
        //
        // The single-row reads go through [loadPageSlice] rather than calling
        // `dao.loadMessagesPage` directly: parts_json_funnel_check [R1] pins that
        // shape to ONE call site (loadPageSlice), and a second raw call would be
        // a third way to reach the DAO with no byte cap on the way in.
        for (offset in (total - 1) downTo start) {
            try {
                out.addAll(loadPageSlice(sessionId, offset, 1))
            } catch (e: Exception) {
                if (!isCursorWindowFailure(e)) throw e
                unreadable += 1
            }
        }
        if (unreadable > 0) {
            android.util.Log.w(
                "ChatRepository",
                "loadMessagesTailTolerant: $unreadable message row(s) unreadable in " +
                    "session=$sessionId — they will be reported as dropped, not silently skipped",
            )
        }
        return MessageTailLoad(out, unreadable)
    }

    /**
     * [fix/meta1028-d1 F-04] The two exception shapes Android uses for "this row
     * does not fit in a CursorWindow" (see [loadPageTolerant], which inlines the
     * same test). Kept separate so the read paths added here do not copy it a
     * third time.
     */
    private fun isCursorWindowFailure(e: Throwable): Boolean = when (e) {
        is SQLiteBlobTooBigException -> true
        is IllegalStateException -> e.message?.contains("CursorWindow", ignoreCase = true) == true
        else -> false
    }

    // [F-234] `fromSortOrder` = delete boundary (inclusive), NOT a row count.
    suspend fun deleteMessagesAfter(sessionId: String, fromSortOrder: Int) =
        dao.deleteMessagesAfter(sessionId, fromSortOrder)

    /** Keep the original row ids and usage metadata. A result-only tail
     * has no preview, so the trimmed assistant supplies the new drawer text. */
    internal suspend fun trimToolTurn(
        assistant: MessageEntity,
        results: MessageEntity?,
        between: List<MessageEntity> = emptyList(),
    ): Boolean {
        val sid = assistant.sessionId
        if (assistant.role != "assistant") return false
        if (results != null && (results.sessionId != sid || results.role != "user" ||
                results.sortOrder <= assistant.sortOrder)) return false
        val tailOrder = (results ?: assistant).sortOrder
        if (tailOrder == Int.MAX_VALUE || between.any {
                it.sessionId != sid || it.role != "user" ||
                    it.sortOrder <= assistant.sortOrder || it.sortOrder >= tailOrder
            }) return false
        // Merging legacy split results must never replace the batch with
        // a text-only truncation notice. Abort before any destructive write.
        if (capPartsJsonForRow(assistant.partsJson) != assistant.partsJson ||
            (results != null && capPartsJsonForRow(results.partsJson) != results.partsJson)
        ) return false
        return dao.withToolRerunTransaction {
            if (dao.sessionIdOf(assistant.id) != sid ||
                (results != null && dao.sessionIdOf(results.id) != sid)
            ) return@withToolRerunTransaction false
            if (between.isNotEmpty()) dao.deleteMessagesByIdsChunked(between.map { it.id })
            deleteMessagesAfter(sid, tailOrder + 1)
            updateMessageParts(assistant.id, assistant.partsJson)
            if (results != null) {
                updateMessageParts(results.id, results.partsJson)
                updateSessionPreview(sid, assistant.partsJson)
            }
            true
        }
    }

    /**
     * [T-android-delete-user-message] Delete specific message rows and keep the
     * drawer preview honest.
     *
     * Distinct from [deleteMessagesAfter], which is a REWIND: this leaves every
     * row outside [ids] in place, so the turns after the deleted one survive.
     * The preview therefore has to be recomputed from the NEW tail — the old
     * value may have described a row that no longer exists (deleting the last
     * turn of a session), and `sessions.last_message` is what the session list
     * renders.
     *
     * Returns the owning session id, or null when [ids] resolved to nothing
     * (already deleted / never persisted — e.g. a UI-only bubble).
     */
    suspend fun deleteMessageRows(ids: List<String>): String? {
        if (ids.isEmpty()) return null
        val sessionId = dao.sessionIdOf(ids.first()) ?: return null
        dao.deleteMessagesByIdsChunked(ids)
        refreshTailPreviewAfterDelete(sessionId)
        return sessionId
    }

    /** Re-derive the preview without replacing a surviving non-previewable tail with null. */
    private suspend fun refreshTailPreviewAfterDelete(sessionId: String) {
        val tail = dao.lastMessageParts(sessionId)
        val preview = tail?.let { extractTextPreview(it) }
        if (tail != null && preview == null) return
        dao.updateLastMessage(sessionId, preview, System.currentTimeMillis())
    }

    /**
     * Rewrite a single message row's parts_json in place. Used by
     * [com.rikkaminis.app.ui.chat.ChatViewModel.rerunFromToolBlock]'s block-
     * boundary cut to trim the kept assistant row to the parts before the
     * target tool_use. Mirrors iOS ChatStore.updateMessageParts.
     */
    suspend fun updateMessageParts(id: String, partsJson: String) {
        // [fix/da1019-partsjson-funnel] Second writer of the same column, so it
        // takes the same ceiling: `ChatViewModel.rerunFromToolBlock` rewrites a
        // row in place with the parts of an existing (possibly oversized) row,
        // and an uncapped write here reinstates exactly the payload the append
        // path truncated — the 2 MB CursorWindow crash walks straight back in.
        dao.updateMessageParts(id, capPartsJsonForRow(partsJson))
        refreshTailPreviewAfterPartsRewrite(id, partsJson)
    }

    /**
     * [W1118-D5 F-03] Keep `sessions.last_message` in step when the row that
     * IS the session tail gets its parts rewritten.
     *
     * Two production callers rewrite parts in place:
     *  - `ChatViewModel.rerunFromToolBlock` first drops every row after the
     *    trimmed assistant row, so that row becomes the tail; the drawer kept
     *    showing the text of the tool call (or of the deleted turn) until the
     *    next append.
     *  - `ChatViewModel.updatePersistedAssistantTurn` (early turn persist)
     *    rewrites the just-appended assistant row with its final payload.
     *
     * The tail test reads the session id through a column projection
     * ([ChatDao.sessionIdOf]) — never the whole row, which is what
     * `dao_loadmessages_check` (and every big-session crash before it) is
     * about — and then compares the stored tail payload against the payload we
     * just wrote. A non-tail row leaves the preview alone: the drawer shows the
     * tail, and the tail is the authority for that column.
     *
     * `extractTextPreview` returning null keeps the previous preview, exactly
     * like [updateSessionPreview] (never blank a good line with nothing).
     */
    private suspend fun refreshTailPreviewAfterPartsRewrite(id: String, partsJson: String) {
        val sessionId = dao.sessionIdOf(id) ?: return
        if (dao.lastMessageParts(sessionId) != capPartsJsonForRow(partsJson)) return
        val preview = extractTextPreview(partsJson) ?: return
        dao.updateLastMessage(sessionId, preview, System.currentTimeMillis())
    }

    /** [T-error-persist-android] Set/clear the error sticker on a row by id. */
    suspend fun updateMessageErrorInfo(messageId: String, errorInfo: String?) =
        dao.updateMessageErrorInfo(messageId, errorInfo)

    /**
     * [T-error-persist-android] Set/clear the error sticker on a session's last
     * assistant row. See [ChatDao.updateLastAssistantError]. No-op when no
     * assistant row exists yet.
     */
    suspend fun updateLastAssistantError(sessionId: String, errorInfo: String?) =
        dao.updateLastAssistantError(sessionId, errorInfo)

    suspend fun appendMessage(
        sessionId: String,
        role: String,
        partsJson: String,
        tokenUsage: String? = null,
        reasoningContent: String? = null,
        // [T-usage-attribution] Identity of the provider/model that actually
        // produced this message's token usage (after fallback resolution).
        // Optional with defaults so legacy call sites are untouched.
        usageModelId: String? = null,
        usageEntryId: String? = null,
        // [F-233] Terminal error sticker. Callers that copy a message row
        // (SessionForkManager.duplicateSession) must carry this through, or the
        // copy loses the error state that ChatTranscriptRebuild reads.
        errorInfo: String? = null,
        // [surgery-1120 A-01] Deterministic row id for a streamed turn. A crash
        // between this insert and the transcript commit marker is recovered by
        // finding this same id (never by inventing a fresh UUID on retry).
        stableId: String? = null,
        // [fix/tool-result-receipt-1201] Opt-in to "the row is durable, so a
        // failure of the DERIVED session metadata (last_message preview /
        // updated_at) must not turn a committed append into a failed one".
        //
        // Defaults to FALSE on purpose: the other nine call sites (user turn,
        // fork, queue drain, partial-stream recovery, assistant turn) rely on
        // the historical contract where any failure — including the metadata
        // refresh — propagates, so their callers' retry/report logic stays
        // exactly as it was. Only [persistToolResultMessage] opts in, because
        // its caller is the agent loop's failure barrier: it retries an append
        // it believes failed, and a retry after a COMMITTED row has no stableId
        // to find it by, so it lands a duplicate tool_result row.
        //
        // CancellationException still propagates in both modes: a cancelled
        // coroutine must never be reported as a successful append.
        tolerateDerivedMetadataFailure: Boolean = false,
        // Durable queued inputs reuse a stable row after a process restart.
        // This opt-in returns its original receipt without reordering the row.
        reuseExistingStableId: Boolean = false,
    ): MessageEntity {
        if (reuseExistingStableId) {
            require(!stableId.isNullOrBlank()) { "Reusing a message requires a stable id" }
            dao.sessionIdOf(stableId)?.let { owner ->
                require(owner == sessionId) { "Stable message identity belongs to another conversation" }
                // Recovery is rare; keep this bounded page walk on the same tolerant
                // read path as every transcript reader instead of loading a large row
                // directly through a CursorWindow. An unreadable/deleted receipt must
                // fail rather than append a duplicate or move its sortOrder.
                val total = messageCount(sessionId)
                var offset = 0
                while (offset < total) {
                    val page = loadMessagePageRaw(sessionId, offset, LOAD_PAGE_SIZE)
                    page.firstOrNull { it.id == stableId }?.let { existing ->
                        require(existing.role == role) { "Stable message identity belongs to another role" }
                        return existing
                    }
                    if (page.isEmpty()) break
                    offset += LOAD_PAGE_SIZE
                }
                error("The saved message receipt is no longer readable")
            }
        }
        // [Diag-appendMessage] Step markers so a hang between tool-END and the
        // next LLM round can be pinned to the exact DAO call that never returns
        // (nextSortOrder / insertMessage / updateLastMessage). [log-observability
        // 2026-09-14] Promoted to AppLogger so the markers land in the structured
        // direct channel ([ChatRepository] rows in files/logs/*.log) for on-device
        // reconstruction; logcat still shows them under `Minis.ChatRepository`.
        val t0 = System.currentTimeMillis()
        AppLogger.info("ChatRepository", "appendMessage: enter session=$sessionId role=$role partsLen=${partsJson.length}")
        val sortOrder = dao.nextSortOrder(sessionId)
        AppLogger.info("ChatRepository", "appendMessage: nextSortOrder done sortOrder=$sortOrder (${System.currentTimeMillis() - t0}ms)")
        val now = System.currentTimeMillis()
        // Cap the body so a runaway tool_result (e.g. a 13 MB browser_use
        // dump — Issue #17) cannot land an oversize blob into a Room row
        // that later fails CursorWindow's 2 MB ceiling on read. We keep
        // the row in the same parts_json shape (text part) so downstream
        // parsers — UI rendering and JSON-array consumers in DAO/search
        // — never break on the truncated payload.
        //
        // [F-226] The budget is BYTES, not chars: CursorWindow's ceiling is a
        // byte ceiling, and the previous `partsJson.length` comparison let a
        // CJK/emoji payload reach ~3-4× the intended size (measured: 1.5 MB
        // for CJK, 2.0 MB for 4-byte emoji against a 500 KB nominal cap) —
        // exactly the SQLiteBlobTooBigException this guard exists to prevent.
        val capped = capPartsJsonForRow(partsJson)
        val cappedReasoning = capReasoningContentForRow(reasoningContent)
        val message = MessageEntity(
            id = stableId ?: UUID.randomUUID().toString(),
            sessionId = sessionId,
            role = role,
            partsJson = capped,
            createdAt = now,
            tokenUsage = tokenUsage,
            sortOrder = sortOrder,
            reasoningContent = cappedReasoning,
            usageModelId = usageModelId,
            usageEntryId = usageEntryId,
            errorInfo = errorInfo,
        )
        val persisted: MessageEntity = try {
            AppLogger.info("ChatRepository", "appendMessage: insertMessage enter id=${message.id}")
            dao.insertMessage(message)
            AppLogger.info("ChatRepository", "appendMessage: insertMessage done (${System.currentTimeMillis() - t0}ms)")
            message
        } catch (e: SQLiteConstraintException) {
            // [RC15] Unique (session_id, sort_order) constraint violated —
            // another concurrent append raced to the same sort_order. Retry
            // with a fresh sort_order from the DB.
            //
            // [dv29-A2] …but ONLY that one. This catch used to assume every
            // SQLiteConstraintException was the sort_order race. A FOREIGN KEY
            // failure (`messages.session_id → chat_sessions.id`, code 787) is
            // not: re-reading `nextSortOrder` for a session with no row returns
            // 0, the replay repeats the identical insert against the identical
            // missing parent, and the second throw escaped the catch — as an
            // uncaught coroutine exception it killed the process (ACRA,
            // 2026-10-24 12:57 ×2 via `minis-sessions-cli send --session
            // <missing id>`). Decide from the message, retry only the race, and
            // re-throw everything else as a CLASSIFIED failure so callers can
            // report it instead of dying.
            val conflict = classifyMessageInsertConstraint(e.message)
            if (conflict != MessageInsertConflict.SORT_ORDER &&
                conflict != MessageInsertConflict.UNKNOWN
            ) {
                AppLogger.warning(
                    "ChatRepository",
                    "appendMessage: insert rejected ($conflict) — not retried " +
                        "(session=$sessionId id=${message.id})",
                )
                throw MessageInsertRejectedException(conflict, sessionId, e)
            }
            val retrySortOrder = dao.nextSortOrder(sessionId)
            AppLogger.info("ChatRepository", "appendMessage: constraint-retry re-order=$retrySortOrder (original=$sortOrder)")
            // NB: keep `.also { }` as this block's last expression — it's the
            // MessageEntity the `persisted` val is initialized from. Logging
            // AFTER it would make the block's inferred type `Any` (AppLogger.info → Unit).
            message.copy(sortOrder = retrySortOrder).also {
                try {
                    dao.insertMessage(it)
                } catch (retry: SQLiteConstraintException) {
                    // [dv29-A2] The replay is allowed exactly once, and a
                    // SECOND failure never leaves this function as a raw
                    // constraint exception: whatever it was, it is now a
                    // classified `MessageInsertRejectedException` (the ACRA
                    // process kill started here, on the un-caught second throw).
                    val retryConflict = classifyMessageInsertConstraint(retry.message)
                    AppLogger.warning(
                        "ChatRepository",
                        "appendMessage: retry also rejected ($retryConflict) — " +
                            "giving up (session=$sessionId id=${message.id})",
                    )
                    throw MessageInsertRejectedException(
                        if (retryConflict == MessageInsertConflict.UNKNOWN) conflict else retryConflict,
                        sessionId,
                        retry,
                    )
                }
                AppLogger.info("ChatRepository", "appendMessage: insertMessage(retry) done (${System.currentTimeMillis() - t0}ms)")
            }
        }
        // [fix/tool-result-receipt-1201] THE ROW IS ALREADY DURABLE HERE. The
        // INSERT above committed it; everything below only refreshes DERIVED
        // session metadata (`last_message` preview / `updated_at`).
        //
        // Whether that failure decides this call's outcome is the CALLER's
        // decision, not a global one. The tool-result path opts in
        // (`tolerateDerivedMetadataFailure = true`): its retry cannot find a
        // committed row (no stableId on that path), so a committed row reported
        // as a failure becomes a DUPLICATE tool_result row. Every other caller
        // keeps the historical contract — metadata failures still propagate —
        // so their retry / reporting logic is untouched by this fix.
        //
        // Cancellation propagates untouched in both modes: a cancelled
        // coroutine must not be reported as success.
        try {
            val preview = extractTextPreview(capped)
            AppLogger.info("ChatRepository", "appendMessage: updateLastMessage enter hasPreview=${preview != null}")
            if (preview != null) {
                dao.updateLastMessage(sessionId, preview, now)
            } else {
                // [fix/preview-null-overwrite] A toolResult-only tail parses to a
                // null preview: every tool round of a multi-agent turn lands
                // a user row whose parts are all tool_result (no text part), and
                // extractTextPreview only understands text/mediaRef/toolUse.
                // Overwriting last_message with null left the drawer's second line
                // blank for the whole next model round -- minutes with slow models.
                // Keep the previous preview instead (mirrors
                // updateSessionPreview's no-op-on-null guard in this same class)
                // and only bump updated_at so date grouping / ordering stay live.
                // No consumer depends on a null preview: the drawer surfaces
                // sessions by message counts (P0-1-drawer-title-visibility) and
                // the PAUSED badge derives from role + parts_json
                // (interruptedSessionIds), never from last_message.
                dao.touchSession(sessionId, now)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!tolerateDerivedMetadataFailure) {
                // Historical contract: a failed metadata refresh fails the
                // append, even though the row is durable. Callers that need
                // the durable row instead opt in explicitly.
                AppLogger.warning(
                    "ChatRepository",
                    "appendMessage: row committed but session preview refresh failed " +
                        "(${e.javaClass.simpleName}: ${e.message?.take(80)}) -- propagating " +
                        "(session=$sessionId id=${persisted.id})",
                )
                throw e
            }
            // The row is durable; only the derived preview / updated_at refresh
            // failed. Report it (the list catches up on the next append) and hand
            // back the committed row -- the alternative is a caller that retries
            // an append that already succeeded.
            AppLogger.warning(
                "ChatRepository",
                "appendMessage: row committed but session preview refresh failed " +
                    "(${e.javaClass.simpleName}: ${e.message?.take(80)}) -- returning the durable row " +
                    "(session=$sessionId id=${persisted.id})",
            )
        }
        AppLogger.info("ChatRepository", "appendMessage: updateLastMessage done (${System.currentTimeMillis() - t0}ms)")
        return persisted
    }

    /**
     * [T-android-session-last-message-live-tool-call] Update ONLY the session's
     * `last_message` preview (and `updated_at`) from an in-progress assistant
     * turn's parts_json — WITHOUT inserting a message row. The agent loop
     * persists the authoritative assistant row only at turn end (after tools
     * execute); during a long tool call the session list would otherwise show a
     * stale preview (or "No messages yet" for a turn with no prior text). This
     * pushes the live tool-call summary / partial text into the list the moment
     * the model emits it, mirroring how iOS overlays the live VM's last message.
     *
     * Uses the same [extractTextPreview] as [appendMessage], so a text-only turn
     * shows its text and a tool-only turn shows the tool summary. No-op when the
     * payload yields no preview (avoids overwriting a good preview with null).
     */
    suspend fun updateSessionPreview(sessionId: String, partsJson: String) {
        AppLogger.info("ChatRepository", "updateSessionPreview: enter session=$sessionId")
        val preview = extractTextPreview(partsJson) ?: return
        dao.updateLastMessage(sessionId, preview, System.currentTimeMillis())
    }

    private fun extractTextPreview(partsJson: String): String? {
        // [D05 public fallback] One projection decides what this face may read:
        // the private replay part is removed as a whole part before any parse,
        // and the non-array legacy fallback below is the PROJECTED spelling —
        // never the original row.
        val projection = AnthropicReplayPublicProjection.project(partsJson)
        val array = projection.parts
            ?: return projection.partsJson.takeIf { it.isNotBlank() }?.let(::cleanPreview)
        try {
            var hasMedia = false
            // T-android-session-last-message-tool-call: also track the most
            // recent tool_use so a mid-tool-call assistant turn (no text yet)
            // renders as a short tool summary instead of falling through to
            // "No messages yet" in the session list.
            var lastToolUse: org.json.JSONObject? = null
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val type = obj.optString("type")
                if (type == "text") {
                    val text = obj.optString("value", "")
                    if (text.isNotBlank()) {
                        return cleanPreview(text)
                    }
                } else if (type == "mediaRef") {
                    hasMedia = true
                } else if (type == "toolUse") {
                    val v = obj.optJSONObject("value")
                    if (v != null) lastToolUse = v
                }
            }
            if (hasMedia) return "[Image]"
            if (lastToolUse != null) return summarizeToolUse(lastToolUse)
        } catch (_: Exception) {
            return cleanPreview(projection.partsJson)
        }
        return null
    }

    /**
     * Build a short preview string for a `toolUse` value block. Used by the
     * session list when an assistant turn is mid-tool-call and has no text
     * part yet. Strategy mirrors iOS ChatStore.summarizeToolUse (T-ios-
     * session-last-message-tool-call):
     *   1. Prefer model-supplied `tool_title` (carried in the on-disk shape
     *      as `value.description`, or inside the embedded `input` JSON).
     *   2. Else pick the most meaningful arg per known tool family.
     *   3. Else fall back to `🔧 <toolName>`.
     * Output capped at 100 chars to match cleanPreview's text ceiling.
     */
    private fun summarizeToolUse(value: org.json.JSONObject): String {
        val toolName = value.optString("name", "")
        // `description` is where ChatViewModel persists the captured
        // tool_title (see writeAssistantParts / writeAssistantPartsForLive
        // in ChatViewModel.kt — both pass block.toolTitle into "description").
        val description = value.optString("description", "").trim()

        // `input` is stored as an escaped JSON STRING, not a nested object
        // (see ChatViewModel.kt:6491 / :6539). Parse defensively.
        val input: org.json.JSONObject = try {
            val raw = value.opt("input")
            when (raw) {
                is org.json.JSONObject -> raw
                is String -> if (raw.isBlank()) org.json.JSONObject() else org.json.JSONObject(raw)
                else -> org.json.JSONObject()
            }
        } catch (_: Exception) {
            org.json.JSONObject()
        }

        fun str(key: String): String? {
            val v = input.optString(key, "").trim()
            return if (v.isEmpty()) null else v
        }
        fun cap(s: String, n: Int = 100): String =
            if (s.length > n) s.substring(0, n) + "…" else s

        // 1. tool_title — checked both on the outer `description` field and
        //    inside `input` (the model writes it into args; we mirror what
        //    iOS does and accept either location).
        val title = str("tool_title") ?: description.takeIf { it.isNotEmpty() }
        if (title != null) return cap(cleanPreview(title))

        // 2. per-tool key argument
        when (toolName) {
            "shell_execute" -> str("command")?.let { return cap(cleanPreview("$ $it")) }
            "file_read" -> str("path")?.let { return cap(cleanPreview("Reading $it")) }
            "file_write" -> str("path")?.let { return cap(cleanPreview("Writing $it")) }
            "file_edit" -> str("path")?.let { return cap(cleanPreview("Editing $it")) }
            "browser_use" -> {
                val action = str("action") ?: "browse"
                val url = str("url")
                return if (url != null) cap(cleanPreview("$action $url"))
                else cap(cleanPreview("browser_use $action"))
            }
            "conversation_history" -> {
                // [U10] Show what was looked up: the query, or "reading back" for
                // a plain tail read. Without this the block title falls back to a
                // raw "conversation_history" argument dump.
                val q = str("query")
                return cap(cleanPreview(if (q != null) "history: $q" else "reading back the conversation"))
            }
            "memory_write" -> str("content")?.let { return cap(cleanPreview("memory_write: $it")) }
            "memory_get" -> {
                val arr = input.optJSONArray("keywords")
                if (arr != null && arr.length() > 0) {
                    val joined = buildString {
                        for (i in 0 until arr.length()) {
                            if (i > 0) append(", ")
                            append(arr.optString(i))
                        }
                    }
                    if (joined.isNotBlank()) return cap(cleanPreview("memory_get: $joined"))
                }
                str("keywords")?.let { return cap(cleanPreview("memory_get: $it")) }
            }
        }

        // 3. final fallback
        return cap("🔧 ${toolName.ifBlank { "tool" }}")
    }

    private fun cleanPreview(raw: String): String {
        return stripSystemReminders(raw)
            .replace(Regex("[\r\n]+"), " ")      // newlines → space
            .replace(Regex("#{1,6}\\s"), "")      // headings: ## Title → Title
            .replace(Regex("\\*{1,3}|_{1,3}"), "")// bold/italic markers
            .replace(Regex("~~"), "")              // strikethrough
            .replace(Regex("`{1,3}"), "")          // inline/fenced code markers
            .replace(Regex("^\\s*[-*+]\\s", RegexOption.MULTILINE), "") // list bullets
            .replace(Regex("^\\s*\\d+\\.\\s", RegexOption.MULTILINE), "") // ordered list
            .replace(Regex("^>\\s?", RegexOption.MULTILINE), "")       // blockquote
            .replace(Regex("\\[([^]]+)]\\([^)]+\\)"), "$1") // [text](url) → text
            .replace(Regex("!\\[([^]]*)]\\([^)]+\\)"), "$1") // ![alt](url) → alt
            .replace(Regex("\\s{2,}"), " ")        // collapse whitespace
            .trim()
            .take(100)
    }

    // ───────────────── T188: minis-sessions-cli backend ─────────────────
    //
    // Three high-level queries surfaced to SessionsOffloadHandler. The DAO
    // side handles raw SQL + result projection; we add the JSON parsing,
    // text extraction, and snippet trimming. Mirrors iOS
    // `ChatStore.swift` L774-1023 line-by-line so the offload tool's
    // output shape is identical across platforms.

    /**
     * Backs `minis-sessions-cli list`. Returns sessions ordered by
     * last_active DESC, optionally filtered by id list, keyword AND, and
     * a date range on `updated_at` (so the user's "show me sessions
     * touched in March 2026" works on the timestamp the session-list UI
     * already exposes).
     *
     * Keyword AND semantics: each keyword has to land *somewhere* — in
     * the title or in any message's parts_json. Two keywords mean both
     * must match (possibly in different messages). This matches iOS,
     * which intentionally avoids requiring keywords to co-occur in one
     * row so a multi-turn session about "python" + "flask" still hits.
     */
    suspend fun querySessionsMeta(
        sessionIds: List<String>?,
        keywords: List<String>?,
        limit: Int,
        startMs: Long?,
        endMs: Long?,
    ): List<SessionMeta> {
        val conditions = mutableListOf<String>()
        val args = mutableListOf<Any>()

        if (!sessionIds.isNullOrEmpty()) {
            conditions += "s.id IN (${sessionIds.joinToString(",") { "?" }})"
            args.addAll(sessionIds)
        }
        if (startMs != null) {
            conditions += "s.updated_at >= ?"
            args += startMs
        }
        if (endMs != null) {
            conditions += "s.updated_at <= ?"
            args += endMs
        }
        if (!keywords.isNullOrEmpty()) {
            for (kw in keywords) {
                val pat = "%$kw%"
                conditions +=
                    "(s.title LIKE ? OR EXISTS (SELECT 1 FROM messages m " +
                    "WHERE m.session_id = s.id AND m.parts_json LIKE ?))"
                args += pat
                args += pat
            }
        }
        val where = if (conditions.isEmpty()) "" else "WHERE " + conditions.joinToString(" AND ")
        // [fix/meta1028-d1 F-04] The preview column is BOUNDED. `preview` is
        // `.take(60)` of the first user message's TEXT, but the subquery used to
        // hand the whole `parts_json` (legally up to MAX_MESSAGE_PARTS_JSON_BYTES
        // = 500 KB per row) to the cursor for every session in `limit` — the
        // aggregate is unbounded, and an oversized row aborts the query
        // (CursorWindow), which the CLI surfaces as an INTERNAL error instead of
        // a listing. 8 KB of the array covers a text-first message several times
        // over; when the text part sits behind a large binary part the preview
        // degrades to absent (it is an optional field) instead of failing the
        // whole call. SUBSTR counts CHARACTERS in SQLite, so a CJK-heavy row
        // still reads at most ~24 KB.
        val sql = """
            SELECT s.id, s.title,
                   (SELECT SUBSTR(m2.parts_json, 1, $PREVIEW_JSON_CHARS) FROM messages m2
                    WHERE m2.session_id = s.id AND m2.role = 'user'
                    ORDER BY m2.sort_order ASC LIMIT 1) AS first_user_msg,
                   s.source, s.created_at, s.updated_at,
                   (SELECT COUNT(*) FROM messages m3 WHERE m3.session_id = s.id) AS msg_count
            FROM sessions s
            $where
            ORDER BY s.updated_at DESC
            LIMIT ?
        """.trimIndent()
        args += limit

        val rows = dao.runSessionsMetaQuery(
            androidx.sqlite.db.SimpleSQLiteQuery(sql, args.toTypedArray()),
        )
        return rows.map { r ->
            val preview = r.firstUserMsg?.let { extractTextForOffload(it, role = "user") }
                ?.takeIf { it.isNotBlank() }
                ?.take(60)
            SessionMeta(
                id = r.id,
                title = r.title,
                preview = preview,
                source = r.source,
                startedAt = r.createdAt,
                lastActive = r.updatedAt,
                messageCount = r.msgCount,
            )
        }
    }

    /**
     * Search the same visible text as the transcript. Filtering the serialized
     * JSON with LIKE would miss escaped characters, joined parts and Unicode
     * case pairs. Page by a stable key so inserts cannot shift later pages.
     */
    suspend fun searchMessages(
        sessionIds: List<String>?,
        keywords: List<String>,
        limit: Int,
        startMs: Long?,
        endMs: Long?,
        role: String? = null,
        before: MessageSearchMatch? = null,
    ): List<MessageSearchMatch> = withContext(Dispatchers.Default) {
        val terms = keywords.filter { it.isNotEmpty() }.distinct()
        if (terms.isEmpty() || limit <= 0) return@withContext emptyList()
        val out = mutableListOf<MessageSearchMatch>()
        var cursorTime = before?.createdAt
        var cursorId = before?.messageId
        var readAhead = false
        val pending = ArrayDeque<List<MessageSearchRow>>()
        while (out.size < limit) {
            ensureActive()
            val page = MessageSearchPage(sessionIds, startMs, endMs, role, cursorTime, cursorId)
            // The session index orders by sort_order, not created_at. After a
            // rejected page, amortize the sort over several body-sized batches.
            // Keep short searches, dense hits and unscoped searches on the direct path.
            if (readAhead && pending.isEmpty()) {
                val window = dao.runMessageSearchQuery(page.query(refLimit = MessageSearchPage.REF_WINDOW))
                if (window.isEmpty()) break
                pending.addAll(window.chunked(MessageSearchPage.SIZE))
                ensureActive()
            }
            val refs = pending.removeFirstOrNull()
            val rows = try {
                if (refs == null) dao.runMessageSearchQuery(page.query()) else dao.loadMessageSearchBodies(refs)
            } catch (e: Exception) {
                if (e is CancellationException || !isCursorWindowFailure(e)) throw e
                // Even an unreadable last row must advance the cursor. Keep its
                // reference with an empty body and skip it during projection.
                val retry = refs ?: dao.runMessageSearchQuery(page.query(refLimit = MessageSearchPage.SIZE))
                retry.map { ref ->
                    ensureActive()
                    val message = try {
                        dao.getMessage(ref.id)
                    } catch (rowError: Exception) {
                        if (rowError is CancellationException || !isCursorWindowFailure(rowError)) throw rowError
                        null
                    }
                    if (message != null && message.sessionId == ref.sessionId &&
                        message.role == ref.role && message.createdAt == ref.createdAt
                    ) ref.copy(partsJson = message.partsJson) else ref
                }
            }
            val hitsBefore = out.size
            for (row in rows) {
                ensureActive()
                val snippet = row.visibleSearchSnippet(terms) ?: continue
                out += MessageSearchMatch(row.sessionId, row.id, row.role, row.createdAt, snippet)
                if (out.size == limit) break
            }
            if (rows.size < MessageSearchPage.SIZE) break
            cursorTime = rows.last().createdAt
            cursorId = rows.last().id
            if (!sessionIds.isNullOrEmpty() && out.size == hitsBefore) readAhead = true
        }
        out
    }

    /**
     * Backs `minis-sessions-cli messages --id ... --offset --limit`.
     * Skips messages whose extracted text is blank (system-only reminder
     * content, all-tool-use turns) so the agent sees a contiguous
     * user-visible transcript.
     */
    suspend fun loadMessagePage(
        sessionId: String,
        offset: Int,
        limit: Int,
        // [T-android-sessions-cli-full] Per-message text cap. Default stays the
        // documented 600; `minis-sessions-cli messages --full` passes
        // MESSAGE_TEXT_MAX_FULL (50000) so exports aren't silently gutted.
        maxChars: Int = MESSAGE_TEXT_MAX,
        // [T-android-sessions-cli-messages-daterange] GH#200. Inclusive,
        // independently optional created_at bounds; null = unbounded on that
        // side, so existing callers keep the previous behaviour untouched
        // (they don't pass these, and the two-arg fast path is taken).
        startMs: Long? = null,
        endMs: Long? = null,
    ): List<MessagePageItem> {
        // [fix/da1019-partsjson-funnel] Both branches funnel through the same
        // tolerant pager. The unbounded branch used to call
        // `dao.loadMessagesPage` directly, so a single >2 MB row inside the
        // page aborted the whole call (SessionsOffloadHandler / `minis-sessions-cli
        // messages` got SQLiteBlobTooBigException instead of a degraded slice).
        val rows = loadPageTolerant(sessionId, offset, limit, startMs, endMs)
        return rows.mapNotNull { e ->
            val text = extractTextForOffload(e.partsJson, e.role)
            if (text.isBlank()) return@mapNotNull null
            MessagePageItem(
                e.id, e.role, e.createdAt, text.take(maxChars),
                // Mark messages that exceeded the cap so the caller can emit
                // "truncated": true (mirrors iOS SessionsOffloadBridge).
                truncated = text.length > maxChars,
            )
        }
    }

    suspend fun messageCount(sessionId: String): Int = dao.messageCountForSession(sessionId)

    /**
     * [T-android-sessions-cli-messages-daterange] Count under the same
     * optional range [loadMessagePage] filters by, so the `total` a caller
     * reports and the slice it returned always describe the same set.
     *
     * The null/null fast path keeps the pre-existing query (and its plan)
     * for callers that pass no range, mirroring [loadMessagePage].
     */
    suspend fun messageCountInRange(sessionId: String, startMs: Long?, endMs: Long?): Int =
        if (startMs == null && endMs == null) {
            dao.messageCountForSession(sessionId)
        } else {
            dao.messageCountForSessionInRange(sessionId, startMs, endMs)
        }

    /**
     * Paginated raw [MessageEntity] page — used by [com.rikkaminis.app.share.ChatExporter]
     * to stream-export long sessions without loading every message into
     * memory. Unlike [loadMessagePage] this does not strip / project the
     * row; the exporter needs the full `parts_json` payload to serialize.
     *
     * Routed through [loadPageTolerant] so a session containing a
     * un-materialisable (>2 MB) blob degrades one row at a time instead of
     * aborting the whole export (the exporter's own catch turns a throw
     * into a failed export, not a degraded one).
     */
    suspend fun loadMessagePageRaw(
        sessionId: String,
        offset: Int,
        limit: Int,
    ): List<MessageEntity> =
        loadPageTolerant(sessionId, offset, limit)

    /**
     * Walk parts_json and concatenate every `{type:"text", value:...}`
     * block (newline-joined) after running [stripSystemReminders] on
     * each. Distinct from [extractTextPreview] / [cleanPreview] above —
     * those collapse markdown for a 100-char single-line preview, while
     * this preserves the full text the offload caller wants to inspect.
     *
     * Precedence when a message mixes part kinds (only the first
     * non-empty tier is returned, so a message carrying both mediaRef
     * and toolUse yields "[Image]" — deliberate, since the consumers are
     * previews and a user-visible transcript where the typed text or the
     * media marker is the more useful signal than the tool list):
     *   1. text blocks (joined)
     *   2. "[Image]" when any mediaRef exists
     *   3. tool names / tool_title when any toolUse exists
     *   4. "[Tool result: …]" summaries when any toolResult exists
     */
    private fun extractTextForOffload(partsJson: String, role: String): String {
        val projection = AnthropicReplayPublicProjection.project(partsJson)
        val arr = projection.parts ?: return stripSystemReminders(projection.partsJson)
        return try {
            val texts = mutableListOf<String>()
            var hasMedia = false
            val toolUses = mutableListOf<org.json.JSONObject>()
            val toolResults = mutableListOf<org.json.JSONObject>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                when (o.optString("type")) {
                    "text" -> {
                        val v = o.optString("value", "")
                        if (v.isNotBlank()) {
                            val cleaned = stripSystemReminders(v)
                            // [fix-think-closer-third-face] Same orphan-closer
                            // rule as the other read faces (assistant rows
                            // only — user rows carry tool output where a
                            // `</thinking>` is evidence, not an artifact).
                            texts.add(
                                if (role == "assistant") stripOrphanThinkClosers(cleaned) else cleaned,
                            )
                        }
                    }
                    "mediaRef" -> hasMedia = true
                    "toolUse" -> o.optJSONObject("value")?.let { toolUses.add(it) }
                    "toolResult" -> o.optJSONObject("value")?.let { toolResults.add(it) }
                }
            }
            if (texts.isNotEmpty()) return texts.joinToString("\n")
            if (hasMedia) return "[Image]"
            if (toolUses.isNotEmpty()) {
                return toolUses.joinToString(", ") { tu ->
                    val title = tu.optString("name", "tool")
                    val inp = tu.optString("input", "")
                    val toolTitle = try {
                        org.json.JSONObject(inp).optString("tool_title", "")
                    } catch (_: Exception) { "" }
                    if (toolTitle.isNotBlank()) toolTitle.take(100) else title
                }
            }
            if (toolResults.isNotEmpty()) {
                return toolResults.joinToString("\n") { tr ->
                    val output = tr.optString("output", "").take(200)
                    "[Tool result: $output]"
                }
            }
            ""
        } catch (_: Exception) {
            stripSystemReminders(projection.partsJson)
        }
    }

    companion object {
        /**
         * [T-empty-session-residue] Room rejects an empty `IN ()` list, so an
         * empty active-set must be replaced with a sentinel that can never
         * match a real session id. Extracted for unit testing the guard —
         * getting this wrong means either a crash (empty IN) or, if the
         * sentinel ever equalled a real id, deleting a live session.
         */
        internal fun guardActiveIds(activeIds: List<String>): List<String> =
            if (activeIds.isEmpty()) listOf("") else activeIds

        // <system-reminder>...</system-reminder> blocks are runtime nudges
        // injected into user-role messages by the harness (e.g. task-tracker
        // reminders). They never represent what the user actually typed, so
        // they must not show up in the session-list "last message" preview.
        // DOTALL flag covers multi-line reminder bodies; reluctant
        // quantifier so back-to-back reminders don't merge into one match.
        private val SYSTEM_REMINDER_RE =
            Regex("""<system-reminder>.*?</system-reminder>""", RegexOption.DOT_MATCHES_ALL)

        internal fun stripSystemReminders(raw: String): String =
            SYSTEM_REMINDER_RE.replace(raw, "").trim()

        // T188: snippet/length caps mirror iOS SessionsOffload.m. 600 chars
        // is a balance between giving the agent enough context to
        // disambiguate similar messages and not blowing past the agent's
        // context budget on a long search result.
        internal const val SNIPPET_MAX = 600
        internal const val MESSAGE_TEXT_MAX = 600
        // [T-android-sessions-cli-full] Per-message cap when the caller passes
        // `--full` — matches iOS SessionsOffloadBridge's 50_000 and the CLI
        // help's documented upper bound. A single message beyond this is still
        // truncated and flagged with "truncated": true.
        internal const val MESSAGE_TEXT_MAX_FULL = 50_000

        // Issue #17 — page size for the chat loader. 200 rows per query
        // keeps a normal-shaped CursorWindow well under 2 MB while
        // still amortising query overhead for long sessions.
        private const val LOAD_PAGE_SIZE = 200

        /**
         * [fix/meta1028-d1 F-04] How much of `parts_json` `querySessionsMeta`
         * may pull per session for its 60-char preview — see the SQL comment.
         * SQLite's SUBSTR counts characters, so the worst case (3-byte CJK) is
         * ~24 KB per row.
         */
        private const val PREVIEW_JSON_CHARS = 8192

        // Issue #17 — hard cap on a single message's parts_json. 500_000
        // BYTES (not chars — [F-226]): a payload truncated to this many
        // UTF-8 bytes plus the JSON wrapper stays comfortably inside a
        // single 2 MB CursorWindow, which is a byte ceiling. The previous
        // char-based comparison let CJK/emoji payloads reach 3-4× this
        // figure and hit the exact CursorWindow failure it guarded against.
        internal const val MAX_MESSAGE_PARTS_JSON_BYTES = 500_000

        /**
         * [F-226] Take the longest prefix of [text] whose UTF-8 encoding is at
         * most [maxBytes], never splitting a surrogate pair (a lone surrogate
         * would encode as U+FFFD and corrupt the tail).
         */
        internal fun takeByUtf8Bytes(text: String, maxBytes: Int): String {
            if (text.isEmpty() || maxBytes <= 0) return ""
            // Fast path: whole string already fits (avoids the scan for the
            // overwhelmingly common small-payload case).
            if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val c = text[i]
                val charBytes = when {
                    c.code < 0x80 -> 1
                    c.code < 0x800 -> 2
                    Character.isHighSurrogate(c) && i + 1 < text.length -> 4
                    else -> 3
                }
                if (bytes + charBytes > maxBytes) break
                bytes += charBytes
                i += if (charBytes == 4) 2 else 1
            }
            return text.substring(0, i)
        }

        /** [F-226] The user-visible truncation notice appended to a capped payload. */
        private fun truncationMarker(original: String): String =
            "\n\n[Content truncated at " +
                "${MAX_MESSAGE_PARTS_JSON_BYTES / 1000} KB — original length " +
                "${original.length} chars]"

        /**
         * [fix/early-persist-row-cap] The single funnel for the per-row
         * `parts_json` size ceiling. Every write of that column must go
         * through here — a row that exceeds
         * [MAX_MESSAGE_PARTS_JSON_BYTES] is not a lint issue, it is the
         * Issue #17 crash (SQLiteBlobTooBigException when the loader reads
         * the row back out of a 2 MB CursorWindow).
         *
         * The ceiling used to be applied *implicitly*, by the only writer
         * being [appendMessage]. The early-turn-persist path added a second
         * writer ([ChatViewModel.updatePersistedAssistantTurn] →
         * [ChatDao.updateMessageParts]) that edits the same row in place, so
         * the cap has to live where both writers can share it — otherwise
         * the post-tool rewrite silently reinstates the oversize payload the
         * append had just truncated (a tool_use `input` carries the full tool
         * arguments: a large file_write/bash body lands here verbatim).
         */
        internal fun capPartsJsonForRow(partsJson: String): String =
            if (partsJson.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_PARTS_JSON_BYTES) {
                buildTruncatedPartsJson(partsJson)
            } else {
                partsJson
            }

        /**
         * [fix/da1019-partsjson-funnel] Companion funnel for the
         * `reasoning_content` byte ceiling — the sibling of
         * [capPartsJsonForRow] over the same budget.
         *
         * Extracted from [appendMessage] so the *other* writer of that column
         * (backup restore, `ConfigBackup.importChatSections`) shares one
         * definition instead of re-deriving the byte comparison. A restored row
         * with a multi-MB reasoning blob is the same CursorWindow crash as an
         * oversized `parts_json`, and nothing on the import path capped either.
         */
        internal fun capReasoningContentForRow(reasoningContent: String?): String? =
            reasoningContent?.let { rc ->
                if (rc.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_PARTS_JSON_BYTES) {
                    buildTruncatedText(rc)
                } else {
                    rc
                }
            }

        /** [F-226] Byte-budgeted truncation of a plain string field (reasoning). */
        internal fun buildTruncatedText(original: String): String {
            val marker = truncationMarker(original)
            val keep = takeByUtf8Bytes(original, MAX_MESSAGE_PARTS_JSON_BYTES - marker.toByteArray(Charsets.UTF_8).size)
            return keep + marker
        }

        internal fun buildTruncatedPartsJson(original: String): String {
            val marker = truncationMarker(original)
            // The prefix becomes visible text: project the whole row before
            // cutting it, while keeping the original length for diagnostics.
            val publicJson = AnthropicReplayPublicProjection.partsJson(original)

            fun wrap(text: String): String =
                org.json.JSONArray()
                    .put(org.json.JSONObject().put("type", "text").put("value", text))
                    .toString()

            // The wrapper is measured rather than estimated: JSON escaping of
            // the kept prefix (`"` → `\"`, `\n` → `\n`, …) can inflate the
            // output beyond the input budget, so start from the wrapper+marker
            // overhead and shrink until the *encoded* payload actually fits.
            val overhead = wrap(marker).toByteArray(Charsets.UTF_8).size
            var budget = MAX_MESSAGE_PARTS_JSON_BYTES - overhead
            var out = wrap(marker)
            var guard = 0
            while (budget > 0 && guard < 16) {
                out = wrap(takeByUtf8Bytes(publicJson, budget) + marker)
                val size = out.toByteArray(Charsets.UTF_8).size
                if (size <= MAX_MESSAGE_PARTS_JSON_BYTES) break
                budget -= (size - MAX_MESSAGE_PARTS_JSON_BYTES)
                guard++
            }
            if (out.toByteArray(Charsets.UTF_8).size > MAX_MESSAGE_PARTS_JSON_BYTES) {
                // Pathological input (every char escapes): fall back to the
                // marker alone, which is always well under the budget.
                out = wrap(marker)
            }
            return out
        }
    }
}

/** T188: shape of a session row surfaced to `minis-sessions-cli list`. */
data class SessionMeta(
    val id: String,
    val title: String?,
    val preview: String?,
    val source: String?,
    val startedAt: Long,    // ms — sessions.created_at
    val lastActive: Long,   // ms — sessions.updated_at
    val messageCount: Int,
)

/** T188: a single matching message returned by `minis-sessions-cli search`. */
data class MessageSearchMatch(
    val sessionId: String,
    val messageId: String,
    val role: String,
    val createdAt: Long,
    val snippet: String,
)

/** T188: a single message in the paginated transcript returned by
 *  `minis-sessions-cli messages`. */
data class MessagePageItem(
    val messageId: String,
    val role: String,
    val createdAt: Long,
    val text: String,
    // [T-android-sessions-cli-full] True when the stored text exceeded the
    // requested cap and [text] is a prefix. Surfaced as "truncated": true.
    val truncated: Boolean = false,
)

/**
 * [dv29-A2] Which constraint did a `messages` INSERT trip?
 *
 * Classified from the SQLite message because that is the only thing Room hands
 * back (`SQLiteConstraintException.message`), and it is the only discriminator
 * available before deciding whether the insert may be replayed.
 */
internal enum class MessageInsertConflict {
    /** `unique(session_id, sort_order)` — two appends raced; replay with a fresh order. */
    SORT_ORDER,

    /** `messages.session_id → chat_sessions.id` (code 787) — the session row is gone. */
    SESSION_ROW_MISSING,

    /** Anything else the message names (another unique index, NOT NULL, …) — never replayable. */
    OTHER,

    /**
     * No usable message (null/blank). Cannot happen with a real SQLite, but a
     * constraint failure whose identity is unknowable is the one case where a
     * single bounded replay is still worth trying — and its second failure is
     * classified rather than thrown raw, so the unknowable case cannot crash.
     */
    UNKNOWN,
}

/**
 * [dv29-A2] Pure classifier for [ChatRepository.appendMessage]'s retry gate.
 *
 * `sort_order` is part of the SORT_ORDER test on purpose: `messages` also has a
 * unique PRIMARY KEY, and "UNIQUE constraint failed: messages.id" must NOT be
 * treated as a sort-order race (the retry would re-send the same colliding id).
 */
internal fun classifyMessageInsertConstraint(message: String?): MessageInsertConflict {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return MessageInsertConflict.UNKNOWN
    if (text.contains("FOREIGN KEY constraint failed", ignoreCase = true)) {
        return MessageInsertConflict.SESSION_ROW_MISSING
    }
    if (text.contains("UNIQUE constraint failed", ignoreCase = true) &&
        text.contains("sort_order", ignoreCase = true)
    ) {
        return MessageInsertConflict.SORT_ORDER
    }
    return MessageInsertConflict.OTHER
}

/**
 * [dv29-A2] A `messages` INSERT that must not be replayed failed.
 *
 * Thrown instead of letting the raw `SQLiteConstraintException` escape: it
 * carries the [conflict] classification, so a caller (RPC entry, recovery
 * sweep, fork) can report `session_not_found` / `insert_rejected` rather than
 * crash, and the probe of "did we retry?" is answerable from the type alone.
 * `appendMessage`'s caller-visible contract is unchanged for the one case the
 * retry exists for (the sort_order race is still retried and still returns a
 * persisted row).
 */
internal class MessageInsertRejectedException(
    val conflict: MessageInsertConflict,
    val sessionId: String,
    cause: Throwable,
) : RuntimeException(
    "messages insert rejected ($conflict) for session=$sessionId",
    cause,
)
