package com.rikkaminis.app.webapp

import com.rikkaminis.app.data.db.WebAppShortcutDao
import com.rikkaminis.app.data.db.WebAppShortcutEntity
import com.rikkaminis.app.data.repository.WebAppShortcutRepository
import com.rikkaminis.app.ui.chat.ChatViewModelStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

/** Actual repository + suspended DAO, not a reimplementation of its admission. */
class SessionHistoryShortcutRaceTest {
    private class Dao : WebAppShortcutDao {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        override suspend fun insert(entity: WebAppShortcutEntity) { entered.complete(Unit); release.await() }
        override suspend fun update(entity: WebAppShortcutEntity) { entered.complete(Unit); release.await() }
        override suspend fun delete(entity: WebAppShortcutEntity) {}
        override suspend fun deleteById(id: String) {}
        override suspend fun getById(id: String): WebAppShortcutEntity? = null
        override suspend fun getAll(): List<WebAppShortcutEntity> = emptyList()
        override suspend fun renameScopeContext(fromSessionId: String, toSessionId: String) {}
        override suspend fun renameSourceSessionId(fromSessionId: String, toSessionId: String) {}
    }

    @Test fun insertAndUpdateBlockDeletionUntilTheirDaoWriteEnds() = runBlocking {
        for (update in listOf(false, true)) {
            val sid = UUID.randomUUID().toString()
            val dao = Dao()
            val repo = WebAppShortcutRepository(dao)
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                if (update) repo.update(WebAppShortcutEntity(UUID.randomUUID().toString(), "index.html",
                    "session_attachment", sid, "synthetic", "html", null, 1, sid))
                else repo.create("index.html", "session_attachment", sid, "synthetic", "html", null, sid)
            }
            dao.entered.await()
            val deletion = ChatViewModelStore.historyGate.acquire(sid)
            deletion?.close()
            job.cancelAndJoin()
            assertNull("suspended shortcut write must own a use lease", deletion)
            val after = ChatViewModelStore.historyGate.acquire(sid)
            assertNotNull("cancellation must release that use lease", after)
            after?.close()
        }
    }
}
