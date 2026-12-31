package com.rikkaminis.app.data.repository

import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.MessageEntity
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolRerunTransactionTest {
    private class RewindDao : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
        var inTransaction = false
        val rows = mutableMapOf<String, MessageEntity>()
        var preview: String? = null

        override suspend fun withToolRerunTransaction(block: suspend () -> Boolean): Boolean {
            inTransaction = true
            return try { block() } finally { inTransaction = false }
        }

        override suspend fun sessionIdOf(id: String) = rows[id]?.sessionId

        override suspend fun deleteMessagesAfter(sessionId: String, fromSortOrder: Int) {
            check(inTransaction)
            rows.entries.removeAll { it.value.sessionId == sessionId && it.value.sortOrder >= fromSortOrder }
        }

        override suspend fun updateMessageParts(id: String, partsJson: String, updatedAt: Long) {
            check(inTransaction)
            rows[id] = rows.getValue(id).copy(partsJson = partsJson)
        }

        override suspend fun lastMessageParts(sessionId: String) =
            rows.values.filter { it.sessionId == sessionId }.maxByOrNull { it.sortOrder }?.partsJson

        override suspend fun updateLastMessage(id: String, preview: String?, updatedAt: Long) {
            check(inTransaction)
            this.preview = preview
        }
    }

    private val assistant = MessageEntity("a", "s", "assistant", "[]", 100L, tokenUsage = "{}", sortOrder = 4)
    private val result = MessageEntity("r", "s", "user", "[]", 101L, sortOrder = 9)
    private val later = assistant.copy(id = "later", sortOrder = 10)

    @Test fun assistantAndResultAreRewrittenInOneTransactionBeforeLaterRowsDisappear() = runTest {
        val dao = RewindDao()
        for (row in listOf(assistant, result, later)) dao.rows[row.id] = row
        val before = assistant.copy(partsJson = """[{"type":"text","value":"kept"}]""")
        val outputs = result.copy(partsJson = """[{"type":"toolResult","value":{"toolUseId":"x","output":"old"}}]""")
        assertTrue(ChatRepository(dao).trimToolTurn(before, outputs))
        assertEquals(mapOf("a" to before, "r" to outputs), dao.rows)
        assertEquals("kept", dao.preview)
    }

    @Test fun missingResultOwnerAbortsBeforeDeletion() = runTest {
        val dao = RewindDao()
        dao.rows[assistant.id] = assistant
        dao.rows[later.id] = later
        assertFalse(ChatRepository(dao).trimToolTurn(assistant, result))
        assertEquals(mapOf("a" to assistant, "later" to later), dao.rows)
    }
}
