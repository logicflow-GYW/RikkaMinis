package com.rikkaminis.app.ui.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChildTaskParentFocusTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun pillOpensTheRealManagerAndFocusesTheParentBeyondOtherTaskGroups() {
        val prefix = "pill-entry-focus-${System.nanoTime()}"
        val parent = "$prefix-parent"
        val child = "$prefix-child"
        val otherParents = (0 until 2).map { "$prefix-other-parent-$it" }
        val otherLiveChildren = (0 until 2).map { "$prefix-other-live-$it" }
        val history = (0 until 16).map { "$prefix-history-$it" }
        val ids = listOf(parent, child) + otherParents + otherLiveChildren + history
        val sessions = ids.map {
            ChatSessionEntity(it, title = it, modelId = "test", createdAt = 1, updatedAt = 1)
        }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val repository = ChatRepository(db.chatDao())
        val admissions = ChildTaskAdmissionFixture()
        val showEntry = mutableStateOf(true)
        var mounted = false
        try {
            runBlocking(Dispatchers.IO) {
                for (session in sessions) db.chatDao().insertSession(session)
                // Newer live groups precede the target; one also has many historical children.
                // Three outstanding receipts fit even the minimum queue cap plus one slot.
                for (id in history) {
                    assertNull(admissions.begin(context, id, otherParents.first(), id))
                    DispatchTasks.finish(context, id, "Completed")
                }
                assertNull(admissions.begin(context, "$prefix-target", parent, child))
                for (index in otherParents.indices) {
                    assertNull(admissions.begin(context, "$prefix-other-$index",
                        otherParents[index], otherLiveChildren[index]))
                }
            }
            val receipts = DispatchTasks.tasks.value.filter { it.sessionId in ids }
            val groups = taskGroups(ids.toSet(), receipts, emptySet(), emptyList(), emptyList(), TaskFilter.All)
            assertEquals(otherParents.reversed() + parent, groups.keys.toList())
            assertTrue("The parent must need real list scrolling", taskGroupIndex(groups, parent, emptySet())!! > 16)
            compose.setContent {
                MaterialTheme {
                    if (showEntry.value) ChildTaskEntry(repository, parent, open = { _, _ -> })
                }
            }
            mounted = true
            compose.onNodeWithText(context.getString(R.string.task_list_title)).assertDoesNotExist()
            compose.onNodeWithContentDescription(context.getString(R.string.child_task_open))
                .assertIsDisplayed().performClick()
            // The production entry must obtain session metadata from Room and mount
            // TaskManagerSheet itself; no fake manager or manually supplied focus is used.
            compose.waitUntil(timeoutMillis = 5_000) {
                compose.onAllNodesWithText(parent).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(context.getString(R.string.task_list_title)).assertIsDisplayed()
            compose.onNodeWithText(parent).assertIsDisplayed()
            compose.onNodeWithText(child).assertIsDisplayed()
            assertEquals(receipts, DispatchTasks.tasks.value.filter { it.sessionId in ids })
        } finally {
            if (mounted) {
                compose.runOnIdle { showEntry.value = false }
                compose.waitForIdle()
            }
            runBlocking(Dispatchers.IO) {
                admissions.close()
                for (id in ids) DispatchTasks.removeSession(context, id)
            }
            db.close()
        }
    }

    @Test fun existingManagerFocusesTheParentOnceAndThenKeepsUserScrolling() {
        val prefix = "pill-focus-${System.nanoTime()}"
        val parent = "$prefix-parent"
        val child = "$prefix-child"
        val others = (0 until 12).map { "$prefix-$it" }
        val ids = others + listOf(parent, child)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val repository = ChatRepository(db.chatDao())
        val admissions = ChildTaskAdmissionFixture()
        val sessions = mutableStateOf(ids.map {
            ChatSessionEntity(it, title = it, modelId = "test", createdAt = 1, updatedAt = 1)
        })
        try {
            runBlocking(Dispatchers.IO) {
                assertNull(admissions.begin(context, "$prefix-dispatch", parent, child))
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
            runBlocking(Dispatchers.IO) {
                admissions.close()
                for (id in ids) DispatchTasks.removeSession(context, id)
            }
            db.close()
        }
    }
}
