package com.rikkaminis.app.ui.chat

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.rikkaminis.app.R
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.service.DispatchTasks
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.service.SessionConcurrencyManager
import com.rikkaminis.app.ui.components.MinisAlertDialog
import com.rikkaminis.app.ui.components.MinisTextButton
import com.rikkaminis.app.ui.components.pollWhileStarted
import com.rikkaminis.app.ui.sessions.relativeDate
import com.rikkaminis.app.ui.theme.ChatColors
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext

@Composable
internal fun TaskManagerSheet(
    repository: ChatRepository,
    sessions: List<ChatSessionEntity>,
    currentSessionId: String,
    onDismiss: () -> Unit,
    open: (String, String?) -> Unit,
    initialParentId: String? = null,
) {
    var choosing by remember { mutableStateOf(false) }
    var notebookId by remember { mutableStateOf<String?>(null) }
    val byId = remember(sessions) { sessions.associateBy { it.id } }
    val notebook = byId[notebookId]
    val back: () -> Unit = { if (notebook != null) notebookId = null else choosing = false }
    val notebookLabel = stringResource(R.string.task_list_notebook)
    StandardChatSheet(
        title = when {
            notebook != null -> notebookLabel
            choosing -> stringResource(R.string.message_search_choose_chat)
            else -> stringResource(R.string.task_list_title)
        },
        onDismiss = onDismiss,
        onBackPress = if (choosing || notebook != null) back else null,
    ) {
        when {
            notebook != null -> key(notebook.id) {
                Column(Modifier.fillMaxSize()) {
                    TaskTitle(notebook, Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                    TaskNotebook(notebook.id, Modifier.fillMaxWidth().weight(1f))
                }
            }
            choosing -> LazyColumn {
                if (sessions.isEmpty()) item { TaskHint(stringResource(R.string.task_list_save_first)) }
                items(sessions.sortedByDescending { it.id == currentSessionId }, key = { it.id }) { chat ->
                    TaskTitle(chat, Modifier.fillMaxWidth().clickable { notebookId = chat.id }
                        .padding(horizontal = 20.dp, vertical = 14.dp))
                }
            }
            else -> TaskList(repository, byId, open, { choosing = true }, { notebookId = it }, initialParentId)
        }
    }
}

@Composable
private fun TaskList(
    repository: ChatRepository,
    sessions: Map<String, ChatSessionEntity>,
    open: (String, String?) -> Unit,
    choose: () -> Unit,
    notes: (String) -> Unit,
    initialParentId: String?,
) {
    val context = LocalContext.current
    LaunchedEffect(context) { withContext(Dispatchers.IO) { DispatchTasks.load(context) } }
    val receipts by DispatchTasks.tasks.collectAsState()
    val running by SessionConcurrencyManager.runningSessions.collectAsState()
    val active by SessionActivityTracker.activeSessions.collectAsState()
    val queued by SessionConcurrencyManager.suspendedSessions.collectAsState()
    val pauses by remember(repository) {
        repository.execution?.observeTaskPauses() ?: flowOf(emptyList())
    }.collectAsState(initial = emptyList())
    var filter by remember { mutableStateOf(TaskFilter.All) }
    var folded by remember { mutableStateOf(emptySet<String>()) }
    var stop by remember { mutableStateOf<TaskRow?>(null) }
    val listState = rememberLazyListState()
    var focusApplied by rememberSaveable(initialParentId) { mutableStateOf(false) }
    val groups = remember(sessions, receipts, running, active, queued, pauses, filter) {
        taskGroups(sessions.keys, receipts, active + running, queued, pauses, filter)
    }
    // Wait for receipts/session metadata before focusing, then leave user scrolling alone.
    LaunchedEffect(initialParentId, groups, folded) {
        if (!focusApplied && initialParentId != null) {
            taskGroupIndex(groups, initialParentId, folded)?.let {
                listState.scrollToItem(it)
                focusApplied = true
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        TaskConcurrencySummary()
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in TaskFilter.entries) {
                FilterChip(selected = filter == option, onClick = { filter = option },
                    label = { Text(taskFilterLabel(option)) })
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState) {
            // Leave room for task rows on short screens even when the summary wraps.
            item(key = "notebook") {
                MinisTextButton(onClick = choose, modifier = Modifier.padding(horizontal = 8.dp)) {
                    Icon(Icons.Default.EditNote, null)
                    Text(stringResource(R.string.task_list_notebook), Modifier.padding(start = 8.dp))
                }
            }
            if (groups.isEmpty()) item { TaskHint(stringResource(R.string.task_list_empty)) }
            for ((id, group) in groups) {
                val children = group.filter { it.sessionId != id }
                items(group.filter { it.sessionId == id }, key = { it.key }) {
                    TaskItem(it, sessions.getValue(id), open, notes, { stop = it })
                }
                if (children.isNotEmpty()) {
                    item(key = "parent:$id") {
                        Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            TaskTitle(sessions.getValue(id), Modifier.weight(1f)
                                .clickable { open(id, null) }.padding(vertical = 12.dp))
                            MinisTextButton(onClick = {
                                folded = if (id in folded) folded - id else folded + id
                            }) {
                                Text(stringResource(R.string.task_list_children, children.size))
                                Icon(if (id in folded) Icons.Default.ExpandMore else Icons.Default.ExpandLess, null)
                            }
                        }
                    }
                    if (id !in folded) items(children, key = { it.key }) { row ->
                        TaskItem(row, sessions.getValue(row.sessionId), open, notes, { stop = it }, true)
                    }
                }
            }
        }
    }
    stop?.let { expected ->
        MinisAlertDialog(
            title = stringResource(R.string.task_list_stop),
            text = expected.dispatch?.id ?: sessions[expected.sessionId]?.title,
            confirmText = stringResource(R.string.browser_stop),
            isDestructive = true,
            onDismissRequest = { stop = null },
            onConfirm = {
                stop = null
                // The row may have finished while the dialog was open.
                val vm = ChatViewModelStore.peekViewModel(expected.sessionId)
                val dispatch = expected.dispatch
                val pause = expected.pause
                val cancelled = when {
                    vm == null || !expected.matchesCurrentReceipt(DispatchTasks.tasks.value) -> false
                    pause != null -> {
                        if (pause.canStop(vm.contextPause.value, vm.isStreaming.value)) {
                            vm.cancelStream()
                            true
                        } else false
                    }
                    dispatch != null && DispatchTasks.tasks.value.any {
                        it.id == dispatch.id && it.generation == dispatch.generation && it.outstanding
                    } -> vm.cancelDispatchIfOwned(dispatch.id, dispatch.generation)
                    else -> false
                }
                if (!cancelled) {
                    Toast.makeText(context, R.string.task_list_changed, Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

@Composable
private fun TaskConcurrencySummary() {
    // Per-session flows deduplicate simultaneous runs, and filters can hide whole sessions.
    var occupancy by remember { mutableStateOf(SessionConcurrencyManager.occupancy()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.pollWhileStarted { occupancy = SessionConcurrencyManager.occupancy() }
    }
    val limit = SessionConcurrencyManager.effectiveMax
    val scope = stringResource(R.string.message_search_all_chats)
    val counts = stringResource(R.string.settings_max_concurrent_subtitle, limit, occupancy.active, occupancy.waiting)
    Text(
        text = stringResource(R.string.usage_run_sessions, limit, occupancy.active, occupancy.waiting),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 8.dp)
            .clearAndSetSemantics {
                // Read each value with its label instead of announcing the ratio twice.
                contentDescription = scope
                stateDescription = counts
            },
    )
}

@Composable
private fun TaskTitle(chat: ChatSessionEntity, modifier: Modifier = Modifier) {
    Text(chat.title?.takeIf { it.isNotBlank() } ?: chat.lastMessage?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.move_to_sheet_untitled), modifier, maxLines = 1,
        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.Medium, color = ChatColors.primaryText)
}

@Composable
private fun TaskHint(text: String) {
    Text(text, Modifier.padding(20.dp), style = MaterialTheme.typography.bodyMedium, color = ChatColors.secondaryText)
}

@Composable
private fun TaskItem(
    row: TaskRow,
    chat: ChatSessionEntity,
    open: (String, String?) -> Unit,
    notes: (String) -> Unit,
    stop: (TaskRow) -> Unit,
    child: Boolean = false,
) {
    val dispatch = row.dispatch
    val live = row.filter == TaskFilter.Active || row.filter == TaskFilter.Queued
    val context = LocalContext.current
    val updated = row.pause?.createdAt ?: dispatch?.updatedAt ?: chat.updatedAt
    val time = remember(updated, context) { relativeDate(context, updated) }
    Row(Modifier.fillMaxWidth().padding(start = if (child) 36.dp else 18.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).clickable { open(chat.id, row.resultId) }.padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)) {
            TaskTitle(chat)
            Text(listOfNotNull(taskStatus(row), time, dispatch?.id?.take(10)).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall, color = if (live) MaterialTheme.colorScheme.primary
                    else ChatColors.secondaryText)
            if (live) {
                ChatViewModelStore.peekViewModel(chat.id)?.let { vm ->
                    val progress by vm.toolProgressById.collectAsState()
                    progress.values.lastOrNull { it.isNotBlank() }?.let { detail ->
                        Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, color = ChatColors.secondaryText)
                    }
                }
            }
        }
        IconButton(onClick = { notes(chat.id) }) {
            Icon(Icons.Default.EditNote, stringResource(R.string.task_list_notebook), tint = ChatColors.secondaryText)
        }
        val canStopPause = row.pause?.let { pause ->
            ChatViewModelStore.peekViewModel(chat.id)?.let { vm ->
                val current by vm.contextPause.collectAsState()
                val streaming by vm.isStreaming.collectAsState()
                pause.canStop(current, streaming)
            }
        } == true
        if (dispatch?.outstanding == true || canStopPause) {
            IconButton(onClick = { stop(row) }) {
                Icon(Icons.Default.StopCircle, stringResource(R.string.task_list_stop), tint = MaterialTheme.colorScheme.error)
            }
        }
    }
    HorizontalDivider(thickness = 0.5.dp, color = ChatColors.separator)
}

@Composable
private fun taskStatus(row: TaskRow): String {
    val reason = row.pause?.reason
    val deadline = reason?.rateDeadline()
    return when {
        row.dispatch?.status == "Unknown" -> stringResource(R.string.child_task_unknown)
        row.dispatch?.status == "Timeout" -> stringResource(R.string.child_task_timeout)
        reason?.startsWith(RUN_BUDGET) == true -> stringResource(R.string.usage_run_paused)
        deadline != null -> stringResource(R.string.rate_pause_title) + " · " +
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(deadline))
        reason == "preparing_request" -> stringResource(R.string.context_pause_pending_send_message)
        reason != null -> stringResource(R.string.context_pause_title)
        row.filter != TaskFilter.Recent -> taskFilterLabel(row.filter)
        else -> stringResource(when (row.dispatch?.status) {
            "Completed" -> R.string.overlay_completion_completed
            "Cancelled" -> R.string.overlay_completion_cancelled
            "Error" -> R.string.overlay_completion_failed
            "Paused" -> R.string.sessionlist_badge_paused
            else -> R.string.task_list_unknown
        })
    }
}

@Composable
private fun taskFilterLabel(filter: TaskFilter) = stringResource(when (filter) {
    TaskFilter.All -> R.string.task_list_all
    TaskFilter.Active -> R.string.task_list_active
    TaskFilter.Queued -> R.string.task_list_queued
    TaskFilter.Paused -> R.string.sessionlist_badge_paused
    TaskFilter.Unknown -> R.string.task_list_unverified
    TaskFilter.Recent -> R.string.task_list_recent
})
