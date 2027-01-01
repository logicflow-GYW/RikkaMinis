package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rikkaminis.app.R
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.service.DispatchTask
import com.rikkaminis.app.service.DispatchTasks
import com.rikkaminis.app.service.SessionConcurrencyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class ChildTaskState { Queued, Running, Paused, Timeout, Unknown }
internal data class ChildTaskSummary(val count: Int, val state: ChildTaskState)

/** Presentation only: receipt identity/status is authoritative, never a reason to redispatch. */
internal fun childTaskSummary(
    parentId: String,
    receipts: List<DispatchTask>,
    queued: List<String>,
): ChildTaskSummary? {
    val tasks = receipts.filter { it.parentId == parentId && (it.outstanding || it.needsAttention) }
        .distinctBy { it.id }
    if (tasks.isEmpty()) return null
    val waiting = queued.toSet()
    val state = tasks.maxOf { task ->
        when (task.status) {
            "Unknown" -> ChildTaskState.Unknown
            "Timeout" -> ChildTaskState.Timeout
            "Paused" -> ChildTaskState.Paused
            else -> if (task.sessionId in waiting) ChildTaskState.Queued else ChildTaskState.Running
        }
    }
    return ChildTaskSummary(tasks.size, state)
}

/** Keep fast receipt/queue updates in a leaf, away from the transcript/composer subscriptions. */
@Composable
internal fun ChildTaskEntry(
    repository: ChatRepository,
    parentId: String,
    open: (String, String?) -> Unit,
) {
    val context = LocalContext.current
    LaunchedEffect(context) { withContext(Dispatchers.IO) { DispatchTasks.load(context) } }
    val receipts by DispatchTasks.tasks.collectAsState()
    val queued by SessionConcurrencyManager.suspendedSessions.collectAsState()
    val summary = remember(parentId, receipts, queued) { childTaskSummary(parentId, receipts, queued) }
    ChildTaskEntryHost(parentId, summary) { dismiss ->
        // Session metadata is needed only while the existing manager is visible.
        val sessions by remember(repository) { repository.observeSessions() }.collectAsState(initial = emptyList())
        TaskManagerSheet(repository, sessions, parentId, onDismiss = dismiss,
            open = { session, message -> dismiss(); open(session, message) }, initialParentId = parentId)
    }
}

@Composable
internal fun ChildTaskEntryHost(
    parentId: String,
    summary: ChildTaskSummary?,
    manager: @Composable (onDismiss: () -> Unit) -> Unit,
) {
    var showing by rememberSaveable(parentId) { mutableStateOf(false) }
    if (summary != null) ChildTaskPill(summary, { showing = true })
    if (showing) manager { showing = false }
}

@Composable
internal fun ChildTaskPill(summary: ChildTaskSummary, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val status = stringResource(when (summary.state) {
        ChildTaskState.Queued -> R.string.task_list_queued
        ChildTaskState.Running -> R.string.task_list_active
        ChildTaskState.Paused -> R.string.child_task_paused
        ChildTaskState.Timeout -> R.string.child_task_timeout
        ChildTaskState.Unknown -> R.string.child_task_unknown
    })
    val label = stringResource(R.string.child_task_summary, summary.count, status)
    val action = stringResource(R.string.child_task_open)
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier.padding(horizontal = 12.dp, vertical = 2.dp)
            .defaultMinSize(minHeight = 48.dp)
            .semantics(mergeDescendants = true) {
                role = Role.Button
                contentDescription = action
                stateDescription = label
            },
    ) {
        Text(label, modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp).clearAndSetSemantics {},
            style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
