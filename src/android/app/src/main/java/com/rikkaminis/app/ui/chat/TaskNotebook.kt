package com.rikkaminis.app.ui.chat

import android.widget.Toast
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rikkaminis.app.R
import com.rikkaminis.app.ui.components.MinisAlertDialog
import com.rikkaminis.app.ui.components.MinisTextButton
import com.rikkaminis.app.ui.theme.ChatColors
import kotlinx.coroutines.CancellationException

@Composable
internal fun TaskNotebook(sessionId: String, modifier: Modifier = Modifier) = key(sessionId) {
    val context = LocalContext.current.applicationContext
    val opened by produceState<Result<TaskNotebookStore.Editor>?>(null) {
        val editor = try {
            TaskNotebookStore.open(context, sessionId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            value = Result.failure(e)
            return@produceState
        }
        value = Result.success(editor)
        awaitDispose { editor.close() }
    }
    val editor = opened?.getOrNull()
    if (editor == null) {
        Box(modifier, contentAlignment = Alignment.Center) {
            if (opened == null) CircularProgressIndicator()
            else Text(stringResource(R.string.filepreview_file_read_error), color = MaterialTheme.colorScheme.error)
        }
    } else {
        NoteEditor(editor, modifier)
    }
}

@Composable
private fun NoteEditor(editor: TaskNotebookStore.Editor, modifier: Modifier) {
    val context = LocalContext.current
    var note by remember { mutableStateOf(editor.note) }
    var templates by remember { mutableStateOf(editor.templates) }
    var phase by remember { mutableStateOf(NotePhase.Investigate) }
    val saveFailed by editor.saveFailed.collectAsState()
    fun edit(value: TaskNote) {
        note = value
        editor.save(value, templates)
    }
    val template = note.template
    val target = note.target
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.task_note_hint), style = MaterialTheme.typography.bodySmall,
            color = ChatColors.secondaryText,
        )
        if (saveFailed) {
            MinisTextButton(onClick = { editor.save(note, templates) }) {
                Text(stringResource(R.string.file_save_failed_toast) + " · " +
                    stringResource(R.string.chat_longpress_retry), color = MaterialTheme.colorScheme.error)
            }
        }
        NoteField(R.string.task_note_goal, template.goal, single = true) {
            edit(note.withTemplate(template.copy(goal = it)))
        }
        TemplateActions(template, templates, apply = { edit(note.withTemplate(it)) }) {
            templates = it
            editor.save(note, it)
        }
        NoteField(R.string.task_note_executor, template.executor, single = true) {
            edit(note.withTemplate(template.copy(executor = it)))
        }
        NoteField(R.string.task_note_repo, target.repository, single = true) {
            edit(note.copy(target = target.copy(repository = it)))
        }
        NoteField(R.string.task_note_commit, target.commit, single = true) {
            edit(note.copy(target = target.copy(commit = it)))
        }
        HorizontalDivider(thickness = 0.5.dp, color = ChatColors.separator)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (step in NotePhase.entries) {
                val checked = note.results[step]?.checkedOn
                val mark = when (checked) {
                    null -> ""
                    target -> " ✓"
                    else -> " !"
                }
                FilterChip(selected = step == phase, onClick = { phase = step },
                    label = { Text(stringResource(step.label()) + mark) })
            }
        }
        key(phase) {
            val plan = template.phases[phase] ?: PhasePlan()
            val result = note.results[phase] ?: PhaseResult()
            fun planChanged(new: PhasePlan) {
                edit(note.withTemplate(template.copy(phases = template.phases + (phase to new))))
            }
            NoteField(R.string.task_note_input, plan.input) { planChanged(plan.copy(input = it)) }
            NoteField(R.string.task_note_output, plan.output) { planChanged(plan.copy(output = it)) }
            NoteField(R.string.task_note_stop, plan.stop) { planChanged(plan.copy(stop = it)) }
            NoteField(R.string.task_note_evidence, result.evidence) {
                edit(note.withResult(phase, result.copy(evidence = it)))
            }
            NoteField(R.string.task_note_artifacts, result.artifacts) {
                edit(note.withResult(phase, result.copy(artifacts = it)))
            }
            val checked = result.checkedOn
            if (checked != null && checked != target) {
                Text(
                    stringResource(R.string.task_note_stale, checked.repository, checked.commit),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
                )
            }
            MinisTextButton(
                enabled = target.specified && result.evidence.isNotBlank() && checked != target,
                onClick = { edit(note.markChecked(phase)) },
            ) {
                Text(stringResource(if (checked == target) R.string.task_note_checked else R.string.task_note_check))
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = ChatColors.separator)
        NoteField(R.string.task_note_next, note.next) { edit(note.copy(next = it)) }
        NoteField(R.string.task_note_avoid, note.avoid) { edit(note.copy(avoid = it)) }
        val copyLabel = stringResource(R.string.task_note_copy)
        MinisTextButton(
            enabled = template.goal.isNotBlank(),
            onClick = {
                val copied = runCatching {
                    MarkdownClipboard.copyMarkdown(context, note.handoff { context.getString(it) }, copyLabel)
                }.isSuccess
                val message = if (copied) R.string.image_copied_toast else R.string.task_note_copy_error
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            },
        ) { Text(copyLabel) }
    }
}

