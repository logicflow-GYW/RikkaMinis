package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasStateDescription
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.R
import com.rikkaminis.app.service.DispatchTask
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChildTaskEntryTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val action get() = context.getString(R.string.child_task_open)
    private val receipt = DispatchTask("dispatch", "parent", "child", "Running", 1)

    @Test fun receiptFlowChangesStateAndTerminalRemovesTheEntry() {
        val receipts = MutableStateFlow(emptyList<DispatchTask>())
        compose.setContent {
            val current by receipts.collectAsState()
            MaterialTheme {
                ChildTaskEntryHost("parent", childTaskSummary("parent", current, emptyList())) {
                    Text("existing manager")
                }
            }
        }
        compose.onNodeWithContentDescription(action).assertDoesNotExist()
        compose.runOnIdle { receipts.value = listOf(receipt.copy(status = "Timeout")) }
        val late = context.getString(R.string.child_task_summary, 1, context.getString(R.string.child_task_timeout))
        compose.onNodeWithContentDescription(action).assertIsDisplayed().assertHasClickAction().assert(hasStateDescription(late))
        compose.runOnIdle { receipts.value = listOf(receipt.copy(status = "Unknown")) }
        val unknown = context.getString(R.string.child_task_summary, 1, context.getString(R.string.child_task_unknown))
        compose.onNodeWithContentDescription(action).assert(hasStateDescription(unknown))
        compose.runOnIdle { receipts.value = listOf(receipt.copy(status = "Completed")) }
        compose.onNodeWithContentDescription(action).assertDoesNotExist()
    }

    @Test fun repeatedTapAndRestorationKeepOneManagerWithoutRedispatch() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                ChildTaskEntryHost("parent", ChildTaskSummary(1, ChildTaskState.Running)) { dismiss ->
                    TextButton(onClick = dismiss) { Text("existing manager") }
                }
            }
        }
        compose.onNodeWithContentDescription(action).performClick().performClick()
        compose.onAllNodesWithText("existing manager").assertCountEquals(1)
        restoration.emulateSavedInstanceStateRestore()
        compose.onAllNodesWithText("existing manager").assertCountEquals(1)
        compose.onNodeWithText("existing manager").performClick()
        compose.onNodeWithText("existing manager").assertDoesNotExist()
    }

    @Test fun longAttentionLabelLeavesComposerVisibleOnAShortScreen() {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(240.dp).height(160.dp)) {
                    Column {
                        ChildTaskPill(ChildTaskSummary(2, ChildTaskState.Timeout), onOpen = {})
                        Text("composer")
                    }
                }
            }
        }
        compose.onNodeWithContentDescription(action).assertIsDisplayed()
        compose.onNodeWithText("composer").assertIsDisplayed()
    }
}
