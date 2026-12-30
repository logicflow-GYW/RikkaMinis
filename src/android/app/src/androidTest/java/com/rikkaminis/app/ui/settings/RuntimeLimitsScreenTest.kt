package com.rikkaminis.app.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RuntimeLimitsScreenTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private fun label(id: Int) = compose.onNodeWithText(context.getString(id), ignoreCase = true)

    @Test fun ordinaryEntryStartsAtTheTop() {
        compose.setContent { MaterialTheme { RuntimeLimitsScreen(onBack = {}) } }
        label(R.string.settings_live_apply_hint).assertIsDisplayed()
        label(R.string.runtime_context_global_hint).assertDoesNotExist()
    }

    @Test fun contextEntryScrollsOnceAndRestoresManualPosition() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme { RuntimeLimitsScreen(onBack = {}, focusContext = true) }
        }
        label(R.string.runtime_limits_section_context).assertIsDisplayed()
        label(R.string.runtime_context_global_hint).assertIsDisplayed()
        label(R.string.settings_live_apply_hint).assertIsNotDisplayed().performScrollTo().assertIsDisplayed()

        restoration.emulateSavedInstanceStateRestore()
        label(R.string.settings_live_apply_hint).assertIsDisplayed()
        label(R.string.runtime_limits_section_context).assertIsNotDisplayed()
    }
}
