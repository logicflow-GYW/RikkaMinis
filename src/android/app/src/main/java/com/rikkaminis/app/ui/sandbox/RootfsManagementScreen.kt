package com.rikkaminis.app.ui.sandbox

import com.rikkaminis.app.R
import com.rikkaminis.app.ui.components.SectionDivider
import com.rikkaminis.app.ui.settings.SettingsLeadingIcon
import com.rikkaminis.app.ui.settings.SettingsScaffold
import com.rikkaminis.app.ui.settings.SettingsSection
import com.rikkaminis.app.ui.components.MinisTextButton

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.viewmodel.compose.viewModel

@Composable
fun RootfsManagementScreen(
    onBack: () -> Unit,
    onBrowseFiles: () -> Unit,
    onMirrorCategoryClick: (MirrorCategory) -> Unit = {},
    viewModel: RootfsManagementViewModel = viewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    var showResetDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refresh(context)
    }

    SettingsScaffold(title = stringResource(R.string.rootfs_management_title), onBack = onBack) {
        // --- Status section ---
        SettingsSection(header = stringResource(R.string.rootfs_status_section)) {
            ListItem(
                headlineContent = { Text(stringResource(R.string.rootfs_installed_label)) },
                trailingContent = {
                    Icon(
                        if (state.isInstalled) Icons.Filled.CheckCircle else Icons.Filled.Cancel,
                        contentDescription = null,
                        tint = if (state.isInstalled)
                            MaterialTheme.colorScheme.primary
                        else
                            MaterialTheme.colorScheme.error,
                    )
                },
                colors = transparentListItemColors(),
            )
            if (state.isInstalled) {
                SectionDivider()
                ListItem(
                    headlineContent = { Text(stringResource(R.string.rootfs_size_label)) },
                    trailingContent = {
                        if (state.rootfsSize > 0) {
                            Text(
                                Formatter.formatFileSize(context, state.rootfsSize),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    },
                    colors = transparentListItemColors(),
                )
                SectionDivider()
                ListItem(
                    headlineContent = { Text(stringResource(R.string.rootfs_path_label)) },
                    supportingContent = {
                        Text(
                            state.rootfsPath,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    },
                    colors = transparentListItemColors(),
                )
            }
        }

        if (state.isInstalled) {
            // --- Browse section ---
            SettingsSection(header = stringResource(R.string.rootfs_browse_section)) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.rootfs_browse_files_label)) },
                    leadingContent = {
                        SettingsLeadingIcon(Icons.Filled.Folder)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickableListItem(onClick = onBrowseFiles),
                    colors = transparentListItemColors(),
                )
            }

            // --- Mirrors section ---
            SettingsSection(header = stringResource(R.string.rootfs_mirrors_section)) {
                MirrorsSectionView(onNavigate = onMirrorCategoryClick)
            }
        }

        // --- Actions section ---
        SettingsSection(header = stringResource(R.string.rootfs_actions_section)) {
            if (!state.isInstalled) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.rootfs_install_label)) },
                    leadingContent = {
                        SettingsLeadingIcon(Icons.Filled.Download)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickableListItem(
                            enabled = !state.isProcessing,
                            onClick = { viewModel.install(context) },
                        ),
                    colors = transparentListItemColors(),
                )
            } else {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.rootfs_repair_label)) },
                    supportingContent = { Text(stringResource(R.string.rootfs_repair_description)) },
                    leadingContent = {
                        SettingsLeadingIcon(Icons.Filled.Build)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickableListItem(
                            enabled = !state.isProcessing,
                            onClick = { viewModel.repairRootfs(context) },
                        ),
                    colors = transparentListItemColors(),
                )
                SectionDivider()
                ListItem(
                    headlineContent = { Text(stringResource(R.string.rootfs_reset_label)) },
                    supportingContent = { Text(stringResource(R.string.rootfs_reset_description)) },
                    leadingContent = {
                        SettingsLeadingIcon(Icons.Filled.Refresh)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickableListItem(
                            enabled = !state.isProcessing,
                            onClick = { showResetDialog = true },
                        ),
                    colors = transparentListItemColors(),
                )
            }
        }

        // --- Progress / Result ---
        if (state.isProcessing) {
            SettingsSection(header = stringResource(R.string.rootfs_progress_section)) {
                ListItem(
                    headlineContent = { Text(state.statusMessage) },
                    supportingContent = state.installProgress?.let { p ->
                        {
                            LinearProgressIndicator(
                                progress = { p },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    },
                    leadingContent = {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    },
                    colors = transparentListItemColors(),
                )
            }
        }

        state.resultMessage?.let { msg ->
            SettingsSection(header = stringResource(R.string.rootfs_result_section)) {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state.lastOperationSuccess)
                        MaterialTheme.colorScheme.primary
                    else
                        MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }

        // --- Info section ---
        SettingsSection(header = stringResource(R.string.rootfs_info_section)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.rootfs_about_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.rootfs_explain_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.rootfs_reset_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }

    // --- Dialogs ---
    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.rootfs_reset_confirm_title)) },
            text = { Text(stringResource(R.string.rootfs_reset_confirm_message)) },
            confirmButton = {
                MinisTextButton(onClick = {
                    showResetDialog = false
                    viewModel.resetRootfs(context)
                }) {
                    Text(stringResource(R.string.rootfs_reset_button), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                MinisTextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

/** The section card owns the background, including its corners. */
@Composable
private fun transparentListItemColors() =
    ListItemDefaults.colors(containerColor = Color.Transparent)

private fun Modifier.clickableListItem(
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    return if (enabled) {
        this.then(Modifier.clickable(onClick = onClick))
    } else {
        this
    }
}
