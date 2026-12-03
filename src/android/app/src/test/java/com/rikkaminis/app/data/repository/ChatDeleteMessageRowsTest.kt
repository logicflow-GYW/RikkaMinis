package com.rikkaminis.app.data.repository

import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.db.chunkedIds
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-android-delete-user-message] `ChatRepository.deleteMessageRows` — the
 * write half of the user bubble's long-press Delete.
 *
 * Behavioural test over a delegating fake DAO: the repository's own logic runs,
 * only SQLite is replaced. The cases are chosen so a wrong implementation
 * fails: dropping the preview refresh leaves the deleted turn's text in the
 * drawer, and refreshing it unconditionally would blank a preview that still
 * describes a live row.
 */
class ChatDeleteMessageRowsTest {

    private class DeleteDao : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
        val rows = LinkedHashMap<String, MessageEntity>()
        val deletedBatches = mutableListOf<List<String>>()
        val lastMessageWrites = mutableListOf<Pair<String, String?>>()

        fun add(id: String, sessionId: String, role: String, sortOrder: Int, text: String) {
            rows[id] = MessageEntity(
                id = id,
                sessionId = sessionId,
                role = role,
                partsJson = """[{"type":"text","value":"$text"}]""",
                createdAt = sortOrder.toLong(),
                sortOrder = sortOrder,
            )
        }

        override suspend fun sessionIdOf(id: String): String? = rows[id]?.sessionId

        override suspend fun deleteMessagesByIds(ids: List<String>) {
            deletedBatches.add(ids)
            ids.forEach { rows.remove(it) }
        }

        override suspend fun deleteMessagesByIdsChunked(ids: List<String>) {
            chunkedIds(ids).forEach { deleteMessagesByIds(it) }
        }

        override suspend fun lastMessageParts(sessionId: String): String? =
            rows.values.filter { it.sessionId == sessionId }.maxByOrNull { it.sortOrder }?.partsJson

        override suspend fun updateLastMessage(id: String, preview: String?, updatedAt: Long) {
            lastMessageWrites.add(id to preview)
        }
    }

    @Test
    fun `non-previewable surviving tail does not erase the good drawer preview`() = runTest {
        val dao = DeleteDao().apply {
            add("u0", "s1", "user", 0, "older turn")
            add("a0", "s1", "assistant", 1, "older answer")
            rows["tail"] = MessageEntity(
                id = "tail", sessionId = "s1", role = "user",
                partsJson = """[{"type":"toolResult","value":{"content":"x"}}]""",
                createdAt = 2, sortOrder = 2,
            )
        }
        val repo = ChatRepository(dao)

        repo.deleteMessageRows(listOf("u0", "a0"))

        assertEquals(setOf("tail"), dao.rows.keys)
        assertTrue("do not erase the old preview for a live non-previewable tail", dao.lastMessageWrites.isEmpty())
    }

    @Test
    fun `large turn ids use bounded SQL delete chunks`() = runTest {
        val dao = DeleteDao()
        repeat(1001) { i -> dao.add("id$i", "s1", if (i % 2 == 0) "user" else "assistant", i, "x") }
        val repo = ChatRepository(dao)

        repo.deleteMessageRows(dao.rows.keys.toList())

        assertEquals(listOf(900, 101), dao.deletedBatches.map { it.size })
        assertTrue(dao.rows.isEmpty())
        assertEquals("s1" to null, dao.lastMessageWrites.single())
    }

    @Test
    fun `the rows are deleted by id and the preview follows the new tail`() = runTest {
        val dao = DeleteDao().apply {
            add("u0", "s1", "user", 0, "first ask")
            add("a0", "s1", "assistant", 1, "first answer")
            add("u1", "s1", "user", 2, "second ask")
            add("a1", "s1", "assistant", 3, "second answer")
        }
        val repo = ChatRepository(dao)

        val sid = repo.deleteMessageRows(listOf("u1", "a1"))

        assertEquals("s1", sid)
        assertEquals(listOf(listOf("u1", "a1")), dao.deletedBatches)
        assertEquals(setOf("u0", "a0"), dao.rows.keys)
        // The drawer must now describe the surviving tail, not the deleted turn.
        assertEquals("s1" to "first answer", dao.lastMessageWrites.single())
    }

    @Test
    fun `deleting the whole transcript blanks the preview instead of keeping the dead text`() = runTest {
        val dao = DeleteDao().apply {
            add("u0", "s1", "user", 0, "only ask")
            add("a0", "s1", "assistant", 1, "only answer")
        }
        val repo = ChatRepository(dao)

        repo.deleteMessageRows(listOf("u0", "a0"))

        assertTrue(dao.rows.isEmpty())
        // null, not "only answer": the session is empty now.
        assertEquals("s1" to null, dao.lastMessageWrites.single())
    }

    @Test
    fun `an unknown id deletes nothing and writes no preview`() = runTest {
        val dao = DeleteDao().apply { add("u0", "s1", "user", 0, "ask") }
        val repo = ChatRepository(dao)

        assertNull(repo.deleteMessageRows(listOf("ghost")))
        assertTrue(dao.deletedBatches.isEmpty())
        assertTrue(dao.lastMessageWrites.isEmpty())
    }

    @Test
    fun `an empty id list is a no-op`() = runTest {
        val dao = DeleteDao()
        val repo = ChatRepository(dao)

        assertNull(repo.deleteMessageRows(emptyList()))
        assertTrue(dao.deletedBatches.isEmpty())
        assertTrue(dao.lastMessageWrites.isEmpty())
    }
}
