package com.rikkaminis.app.ui.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.R
import com.rikkaminis.app.data.db.AppDatabase
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.service.SessionConcurrencyManager
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TaskManagerConcurrencyTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()

    @After fun closeDatabase() = db.close()

    @Test fun emptyFilteredListStillAnnouncesTheOccupiedSlot() {
        val sessionId = "outside-list-${System.nanoTime()}"
        val manager = SessionConcurrencyManager
        val repository = ChatRepository(db.chatDao())
        val runId = runBlocking { withTimeout(5_000) { manager.acquireSlot(sessionId) } }
        try {
            val snapshot = manager.occupancy()
            val counts = context.getString(
                R.string.settings_max_concurrent_subtitle,
                manager.effectiveMax, snapshot.active, snapshot.waiting,
            )
            compose.setContent {
                MaterialTheme {
                    TaskManagerSheet(repository, emptyList(), sessionId, onDismiss = {}, open = { _, _ -> })
                }
            }
            val summary = compose.onNodeWithContentDescription(context.getString(R.string.message_search_all_chats))
            summary.assertIsDisplayed().assert(hasStateDescription(counts))
            compose.onNodeWithText(context.getString(R.string.task_list_queued))
                .performScrollTo().performClick().assertIsSelected()
            summary.assertIsDisplayed().assert(hasStateDescription(counts))
        } finally {
            manager.releaseSlot(sessionId, runId)
        }
    }
}
