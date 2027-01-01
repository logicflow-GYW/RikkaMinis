package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.repository.ChatRepositoryCreateSessionTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextTranscriptFingerprintTest {
    private val user = MessageEntity("row-甲", "s", "user", "[\"问🙂\"]", 100, sortOrder = 5)
    private val answer = MessageEntity("row-乙", "s", "assistant", "[\"answer\"]", 101,
        sortOrder = 423, reasoningContent = "推理")

    @Test fun versionOneUsesUtf8ByteLengthsAndTranscriptOrderAcrossSystemOnlyPages() = runBlocking {
        val notices = List(205) { user.copy(id = "notice-$it", role = "system", sortOrder = 6 + it) }
        val rows = listOf(user) + notices + answer
        val dao = SnapshotDao(rows)
        // Fixed v1 result, not derived by either production path under test.
        val expected = "2b5fe9b6807ec9cf2bcdc4914297551ddcebb0d1061ed97933903e6658c7344a"
        assertEquals(expected, ChatRepository(dao).contextTranscriptFingerprint("s"))
        assertEquals(expected, contextTranscriptFingerprint(rows))
        assertEquals(expected, contextTranscriptFingerprint(listOf(user.copy(reasoningContent = ""), answer)))
        assertNotEquals(expected, contextTranscriptFingerprint(rows.reversed()))
        assertNotEquals(expected, contextTranscriptFingerprint(listOf(user, answer.copy(reasoningContent = null))))
        assertEquals(1, dao.transactions)
        assertTrue(dao.pages.size > 1)
        assertEquals(rows.indices.toList(), dao.pages.flatMap { it.toList() })
    }

    @Test fun emptyTranscriptNeedsNoPageAndShortReadsCannotPublishAPrefix() = runBlocking {
        val empty = SnapshotDao(emptyList())
        assertEquals(contextTranscriptFingerprint(emptyList()), ChatRepository(empty).contextTranscriptFingerprint("s"))
        assertTrue(empty.pages.isEmpty())
        val short = SnapshotDao(listOf(user), count = 2)
        val result = runCatching { ChatRepository(short).contextTranscriptFingerprint("s") }
        assertTrue(result.exceptionOrNull() is IllegalStateException)
    }

    private class SnapshotDao(
        private val rows: List<MessageEntity>,
        private val count: Int = rows.size,
    ) : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
        var transactions = 0
        private var inSnapshot = false
        val pages = mutableListOf<IntRange>()

        override suspend fun withTranscriptSnapshot(block: suspend () -> String): String {
            transactions++
            inSnapshot = true
            return try { block() } finally { inSnapshot = false }
        }

        override suspend fun messageCountForSession(sessionId: String): Int {
            check(inSnapshot && sessionId == "s")
            return count
        }

        override suspend fun loadMessagesPage(sessionId: String, offset: Int, limit: Int): List<MessageEntity> {
            check(inSnapshot && sessionId == "s")
            pages += offset until offset + limit
            return rows.drop(offset).take(limit)
        }
    }
}
