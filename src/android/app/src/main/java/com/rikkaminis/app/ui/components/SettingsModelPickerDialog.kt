package com.rikkaminis.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rikkaminis.app.R
import com.rikkaminis.app.ui.components.settingsModelIdentity
import com.rikkaminis.app.ui.components.sanitizeSingleLineInput

/** Whole-row selection target; identity gets the full width instead of a clipped trailing value. */
@Composable
fun SettingsModelPickerRow(
    title: String,
    description: String,
    selectionLabel: String,
    onClick: () -> Unit,
    showDivider: Boolean = true,
) {
    Column {
        Column(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(description, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(selectionLabel, style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp))
        }
        if (showDivider) {
            HorizontalDivider(modifier = Modifier.padding(horizontal = 14.dp), thickness = 0.5.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
    }
}

/** One tap commits via the caller; dismiss (outside, Back or accessibility) never picks a model. */
@Composable
fun SettingsModelPickerDialog(
    title: String,
    selectedEntryId: String,
    choices: List<SettingsModelChoice>,
    clearTitle: String,
    clearDescription: String,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = choices.filter { it.matches(query) }
    val stale = selectedEntryId.isNotBlank() && choices.none { it.entryId == selectedEntryId }
    val unavailable = stringResource(R.string.model_group_model_unavailable)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true),
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().semantics { dismiss { onDismiss(); true } },
        ) {
            Column(modifier = Modifier.padding(vertical = 16.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = sanitizeSingleLineInput(it) },
                    singleLine = true,
                    label = { Text(stringResource(R.string.model_picker_search_placeholder)) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                )
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                        .heightIn(max = 420.dp).selectableGroup(),
                ) {
                    item(key = "clear") {
                        SettingsModelOption(clearTitle, clearDescription, selectedEntryId.isBlank()) { onPick("") }
                    }
                    if (stale) {
                        item(key = "stale") {
                            SettingsModelOption(
                                settingsModelIdentity(selectedEntryId, choices, clearTitle, unavailable),
                                null, true,
                            ) { onDismiss() }
                        }
                    }
                    items(filtered, key = { "model:${it.entryId}" }) { choice ->
                        SettingsModelOption(choice.displayName, choice.sourceLabel,
                            choice.entryId == selectedEntryId) { onPick(choice.entryId) }
                    }
                    if (filtered.isEmpty()) {
                        item(key = "empty") {
                            Text(stringResource(if (query.isBlank()) R.string.model_picker_no_models
                                else R.string.model_picker_no_results),
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsModelOption(title: String, source: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (source != null) {
                // No ellipsis: the channel/model id is what distinguishes same-name entries.
                Text(source, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (selected) {
            Icon(Icons.Default.Check, contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 8.dp).size(20.dp))
        }
    }
}
