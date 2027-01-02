package com.rikkaminis.app.data.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.ChatRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Uses a fresh in-memory database, never the installed app's history. */
@RunWith(AndroidJUnit4::class)
class ChatHistoryExportSnapshotInstrumentedTest {
    @Test fun ledgerAndTolerantTailInheritOneGeneratedRoomTransaction() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val room = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val chat = room.chatDao()
            val execution = room.chatExecutionDao()
            chat.insertSession(ChatSessionEntity("s", null, "m", 1, 1))
            execution.putCoverage(SessionExecutionCoverageEntity("s", true, null))
            execution.insertDispatch(ModelDispatchEntity("s", "a1", "r1", "run", "main_chat", "m", 1))
            chat.insertMessage(MessageEntity("u1", "s", "user", "[]", 1, sortOrder = 0))
            chat.insertMessage(MessageEntity("r1", "s", "assistant", "[]", 2, sortOrder = 1))

            val ledgerRead = CompletableDeferred<Unit>()
            val writerAttempted = CompletableDeferred<Unit>()
            val writer = async(Dispatchers.IO) {
                ledgerRead.await()
                writerAttempted.complete(Unit)
                execution.insertDispatch(ModelDispatchEntity("s", "a2", "r2", "run", "main_chat", "m", 3))
                chat.insertMessage(MessageEntity("u2", "s", "user", "[]", 3, sortOrder = 2))
                chat.insertMessage(MessageEntity("r2", "s", "assistant", "[]", 4, sortOrder = 3))
            }
            val observedChat = object : ChatDao by chat {
                override suspend fun messageCountForSession(sessionId: String): Int {
                    // Regression guard: moving only the ledger read into a
                    // transaction leaves count/tail outside this boundary.
                    assertTrue("tail must inherit the same Room transaction", room.inTransaction())
                    return chat.messageCountForSession(sessionId)
                }
            }
            val observedExecution = object : ChatExecutionDao by execution {
                override suspend fun exportSnapshot(sessionId: String, limit: Int): ChatExecutionExportSnapshot {
                    val snapshot = execution.exportSnapshot(sessionId, limit)
                    ledgerRead.complete(Unit)
                    writerAttempted.await()
                    return snapshot
                }
            }
            val repository = ChatRepository(observedChat, execution = ChatExecutionRepository(observedExecution))
            val snapshot = repository.loadHistoryExportSnapshot("s", 200, 21)
            assertEquals(1, snapshot.execution!!.dispatches.size)
            assertTrue(snapshot.execution.coverage!!.complete)
            assertEquals(2, snapshot.totalMessages)
            assertEquals(listOf("r1", "u1"), snapshot.messages.map { it.id })
            writer.await()
            val after = ChatRepository(chat, execution = ChatExecutionRepository(execution))
                .loadHistoryExportSnapshot("s", 200, 21)
            assertEquals(2, after.execution!!.dispatches.size)
            assertEquals(4, after.messages.size)
        } finally {
            room.close()
        }
    }
}
