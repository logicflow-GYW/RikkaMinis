package com.rikkaminis.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.rikkaminis.app.ui.settings.SettingsSection
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/** Deep settings use the same title, grouped rows and divider as the main settings pages. */
@RunWith(AndroidJUnit4::class)
class SettingsSectionRenderTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun section_preservesLocalizedTitleCase() {
        composeRule.setContent {
            MaterialTheme {
                SettingsSection(header = "General") {
                    Text("Row one")
                }
            }
        }
        composeRule.onNodeWithText("General").assertIsDisplayed()
        composeRule.onNodeWithText("GENERAL").assertDoesNotExist()
    }

    @Test
    fun section_rendersContentRows() {
        composeRule.setContent {
            MaterialTheme {
                SettingsSection(header = "Network") {
                    Text("Wi-Fi")
                    Text("Bluetooth")
                }
            }
        }
        composeRule.onNodeWithText("Network").assertIsDisplayed()
        composeRule.onNodeWithText("Wi-Fi").assertIsDisplayed()
        composeRule.onNodeWithText("Bluetooth").assertIsDisplayed()
    }

    @Test
    fun section_rendersWithDividerBetweenRows() {
        composeRule.setContent {
            MaterialTheme {
                SettingsSection(header = "Storage") {
                    Column {
                        Text("Used")
                        SectionDivider(Modifier.testTag("row-divider"))
                        Text("Free")
                    }
                }
            }
        }
        composeRule.onNodeWithText("Used").assertIsDisplayed()
        composeRule.onNodeWithText("Free").assertIsDisplayed()
        composeRule.onNodeWithTag("row-divider").assertExists()
    }

    @Test
    fun section_emptyTitleRenders() {
        composeRule.setContent {
            MaterialTheme {
                SettingsSection(header = "") {
                    Text("No header")
                }
            }
        }
        composeRule.onNodeWithText("No header").assertIsDisplayed()
    }

    @Test
    fun section_supportsCallerModifier() {
        composeRule.setContent {
            MaterialTheme {
                SettingsSection(
                    header = "Padded",
                    modifier = Modifier.testTag("section-root"),
                ) {
                    Text("Inside")
                }
            }
        }
        composeRule.onNodeWithTag("section-root").assertIsDisplayed()
        composeRule.onNodeWithText("Padded").assertIsDisplayed()
        composeRule.onNodeWithText("Inside").assertIsDisplayed()
    }
}
