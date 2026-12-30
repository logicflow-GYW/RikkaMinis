package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.R
import com.rikkaminis.app.config.AttachActionCatalog
import com.rikkaminis.app.ui.theme.MinisTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DraftShortcutsTest {
    @get:Rule val compose = createComposeRule()
    private fun node(id: Int) = compose.onNodeWithText(
        InstrumentationRegistry.getInstrumentation().targetContext.getString(id),
    )

    @Test fun showsOnlyRelevantActionsAndHonorsTheAttachmentMenu() {
        var selected by mutableStateOf(false)
        var keys by mutableStateOf(listOf(AttachActionCatalog.ADD_FILE))
        var height by mutableStateOf(320.dp)
        val picked = mutableListOf<String>()
        compose.setContent {
            MinisTheme {
                DraftShortcuts(
                    Modifier.size(width = 300.dp, height = height), selected, keys,
                    onPickModel = { selected = true },
                    onPickMedia = { picked.add("media") }, onPickFile = { picked.add("file") },
                )
            }
        }
        val model = node(R.string.model_picker_title)
        val file = node(R.string.chat_attach_add_file)
        val media = node(R.string.chat_attach_choose_photos_videos)
        file.assertDoesNotExist()
        model.assertIsDisplayed().performClick()
        model.assertDoesNotExist()
        media.assertDoesNotExist()
        file.assertIsDisplayed().performClick()
        compose.runOnIdle { keys = listOf(AttachActionCatalog.CHOOSE_PHOTOS) }
        file.assertDoesNotExist()
        media.assertIsDisplayed().performClick()
        compose.runOnIdle { height = 200.dp }
        media.assertDoesNotExist()
        assertEquals(listOf("file", "media"), picked)
    }
}
