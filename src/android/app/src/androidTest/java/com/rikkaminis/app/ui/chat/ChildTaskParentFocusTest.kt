package com.rikkaminis.app.ui.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.R
import com.rikkaminis.app.data.db.AppDatabase
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.service.DispatchTasks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChildTaskParentFocusTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun existingManagerFocusesTheParentOnceAndThenKeepsUserScrolling() {
        val prefix = "pill-focus-${System.nanoTime()}"
        val parent = "$prefix-parent"
        val child = "$prefix-child"
        val others = (0 until 12).map { "$prefix-$it" }
        val ids = others + listOf(parent, child)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val repository = ChatRepository(db.chatDao())
        val sessions = mutableStateOf(ids.map {
            ChatSessionEntity(it, title = it, modelId = "test", createdAt = 1, updatedAt = 1)
        })
        try {
            runBlocking(Dispatchers.IO) {
                assertNull(DispatchTasks.begin(context, "$prefix-dispatch", parent, child))
                DispatchTasks.finish(context, "$prefix-dispatch", "Completed")
                for (id in others) {
                    assertNull(DispatchTasks.begin(context, id, null, id))
                    DispatchTasks.finish(context, id, "Completed")
                }
            }
            compose.setContent {
                MaterialTheme {
                    TaskManagerSheet(repository, sessions.value, parent, onDismiss = {}, open = { _, _ -> },
                        initialParentId = parent)
                }
            }
            compose.onNodeWithText(parent).assertIsDisplayed()
            compose.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            compose.onNodeWithText(context.getString(R.string.task_list_notebook)).assertIsDisplayed()
            // Metadata/receipt recomposition must not repeatedly drag the list back to the parent.
            compose.runOnIdle { sessions.value = sessions.value.map { it.copy(updatedAt = 2) } }
            compose.onNodeWithText(context.getString(R.string.task_list_notebook)).assertIsDisplayed()
        } finally {
            runBlocking(Dispatchers.IO) { for (id in ids) DispatchTasks.removeSession(context, id) }
            db.close()
        }
    }
}