@Composable
private fun NoteField(label: Int, value: String, single: Boolean = false, change: (String) -> Unit) {
    val context = LocalContext.current
    val max = if (single) 256 else 2048
    OutlinedTextField(
        value = value,
        onValueChange = {
            if (it.length <= max) change(it)
            else Toast.makeText(context, context.getString(R.string.task_note_limit, max), Toast.LENGTH_SHORT).show()
        },
        label = { Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis) },
        modifier = Modifier.fillMaxWidth(),
        singleLine = single,
        maxLines = if (single) 1 else 4,
        shape = RoundedCornerShape(16.dp),
        textStyle = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun TemplateActions(
    current: TaskTemplate,
    templates: Map<String, TaskTemplate>,
    apply: (TaskTemplate) -> Unit,
    update: (Map<String, TaskTemplate>) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf<TaskTemplate?>(null) }
    val name = current.goal.trim()
    fun save() {
        update(templates + (name to current))
        replacing = false
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        MinisTextButton(
            enabled = name.isNotEmpty() && templates[name] != current,
            onClick = { if (name in templates) replacing = true else save() },
        ) { Text(stringResource(R.string.task_note_save)) }
        Box {
            MinisTextButton(onClick = { open = true }, enabled = templates.isNotEmpty()) {
                Text(stringResource(R.string.task_note_load))
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for ((title, template) in templates.toSortedMap()) {
                    DropdownMenuItem(
                        text = { Text(title, Modifier.widthIn(max = 196.dp), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        onClick = { open = false; loading = template },
                        trailingIcon = {
                            IconButton(onClick = { open = false; deleting = title }) {
                                Icon(Icons.Outlined.Delete, stringResource(R.string.delete))
                            }
                        },
                    )
                }
            }
        }
    }
    if (replacing) {
        MinisAlertDialog(
            onDismissRequest = { replacing = false },
            title = stringResource(R.string.task_note_replace), text = name,
            confirmText = stringResource(R.string.save), onConfirm = ::save,
        )
    }
    deleting?.let { title ->
        MinisAlertDialog(
            onDismissRequest = { deleting = null }, title = stringResource(R.string.delete),
            text = title, isDestructive = true, confirmText = stringResource(R.string.delete),
            onConfirm = { update(templates - title); deleting = null },
        )
    }
    loading?.let { template ->
        MinisAlertDialog(
            onDismissRequest = { loading = null }, title = stringResource(R.string.task_note_load),
            text = stringResource(R.string.task_note_apply, template.goal),
            confirmText = stringResource(R.string.ok), onConfirm = { apply(template); loading = null },
        )
    }
}

private fun NotePhase.label() = when (this) {
    NotePhase.Investigate -> R.string.task_note_investigate
    NotePhase.Change -> R.string.task_note_change
    NotePhase.Verify -> R.string.task_note_verify
    NotePhase.Deliver -> R.string.task_note_deliver
}

internal fun TaskNote.handoff(label: (Int) -> String): String = buildString {
    fun field(key: Int, value: String) {
        if (value.isNotBlank()) appendLine("${label(key)} · $value")
    }
    field(R.string.task_note_goal, template.goal)
    field(R.string.task_note_repo, target.repository)
    field(R.string.task_note_commit, target.commit)
    field(R.string.task_note_executor, template.executor)
    if (template.executor.isNotBlank()) appendLine(label(R.string.task_note_inherit))
    for (phase in NotePhase.entries) {
        val plan = template.phases[phase] ?: PhasePlan()
        val result = results[phase] ?: PhaseResult()
        if (plan == PhasePlan() && result == PhaseResult()) continue
        appendLine()
        appendLine(label(phase.label()))
        field(R.string.task_note_input, plan.input)
        field(R.string.task_note_output, plan.output)
        field(R.string.task_note_stop, plan.stop)
        val checked = result.checkedOn
        if (checked != null && checked == target) {
            appendLine(label(R.string.task_note_checked))
        } else if (result.evidence.isNotBlank() || result.artifacts.isNotBlank()) {
            appendLine(label(R.string.task_note_review))
            if (checked != null) appendLine("${checked.repository} · ${checked.commit}")
        }
        field(R.string.task_note_evidence, result.evidence)
        field(R.string.task_note_artifacts, result.artifacts)
    }
    appendLine()
    field(R.string.task_note_next, next)
    field(R.string.task_note_avoid, avoid)
}.trimEnd()
