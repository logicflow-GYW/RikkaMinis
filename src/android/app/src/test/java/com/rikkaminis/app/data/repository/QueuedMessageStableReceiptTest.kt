package com.rikkaminis.app.data.repository

import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.MessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class QueuedMessageStableReceiptTest {
    private val saved = MessageEntity("queued-user:s:input", "s", "user", "[]", 1, sortOrder = 7)
    private fun repository() = ChatRepository(object : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
        override suspend fun getMessage(id: String): MessageEntity? = error("Recovery must use the tolerant page funnel")
        override suspend fun sessionIdOf(id: String) = saved.sessionId.takeIf { saved.id == id }
        override suspend fun messageCountForSession(sessionId: String) = 1
        override suspend fun loadMessagesPage(sessionId: String, offset: Int, limit: Int) = if (offset == 0) listOf(saved) else emptyList()
        override suspend fun nextSortOrder(sessionId: String): Int = error("A recovered receipt must not reorder history")
        override suspend fun insertMessage(message: MessageEntity): Unit = error("A recovered receipt must not insert again")
    })

    @Test fun existingStableUserRowReturnsTheOriginalReceiptWithoutReordering() = runBlocking {
        val receipt = repository().appendMessage("s", "user", "newer payload", stableId = saved.id, reuseExistingStableId = true)
        assertSame(saved, receipt)
        assertEquals(7, receipt.sortOrder)
        assertEquals("[]", receipt.partsJson)
    }

    @Test fun reusedIdentityMustBelongToTheRequestedSessionAndRole() = runBlocking {
        for ((session, role) in listOf("other" to "user", "s" to "assistant")) {
            var rejected = false
            try { repository().appendMessage(session, role, "[]", stableId = saved.id, reuseExistingStableId = true) }
            catch (_: IllegalArgumentException) { rejected = true }
            assertTrue(rejected)
        }
    }

    @Test fun unreadableExistingReceiptFailsWithoutAppendingAgain() = runBlocking {
        val repo = ChatRepository(object : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
            override suspend fun sessionIdOf(id: String) = saved.sessionId
            override suspend fun messageCountForSession(sessionId: String) = 1
            override suspend fun loadMessagesPage(sessionId: String, offset: Int, limit: Int) = emptyList<MessageEntity>()
            override suspend fun nextSortOrder(sessionId: String): Int = error("Must not append after losing a known receipt")
            override suspend fun insertMessage(message: MessageEntity): Unit = error("Must not duplicate unreadable history")
        })
        var rejected = false
        try { repo.appendMessage("s", "user", "[]", stableId = saved.id, reuseExistingStableId = true) }
        catch (failure: IllegalStateException) { rejected = failure.message == "The saved message receipt is no longer readable" }
        assertTrue(rejected)
    }

    @Test fun reusingAnUnspecifiedStableIdentityIsRejected() = runBlocking {
        var rejected = false
        try { repository().appendMessage("s", "user", "[]", reuseExistingStableId = true) }
        catch (_: IllegalArgumentException) { rejected = true }
        assertTrue(rejected)
    }
}
