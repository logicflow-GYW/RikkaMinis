package com.rikkaminis.app.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.rikkaminis.app.data.db.AppDatabase
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.db.CompactMarkerEntity
import com.rikkaminis.app.data.db.MessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Isolated in-memory Room only; never opens the user's minis.db or owned files. */
@RunWith(AndroidJUnit4::class)
class SessionHistoryRoomInstrumentedTest {
    private val sid = "11111111-1111-4111-8111-111111111111"
    @Test fun pragmasRealMetadataAndSingleTargetTransaction() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val sql = db.openHelper.writableDatabase
            sql.query("PRAGMA foreign_keys").use { assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0)) }
            for (table in listOf("messages", "compact_markers")) {
                var cascade = false
                sql.query("PRAGMA foreign_key_list($table)").use { cursor ->
                    while (cursor.moveToNext()) if (cursor.getString(cursor.getColumnIndexOrThrow("table")) == "sessions") {
                        assertEquals("CASCADE", cursor.getString(cursor.getColumnIndexOrThrow("on_delete")))
                        cascade = true
                    }
                }
                assertTrue(cascade)
            }
            val dao = db.chatDao()
            dao.insertSession(ChatSessionEntity(sid, modelId = "synthetic", createdAt = 1, updatedAt = 2))
            val metadata = dao.historyMetadata(com.rikkaminis.app.data.db.SessionHistorySql.query(sid)).single().metadata()
            assertEquals(sid, metadata.id); assertEquals(0, metadata.messageCount)
            assertNull(dao.deleteColdHistory(sid, 1_800_000_000_000L))
            assertNull(dao.getSession(sid))
            // Real SQL trigger aborts the parent delete AFTER child deletes.
            // Room must roll them back in the same transaction.
            dao.insertSession(ChatSessionEntity(sid, modelId = "synthetic", createdAt = 1, updatedAt = 2))
            dao.insertMessage(MessageEntity("synthetic-row", sid, "user", "[]", 1, sortOrder = 0))
            sql.execSQL("CREATE TRIGGER deny_history_delete BEFORE DELETE ON sessions BEGIN SELECT RAISE(ABORT, 'synthetic fault'); END")
            try { dao.deleteColdHistory(sid, 1_800_000_000_000L); fail("must rollback") } catch (_: Exception) { }
            assertNotNull(dao.getSession(sid)); assertEquals(1, dao.historyMetadata(com.rikkaminis.app.data.db.SessionHistorySql.query(sid)).single().messageCount)
        } finally { db.close() }
    }
}
