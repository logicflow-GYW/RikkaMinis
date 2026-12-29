package com.rikkaminis.app.data.db

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DrawerMembershipInstrumentedTest {
    @Test fun previewDoesNotRequeryButLastDeleteAndCascadeDo() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.chatDao()
            val sid = "drawer-test"
            dao.insertSession(ChatSessionEntity(sid, modelId = "test", createdAt = 1, updatedAt = 1))
            // Observe directly, before the repository drops equal emissions.
            val results = Channel<List<String>>(Channel.UNLIMITED)
            val observer = launch {
                dao.sessionIdsWithMessages(SimpleSQLiteQuery(SESSION_IDS_WITH_MESSAGES_SQL))
                    .collect { results.send(it) }
            }
            try {
                suspend fun next() = withTimeout(5_000L) { results.receive() }
                val row = MessageEntity("m", sid, "user", "[]", 2, sortOrder = 0)
                assertEquals(emptyList<String>(), next())
                dao.insertMessage(row)
                assertEquals(listOf(sid), next())
                dao.updateLastMessage(sid, "changed", 3)
                assertNull(withTimeoutOrNull(500L) { results.receive() })
                dao.deleteMessages(sid)
                assertEquals(emptyList<String>(), next())
                dao.insertMessage(row)
                assertEquals(listOf(sid), next())
                dao.deleteSession(sid)
                assertEquals(emptyList<String>(), next())
            } finally {
                observer.cancelAndJoin()
            }
        } finally {
            db.close()
        }
    }
}
