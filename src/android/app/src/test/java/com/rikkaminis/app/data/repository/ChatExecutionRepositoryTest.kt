package com.rikkaminis.app.data.repository

import com.rikkaminis.app.data.db.ChatExecutionDao
import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.db.DurableQueuedInputEntity
import com.rikkaminis.app.data.db.ModelDispatchEntity
import com.rikkaminis.app.data.db.SessionExecutionCoverageEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChatExecutionRepositoryTest {
    @Test fun `new zero legacy unknown then recorded count retain distinct rounds and attempts`() = runBlocking {
        val dao = FakeChatExecutionDao()
        val repo = ChatExecutionRepository(dao)
        repo.initializeSession("fresh")
        assertEquals(ModelInteractionStats(0, true), repo.stats("fresh"))
        dao.putCoverage(SessionExecutionCoverageEntity("old", false, "legacy_history"))
        assertEquals(ModelInteractionStats(0, false, "legacy_history"), repo.stats("old"))
        repo.recordDispatch("old", "round-1", "attempt-1", "run-1", "m")
        repo.recordDispatch("old", "round-1", "attempt-1", "run-1", "m") // duplicated event
        repo.recordDispatch("old", "round-1", "attempt-2", "run-1", "fallback") // internal retry
        repo.recordDispatch("old", "round-2", "attempt-3", "run-1", "m") // after tools/continuation
        repo.recordDispatch("old", "summary", "attempt-4", "run-1", "m", purpose = "compact")
        assertEquals(ModelInteractionStats(2, false, "legacy_history"), repo.stats("old"))
        assertEquals(4, dao.events.size)
        assertTrue(dao.events.values.all { it.deliveryState == "unknown" })
        // The same round/attempt identity in a different session cannot collide.
        repo.recordDispatch("fresh", "round-1", "attempt-1", "run-1", "m")
        assertEquals(1L, repo.stats("fresh").recordedRounds)
    }

    @Test fun `clearing an unsent draft creates no coverage`() = runBlocking {
        val dao = FakeChatExecutionDao()
        ChatExecutionRepository(dao).clearConversationContents("__new__draft")
        assertNull(dao.coverage("__new__draft"))
    }

    @Test fun `queued payload chunks use SQLite code points and preserve FIFO`() = runBlocking {
        val dao = FakeChatExecutionDao()
        val repo = ChatExecutionRepository(dao)
        val small = DurableQueuedInputEntity("s", "small", "{}", 2)
        repo.saveQueued(small)
        assertEquals(listOf(small), repo.queued("s"))
        assertEquals(0, dao.additionalQueueReads)
        val large = DurableQueuedInputEntity("s", "large", "文🌿".repeat(120_000), 1)
        repo.saveQueued(large)
        repo.saveQueued(large.copy(sessionId = "other", payloadJson = "unrelated"))
        assertEquals(listOf(large, small), repo.queued("s"))
        assertTrue(dao.additionalQueueReads > 0)
    }

    @Test fun `whole clear resets ledger pause and durable FIFO but internal token ledger is outside repository`() = runBlocking {
        val repo = ChatExecutionRepository(FakeChatExecutionDao())
        repo.recordDispatch("s", "r", "a", "run", "m")
        repo.savePause(ContextPauseEntity("s", "context", "run", "next", "anchor", "conditions", "m", 10, 8, 2))
        repo.saveQueued(DurableQueuedInputEntity("s", "q2", "second", 2))
        repo.saveQueued(DurableQueuedInputEntity("s", "q1", "first", 1))
        assertEquals(listOf("q1", "q2"), repo.queued("s").map { it.id })
        assertEquals(setOf("s"), repo.pausedSessionIds())
        repo.resetSession("s")
        assertNull(repo.pause("s"))
        assertTrue(repo.queued("s").isEmpty())
        assertEquals(ModelInteractionStats(0, true), repo.stats("s"))
    }

    @Test fun `stale run and stale round cannot clear a replacement pause`() = runBlocking {
        val repo = ChatExecutionRepository(FakeChatExecutionDao())
        val pause = ContextPauseEntity("s", "context", "new-run", "new-round", "anchor", "conditions", "m", 10, 8, 2)
        repo.savePause(pause)
        assertFalse(repo.clearPauseIfOwned("s", "old-run", "new-round"))
        assertFalse(repo.clearPauseIfOwned("s", "new-run", "old-round"))
        assertFalse(repo.clearPauseIfOwned("other-session", "new-run", "new-round"))
        assertEquals(pause, repo.pause("s"))
        assertTrue(repo.clearPauseIfOwned("s", "new-run", "new-round"))
        assertNull(repo.pause("s"))
        assertFalse(repo.clearPauseIfOwned("s", "new-run", "new-round"))
    }

    @Test fun `import is idempotent and missing older records never promote legacy coverage`() = runBlocking {
        val repo = ChatExecutionRepository(FakeChatExecutionDao())
        val event = ModelDispatchEntity("source", "attempt", "round", "run", "main_chat", "m", 1)
        repeat(2) { repo.importDispatches("mapped", listOf(event), true, null, isNewSession = it == 0) }
        assertEquals(ModelInteractionStats(1, true), repo.stats("mapped"))
        // Importing an old partial snapshot again adds no content and must not erase local coverage.
        repo.importDispatches("mapped", emptyList(), false, "incomplete_import", false)
        assertEquals(ModelInteractionStats(1, true), repo.stats("mapped"))
        // Bringing unrecorded history into a complete local conversation invalidates completeness.
        repo.importDispatches("mapped", emptyList(), false, "incomplete_import", false, addsHistory = true)
        assertEquals(ModelInteractionStats(1, false, "incomplete_import"), repo.stats("mapped"))
        repo.importDispatches("mapped", listOf(event), true, null, false)
        assertFalse(repo.stats("mapped").complete)
        repo.importDispatches("empty-import", emptyList(), false, null, true)
        assertEquals(ModelInteractionStats(0, false, "incomplete_import"), repo.stats("empty-import"))
    }

    @Test fun `conflicting imported attempt preserves local event and marks coverage incomplete`() = runBlocking {
        val dao = FakeChatExecutionDao()
        val repo = ChatExecutionRepository(dao)
        repo.initializeSession("s")
        repo.recordDispatch("s", "local-round", "attempt", "run", "m", dispatchedAt = 1)
        val conflicting = ModelDispatchEntity("source", "attempt", "other-round", "other-run", "main_chat", "m", 2)
        repo.importDispatches("s", listOf(conflicting), true, null, false, addsHistory = true)
        assertEquals("local-round", dao.events["s" to "attempt"]?.logicalRoundId)
        assertEquals(ModelInteractionStats(1, false, "incomplete_import"), repo.stats("s"))
        repo.importDispatches("s", listOf(conflicting), true, null, false)
        assertEquals(ModelInteractionStats(1, false, "incomplete_import"), repo.stats("s"))
    }

    @Test fun `partial import with newly observed dispatches invalidates complete local coverage`() = runBlocking {
        val repo = ChatExecutionRepository(FakeChatExecutionDao())
        repo.initializeSession("s")
        repo.recordDispatch("s", "local-round", "local-attempt", "run", "m")
        val newEvent = ModelDispatchEntity("source", "new-attempt", "new-round", "run", "main_chat", "m", 2)
        repo.importDispatches("s", listOf(newEvent), false, "incomplete_export", false)
        assertEquals(ModelInteractionStats(2, false, "incomplete_export"), repo.stats("s"))
        // A repeat of this partial snapshot adds neither rounds nor warnings.
        repo.importDispatches("s", listOf(newEvent), false, "incomplete_export", false)
        assertEquals(ModelInteractionStats(2, false, "incomplete_export"), repo.stats("s"))
    }
}

