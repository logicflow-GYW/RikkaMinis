package com.rikkaminis.app.ui.chat

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.R
import com.rikkaminis.app.config.ChatMenuPrefs
import com.rikkaminis.app.ui.settings.ChatMenuSettingsScreen
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HistoryDrawerHeaderTest {
    @get:Rule val compose = createComposeRule()
    private val target = InstrumentationRegistry.getInstrumentation().targetContext
    private val store = "drawer-controls-test-${System.nanoTime()}"
    private val isolated = object : ContextWrapper(target) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            super.getSharedPreferences(if (name == ChatMenuPrefs.PREFS) store else name, mode)
    }

    @After fun cleanup() {
        target.deleteSharedPreferences(store)
    }

    @Test
    fun settingsAndExternalWritesUpdateBothSurfacesWithoutMovingTheTitle() {
        val clicks = mutableListOf<String>()
        compose.setContent {
            MaterialTheme {
                Column {
                    Box(Modifier.width(300.dp).testTag("header")) {
                        val state = rememberChatActionState(isolated)
                        HistoryDrawerHeader(
                            tasksVisible = state.drawerHeaderTasksVisible,
                            searchVisible = state.drawerHeaderSearchVisible,
                            onTasks = { clicks.add("tasks") },
                            onSearch = { clicks.add("search") },
                        )
                    }
                    CompositionLocalProvider(LocalContext provides isolated) {
                        ChatMenuSettingsScreen(onBack = {})
                    }
                }
            }
        }
        val taskLabel = target.getString(R.string.task_list_title)
        val searchLabel = target.getString(R.string.message_search_title)
        val tasks = compose.onNodeWithContentDescription(taskLabel)
        val search = compose.onNodeWithContentDescription(searchLabel)
        val title = compose.onNodeWithText(target.getString(R.string.app_name))
        val header = compose.onNodeWithTag("header")
        val buttons = compose.onAllNodes(hasAnyAncestor(hasTestTag("header")) and hasClickAction())
        val headerBounds = header.getUnclippedBoundsInRoot()
        val titleTop = title.getUnclippedBoundsInRoot().top
        val trailing = search.getUnclippedBoundsInRoot()
        buttons.assertCountEquals(2)
        assertEquals(20f, (headerBounds.right - trailing.right).value, 1f)
        assertTrue(tasks.getUnclippedBoundsInRoot().right <= trailing.left)
        tasks.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).performClick()
        search.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp).performClick()
        compose.runOnIdle { assertEquals(listOf("tasks", "search"), clicks) }

        compose.onNodeWithText(searchLabel).performScrollTo().assertIsOn().performClick().assertIsOff()
        search.assertDoesNotExist()
        buttons.assertCountEquals(1)
        assertEquals(trailing, tasks.getUnclippedBoundsInRoot())

        // External restore while both surfaces are still composed.
        compose.runOnIdle {
            ChatMenuPrefs.prefs(isolated).edit()
                .putBoolean("chatMenu.drawerHeader.tasks.visible", false)
                .putBoolean("chatMenu.drawerHeader.search.visible", true)
                .apply()
        }
        tasks.assertDoesNotExist()
        buttons.assertCountEquals(1)
        assertEquals(trailing, search.getUnclippedBoundsInRoot())

        compose.onNodeWithText(searchLabel).performScrollTo().performClick()
        search.assertDoesNotExist()
        buttons.assertCountEquals(0)
        assertEquals(headerBounds, header.getUnclippedBoundsInRoot())
        assertEquals(titleTop, title.assertIsDisplayed().getUnclippedBoundsInRoot().top)

        compose.onNodeWithText(target.getString(R.string.appearance_chat_menu_footer_drawer_header))
            .performScrollTo().assertIsDisplayed()
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            compose.runOnIdle { ChatMenuPrefs.prefs(isolated).edit().clear().apply() }
            buttons.assertCountEquals(2)
            // Tapping either restored switch must hide its icon on the first tap.
            compose.onNodeWithText(taskLabel).performScrollTo().performClick()
            compose.onNodeWithText(searchLabel).performScrollTo().performClick()
            buttons.assertCountEquals(0)
        }
        compose.onNodeWithText(taskLabel).performScrollTo().performClick()
        compose.onNodeWithText(searchLabel).performScrollTo().performClick()
        tasks.assertIsDisplayed()
        search.assertIsDisplayed()
        buttons.assertCountEquals(2)
    }
}
