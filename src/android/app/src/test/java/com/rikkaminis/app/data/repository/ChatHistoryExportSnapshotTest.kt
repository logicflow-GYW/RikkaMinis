package com.rikkaminis.app.data.repository

import com.rikkaminis.app.backup.ChatExecutionBackup
import com.rikkaminis.app.data.db.ChatExecutionDao
import com.rikkaminis.app.data.db.ChatExecutionExportSnapshot
import com.rikkaminis.app.data.db.ChatHistoryExportSnapshot
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.db.ModelDispatchEntity
import com.rikkaminis.app.data.db.SessionExecutionCoverageEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** A competing commit is injected exactly between the ledger and message reads.
 * The fake supplies snapshot isolation, not a claim about Room's implementation. */
class ChatHistoryExportSnapshotTest {
    private class History(private val clear: Boolean = false) : InertChatDao() {
        private var rows = messages(1)
        private var events = dispatches(1)
        private var capturedRows: List<MessageEntity>? = null
        private var capturedEvents: List<ModelDispatchEntity>? = null
        private var injected = false
        var transactions = 0
        private val executionDao = object : ChatExecutionDao by FakeChatExecutionDao() {
            override suspend fun exportSnapshot(sessionId: String, limit: Int) =
                ChatExecutionExportSnapshot(
                    (capturedEvents ?: events).take(limit),
                    SessionExecutionCoverageEntity(sessionId, true, null),
                )
        }
        val repository = ChatRepository(this, execution = ChatExecutionRepository(executionDao))

        override suspend fun withHistoryExportTransaction(
            block: suspend () -> ChatHistoryExportSnapshot,
        ): ChatHistoryExportSnapshot {
            transactions++
            capturedRows = rows.toList()
            capturedEvents = events.toList()
            return try { block() } finally {
                capturedRows = null
                capturedEvents = null
            }
        }

        override suspend fun messageCountForSession(sessionId: String): Int {
            // This commit used to land between upfront ledger export and lazy
            // message loading. It is visible only to subsequent snapshots.
            if (!injected) {
                injected = true
                rows = if (clear) emptyList() else messages(2)
                events = if (clear) emptyList() else dispatches(2)
            }
            return (capturedRows ?: rows).size
        }

        override suspend fun messagesLast(sessionId: String, limit: Int) =
            (capturedRows ?: rows).asReversed().take(limit)

        companion object {
            private fun messages(rounds: Int) = (0 until rounds * 2).map {
                MessageEntity("m$it", "s", if (it % 2 == 0) "user" else "assistant", "[]", it.toLong(), sortOrder = it)
            }
            private fun dispatches(rounds: Int) = (0 until rounds).map {
                ModelDispatchEntity("s", "attempt$it", "round$it", "run", "main_chat", "m", it.toLong())
            }
        }
    }

    @Test fun `append between legacy reads mixes old complete ledger with new messages`() = runBlocking {
        val history = History()
        val ledger = ChatExecutionBackup.export(history.repository.execution!!, "s", 20)
        history.messageCountForSession("s")
        val tail = history.repository.loadMessagesTailTolerant("s", 200)
        assertEquals(1, ledger.getJSONArray("dispatches").length())
        assertTrue(ledger.getBoolean("complete"))
        assertEquals(4, tail.messages.size)
        assertEquals(0, history.transactions)
    }

    @Test fun `paired snapshot never labels new messages with the old complete ledger`() = runBlocking {
        val history = History()
        val before = history.repository.loadHistoryExportSnapshot("s", 200, 21)
        val beforeLedger = ChatExecutionBackup.encode(before.execution!!, 20)
        assertEquals(1, beforeLedger.getJSONArray("dispatches").length())
        assertTrue(beforeLedger.getBoolean("complete"))
        assertEquals(2, before.totalMessages)
        assertEquals(listOf("m1", "m0"), before.messages.map { it.id })
        val after = history.repository.loadHistoryExportSnapshot("s", 200, 21)
        assertEquals(2, after.execution!!.dispatches.size)
        assertEquals(4, after.messages.size)
        assertEquals(2, history.transactions)
    }

    @Test fun `clear during export keeps the old paired snapshot and next export sees the clear`() = runBlocking {
        val history = History(clear = true)
        val before = history.repository.loadHistoryExportSnapshot("s", 200, 21)
        assertEquals(1, before.execution!!.dispatches.size)
        assertEquals(2, before.messages.size)
        val after = history.repository.loadHistoryExportSnapshot("s", 200, 21)
        assertTrue(after.execution!!.dispatches.isEmpty())
        assertTrue(after.messages.isEmpty())
        assertEquals(0, after.totalMessages)
    }

    @Test fun `tail and ledger limits remain bounded with sentinel for incomplete coverage`() = runBlocking {
        val history = History()
        history.messageCountForSession("s") // Commit the second round before taking the snapshot.
        val snapshot = history.repository.loadHistoryExportSnapshot("s", 1, 2)
        val ledger = ChatExecutionBackup.encode(snapshot.execution!!, 1)
        assertEquals(4, snapshot.totalMessages)
        assertEquals(listOf("m3"), snapshot.messages.map { it.id })
        assertEquals(1, ledger.getJSONArray("dispatches").length())
        assertFalse(ledger.getBoolean("complete"))
        assertTrue(ledger.getBoolean("eventLimitReached"))
    }
}