/** Explicit DAO substitute: unique keys, counts and updates; no SQLite/migration claims. */
internal class FakeChatExecutionDao : ChatExecutionDao {
    val events = linkedMapOf<Pair<String, String>, ModelDispatchEntity>()
    private val coverageRows = linkedMapOf<String, SessionExecutionCoverageEntity>()
    private val pauses = linkedMapOf<String, ContextPauseEntity>()
    private val inputs = linkedMapOf<Pair<String, String>, DurableQueuedInputEntity>()
    private val revision = MutableStateFlow(0)
    private fun changed() { revision.value += 1 }
    // Explicit platform-free leaf: executes the callback, without claiming SQL rollback.
    override suspend fun withImportTransaction(block: suspend () -> Pair<Int, Int>): Pair<Int, Int> = block()
    override suspend fun insertDispatch(event: ModelDispatchEntity): Long {
        val key = event.sessionId to event.attemptId
        if (events.containsKey(key)) return -1
        events[key] = event
        changed()
        return events.size.toLong()
    }
    override suspend fun dispatch(sessionId: String, attemptId: String) = events[sessionId to attemptId]
    private fun count(sessionId: String) = events.values.filter { it.sessionId == sessionId && it.purpose == "main_chat" }.map { it.logicalRoundId }.distinct().size.toLong()
    override suspend fun roundCount(sessionId: String) = count(sessionId)
    val tokenRows = MutableStateFlow<Map<String, List<String>>>(emptyMap())
    override fun observeTokenUsages(sessionId: String) = tokenRows.map { it[sessionId].orEmpty() }
    override fun observeRoundCount(sessionId: String): Flow<Long> = revision.map { count(sessionId) }
    override suspend fun dispatches(sessionId: String, limit: Int) = events.values.filter { it.sessionId == sessionId }.sortedByDescending { it.dispatchedAt }.take(limit)
    override suspend fun coverage(sessionId: String) = coverageRows[sessionId]
    override fun observeCoverage(sessionId: String): Flow<SessionExecutionCoverageEntity?> = revision.map { coverageRows[sessionId] }
    override suspend fun putCoverage(coverage: SessionExecutionCoverageEntity) { coverageRows[coverage.sessionId] = coverage; changed() }
    override suspend fun putPause(pause: ContextPauseEntity) { pauses[pause.sessionId] = pause; changed() }
    override suspend fun pause(sessionId: String) = pauses[sessionId]
    override fun observePause(sessionId: String): Flow<ContextPauseEntity?> = revision.map { pauses[sessionId] }
    override fun observeTaskPauses() = revision.map {
        pauses.values.sortedByDescending { it.createdAt }.map {
            com.rikkaminis.app.data.db.TaskPause(it.sessionId, it.runId, it.reason, it.createdAt)
        }
    }
    override suspend fun pausedSessionIds() = pauses.keys.toList()
    override suspend fun clearPause(sessionId: String) { pauses.remove(sessionId); changed() }
    override suspend fun clearPauseIfOwned(sessionId: String, runId: String, logicalRoundId: String): Int {
        val pause = pauses[sessionId] ?: return 0
        if (pause.runId != runId || pause.logicalRoundId != logicalRoundId) return 0
        pauses.remove(sessionId)
        changed()
        return 1
    }
    override suspend fun deleteDispatches(sessionId: String) { events.entries.removeAll { it.key.first == sessionId }; changed() }
    override suspend fun putQueued(input: DurableQueuedInputEntity) { inputs[input.sessionId to input.id] = input; changed() }
    var additionalQueueReads = 0
    private fun String.sqliteSubstring(start: Int, size: Int): String {
        val total = codePointCount(0, length)
        return substring(offsetByCodePoints(0, start - 1), offsetByCodePoints(0, minOf(total, start - 1 + size)))
    }
    override suspend fun queuedPrefixes(sessionId: String, size: Int) = inputs.values
        .filter { it.sessionId == sessionId }
        .sortedWith(compareBy({ it.createdAt }, { it.id }))
        .map { it.copy(payloadJson = it.payloadJson.sqliteSubstring(1, size)) }
    override suspend fun queuedPayloadChunk(sessionId: String, id: String, start: Int, size: Int): String {
        additionalQueueReads++
        return inputs.getValue(sessionId to id).payloadJson.sqliteSubstring(start, size)
    }
    override suspend fun deleteQueued(sessionId: String, ids: List<String>) { ids.forEach { inputs.remove(sessionId to it) }; changed() }
    // Fixtures represent persisted sessions through their execution rows.
    override suspend fun sessionExists(sessionId: String) =
        sessionId in coverageRows || sessionId in pauses ||
            events.keys.any { it.first == sessionId } || inputs.keys.any { it.first == sessionId }
    override suspend fun deleteSessionMessages(sessionId: String) {}
    override suspend fun deleteSessionMarkers(sessionId: String) {}
    override suspend fun clearQueued(sessionId: String) { inputs.entries.removeAll { it.key.first == sessionId }; changed() }
}
