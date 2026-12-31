package com.rikkaminis.app.ui.chat

import android.accessibilityservice.AccessibilityService
import android.content.res.Configuration
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.R
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.ui.theme.MinisTheme
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionUsagePanelTest {
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val model = UsageModel(
        UsageWindow(128_000, LLMModel.ContextWindowSource.EXPLICIT, null), 8192, null,
        ContextManagementPolicy(true, true, true),
    )
    private val recorded = SessionTokenStats(700, 15, 20, 10, 953, 3, reports = TokenReports(1, 1, 1, 1, 1))
    private fun node(id: Int) = compose.onNodeWithText(context.getString(id))
    private fun expansion(id: Int) = SemanticsMatcher.expectValue(
        SemanticsProperties.StateDescription, context.getString(id),
    )

    private fun assertUsageHeader() {
        val title = node(R.string.token_usage_sheet_title).assertIsDisplayed().fetchSemanticsNode()
        val body = compose.onNode(hasScrollAction()).fetchSemanticsNode()
        assertEquals(body.boundsInRoot.center.x, title.boundsInRoot.center.x, 1f)
        compose.onNodeWithContentDescription(context.getString(R.string.standard_sheet_close)).assertDoesNotExist()
    }

    @Test fun summaryExpandsAndPreservesScrollAndDetailsAcrossSettings() {
        compose.setContent {
            MinisTheme(darkTheme = false) {
                var live by remember { mutableStateOf(model) }
                SessionUsagePanel("summary", recorded, live, null, {}, onSettingsReturn = {
                    live = model.copy(policy = model.policy.copy(compact = false))
                })
            }
        }
        assertUsageHeader()
        compose.onNodeWithText("730").assertIsDisplayed()
        compose.onNodeWithText("953").assertExists()
        node(R.string.usage_run_idle).assertDoesNotExist()
        node(R.string.token_usage_cache_read).assertDoesNotExist()
        node(R.string.runtime_auto_compact).assertDoesNotExist()
        val screen = context.resources.configuration
        if (screen.screenHeightDp >= 800 && screen.screenWidthDp >= 360 && screen.fontScale <= 1f) {
            node(R.string.context_management_settings).assertIsDisplayed()
        }
        node(R.string.session_usage_cache_rounds).assert(expansion(R.string.session_usage_collapsed)).performClick()
        node(R.string.token_usage_cache_read).assertExists()
        node(R.string.session_usage_model_policy).performScrollTo().performClick()
        node(R.string.context_management_settings).performScrollTo()
        fun scroll() = compose.onNode(hasScrollAction()).fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange].value()
        val before = scroll()
        node(R.string.context_management_settings).performClick()
        node(R.string.runtime_context_global_hint).assertIsDisplayed()
        node(R.string.settings_live_apply_hint).assertIsNotDisplayed()
        assertTrue(InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(
            AccessibilityService.GLOBAL_ACTION_BACK,
        ))
        compose.waitForIdle()
        node(R.string.context_management_settings).assertIsDisplayed()
        assertEquals(before, scroll(), 1f)
        node(R.string.session_usage_cache_rounds).assert(expansion(R.string.session_usage_expanded))
        node(R.string.session_usage_model_policy).assert(expansion(R.string.session_usage_expanded))
        node(R.string.common_off).assertExists()
    }

    @Test fun largeTextCanReachSettingsAndReadPauseDetailsInAShortDarkSheet() {
        compose.setContent {
            val shortScreen = Configuration(LocalConfiguration.current).apply { screenHeightDp = 320 }
            CompositionLocalProvider(LocalConfiguration provides shortScreen) {
                MinisTheme(darkTheme = true, fontScale = 1.6f) {
                    val smaller = model.copy(window = UsageWindow(900, LLMModel.ContextWindowSource.EXPLICIT, 900, 4096))
                    SessionUsagePanel("short", recorded, smaller, UsageStatus.Pause.IMAGE, {}, {})
                }
            }
        }
        assertUsageHeader()
        node(R.string.session_usage_image).assert(expansion(R.string.session_usage_collapsed)).performClick()
        node(R.string.context_pause_image_message).performScrollTo().assertIsDisplayed()
        node(R.string.session_usage_window_changed).performScrollTo().assertIsDisplayed()
        node(R.string.session_usage_model_policy).performScrollTo().performClick()
        node(R.string.session_usage_model_limit).performScrollTo().assertIsDisplayed()
        node(R.string.context_management_settings).performScrollTo().assertIsDisplayed()
    }

    @Test fun panelStateSurvivesRecreationOnlyForTheSameChat() {
        val restoration = StateRestorationTester(compose)
        var session by mutableStateOf("first")
        restoration.setContent {
            MinisTheme(darkTheme = false) {
                SessionUsagePanel(session, recorded, model, null, {}, {})
            }
        }
        node(R.string.session_usage_cache_rounds).performClick()
        restoration.emulateSavedInstanceStateRestore()
        node(R.string.session_usage_cache_rounds).assert(expansion(R.string.session_usage_expanded))
        node(R.string.context_management_settings).performScrollTo().performClick()
        restoration.emulateSavedInstanceStateRestore()
        node(R.string.runtime_context_global_hint).assertIsDisplayed()
        compose.runOnIdle { session = "other" }
        node(R.string.runtime_context_global_hint).assertDoesNotExist()
        node(R.string.session_usage_cache_rounds).assert(expansion(R.string.session_usage_collapsed))
    }

    @Test fun aSlotWaitReplacesTheExpandedBudgetWithoutShowingAFakeRunningState() {
        var status by mutableStateOf<UsageStatus>(UsageStatus.Running(null))
        compose.setContent {
            MinisTheme(darkTheme = false) {
                SessionUsagePanel("queued", recorded, model, status, {}, {})
            }
        }
        node(R.string.session_usage_running).performClick()
        node(R.string.usage_run_local_only).assertExists()
        compose.runOnIdle { status = UsageStatus.Queued }
        node(R.string.task_list_queued).assertIsDisplayed().assertHasNoClickAction()
        node(R.string.session_usage_running).assertDoesNotExist()
        node(R.string.usage_run_local_only).assertDoesNotExist()
    }

    @Test fun promotionAndSwitchClearPreviousTotalsUntilTheNewFlowEmits() {
        val promoted = MutableSharedFlow<SessionTokenStats>(replay = 1)
        val other = MutableSharedFlow<SessionTokenStats>(replay = 1)
        var session by mutableStateOf("")
        compose.setContent {
            val stats = rememberSessionUsage(session) {
                when (it) {
                    "" -> flowOf(SessionTokenStats(0, 0, 0, 0, 0, 0))
                    "promoted" -> promoted
                    else -> other
                }
            }
            Text(stats?.reportedInput?.toString() ?: "loading")
        }
        compose.onNodeWithText("0").assertExists()
        compose.runOnIdle { session = "promoted" }
        compose.onNodeWithText("loading").assertExists()
        compose.runOnIdle { promoted.tryEmit(recorded) }
        compose.onNodeWithText("730").assertExists()
        compose.runOnIdle { session = "other" }
        compose.runOnIdle { promoted.tryEmit(recorded.copy(input = 100)) }
        compose.onNodeWithText("loading").assertExists()
        compose.runOnIdle { other.tryEmit(recorded.copy(input = 50)) }
        compose.onNodeWithText("80").assertExists()
    }
}
