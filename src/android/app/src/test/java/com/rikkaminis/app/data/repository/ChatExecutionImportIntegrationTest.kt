package com.rikkaminis.app.data.repository

import com.rikkaminis.app.backup.ChatExecutionBackup
import com.rikkaminis.app.backup.importChatSections
import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.db.MessageEntity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Traverses the real ConfigBackup import entry, rather than only the JSON codec. */
class ChatExecutionImportIntegrationTest {
    @Test fun `production import merges ledger once and legacy extra history invalidates completeness`() = runBlocking {
        val sessions = mutableMapOf<String, ChatSessionEntity>()
        val messages = mutableMapOf<String, MessageEntity>()
        val dao = object : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
            override suspend fun getSession(id: String) = sessions[id]
            override suspend fun insertSession(session: ChatSessionEntity) { check(sessions.putIfAbsent(session.id, session) == null) }
            override suspend fun getMessage(id: String) = messages[id]
            override suspend fun insertMessage(message: MessageEntity) { check(messages.putIfAbsent(message.id, message) == null) }
        }
        val execution = ChatExecutionRepository(FakeChatExecutionDao())
        val repo = ChatRepository(dao, execution = execution)
        val source = ChatExecutionRepository(FakeChatExecutionDao())
        source.initializeSession("s")
        source.recordDispatch("s", "round", "attempt", "run", "model")
        val ledger = ChatExecutionBackup.export(source, "s", 20)
        val exportedSession = JSONObject().put("id", "s").put("modelId", "model")
            .put("createdAt", 1).put("updatedAt", 1).put(ChatExecutionBackup.KEY, ledger)
        fun message(id: String, order: Int) = JSONObject().put("id", id).put("sessionId", "s")
            .put("role", "user").put("partsJson", "[]").put("createdAt", 1).put("sortOrder", order)
        val skipped = mutableListOf<String>()
        assertEquals(1 to 1, importChatSections(repo, JSONArray().put(exportedSession), JSONArray().put(message("msg", 0)), skipped))
        assertEquals(0 to 0, importChatSections(repo, JSONArray().put(exportedSession), JSONArray().put(message("msg", 0)), skipped))
        assertTrue(skipped.toString(), skipped.isEmpty())
        assertEquals(ModelInteractionStats(1, true), execution.stats("s"))
        val oldSession = JSONObject(exportedSession.toString()).apply { remove(ChatExecutionBackup.KEY) }
        importChatSections(repo, JSONArray().put(oldSession), JSONArray().put(message("legacy-msg", 1)), skipped)
        assertEquals(ModelInteractionStats(1, false, "incomplete_import"), execution.stats("s"))
        assertEquals(2, messages.size)
    }

    @Test fun `production import without ledger and truncated full ledger are explicitly incomplete`() = runBlocking {
        val sessions = mutableMapOf<String, ChatSessionEntity>()
        val dao = object : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
            override suspend fun getSession(id: String) = sessions[id]
            override suspend fun insertSession(session: ChatSessionEntity) { sessions[session.id] = session }
        }
        val execution = ChatExecutionRepository(FakeChatExecutionDao())
        val repo = ChatRepository(dao, execution = execution)
        val completeEmpty = JSONObject().put("version", 1).put("complete", true).put("dispatches", JSONArray())
        val old = JSONObject().put("id", "old").put("modelId", "m")
        val cut = JSONObject().put("id", "cut").put("modelId", "m").put(ChatExecutionBackup.KEY, completeEmpty)
        importChatSections(repo, JSONArray().put(old), null, mutableListOf())
        importChatSections(repo, JSONArray().put(cut), null, mutableListOf(), historyIncomplete = true)
        assertEquals(ModelInteractionStats(0, false, "incomplete_import"), execution.stats("old"))
        assertEquals(ModelInteractionStats(0, false, "incomplete_import"), execution.stats("cut"))
    }

    @Test fun `production import of new message without session header invalidates existing coverage`() = runBlocking {
        val messages = mutableMapOf<String, MessageEntity>()
        var session = ChatSessionEntity("local", null, "m", 1, 1)
        val dao = object : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
            override suspend fun getSession(id: String) = session.takeIf { it.id == id }
            override suspend fun getMessage(id: String) = messages[id]
            override suspend fun insertMessage(message: MessageEntity) { messages[message.id] = message }
            override suspend fun touchSession(id: String, updatedAt: Long) {
                if (id == session.id) session = session.copy(updatedAt = updatedAt)
            }
        }
        val execution = ChatExecutionRepository(FakeChatExecutionDao())
        execution.initializeSession("local")
        execution.recordDispatch("local", "round", "attempt", "run", "m")
        val repo = ChatRepository(dao, execution = execution)
        val message = JSONObject().put("id", "added").put("sessionId", "local")
            .put("role", "assistant").put("partsJson", "[]").put("createdAt", 2).put("sortOrder", 1)
        val skipped = mutableListOf<String>()
        assertEquals(0 to 1, importChatSections(repo, null, JSONArray().put(message), skipped))
        assertTrue(skipped.toString(), skipped.isEmpty())
        assertEquals(2L, session.updatedAt)
        assertEquals(ModelInteractionStats(1, false, "incomplete_import"), execution.stats("local"))
    }

    @Test fun `only successful new rows advance session activity once per merge`() = runBlocking {
        val messages = mutableMapOf<String, MessageEntity>()
        val touches = mutableListOf<Pair<String, Long>>()
        var session = ChatSessionEntity("local", "mine", "m", 1, 4)
        val dao = object : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
            override suspend fun getSession(id: String) = session.takeIf { it.id == id }
            override suspend fun getMessage(id: String) = messages[id]
            override suspend fun insertMessage(message: MessageEntity) {
                check(message.id != "rejected") { "insert failed" }
                check(messages.putIfAbsent(message.id, message) == null)
            }
            override suspend fun touchSession(id: String, updatedAt: Long) {
                touches.add(id to updatedAt)
                session = session.copy(updatedAt = updatedAt)
            }
        }
        val repo = ChatRepository(dao)
        val header = JSONArray().put(JSONObject().put("id", "local").put("updatedAt", 50))
        fun message(id: String, order: Int, time: Long) = JSONObject().put("id", id).put("sessionId", "local")
            .put("role", "user").put("partsJson", "[]").put("createdAt", time).put("sortOrder", order)
        val skipped = mutableListOf<String>()
        val rows = JSONArray().put(message("latest", 2, 9)).put(message("older", 1, 6))
            .put(message("latest", 2, 10)).put(message("rejected", 3, 20))
        assertEquals(0 to 2, importChatSections(repo, header, rows, skipped))
        assertTrue(skipped.single().contains("insert failed"))
        assertEquals(listOf("local" to 9L), touches)

        val backfill = JSONArray().put(message("past", 0, 3)).put(message("latest", 2, 10))
        assertEquals(0 to 1, importChatSections(repo, header, backfill, skipped))
        assertEquals(listOf("local" to 9L), touches)
    }

    @Test fun `production import propagates cancellation before applying execution coverage`() = runBlocking {
        val execution = ChatExecutionRepository(FakeChatExecutionDao())
        execution.initializeSession("s")
        val dao = object : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
            override suspend fun getSession(id: String): ChatSessionEntity? = throw kotlinx.coroutines.CancellationException("stopped")
        }
        val repo = ChatRepository(dao, execution = execution)
        val skipped = mutableListOf<String>()
        var cancelled = false
        try {
            importChatSections(repo, JSONArray().put(JSONObject().put("id", "s")), null, skipped)
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
        assertTrue(skipped.isEmpty())
        assertEquals(ModelInteractionStats(0, true), execution.stats("s"))
    }
}
