package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.rikkaminis.app.R
import com.rikkaminis.app.config.AttachActionCatalog

/** Shortcuts live outside the transcript, so they never count as messages or scroll targets. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DraftShortcuts(
    modifier: Modifier,
    modelSelected: Boolean,
    attachKeys: List<String>,
    onPickModel: () -> Unit,
    onPickMedia: () -> Unit,
    onPickFile: () -> Unit,
) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        if (maxHeight < 264.dp || maxWidth < 240.dp) return@BoxWithConstraints
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Image(painterResource(R.drawable.ic_rikka_mark), null, Modifier.size(64.dp))
            if (!modelSelected) {
                FilledTonalButton(onClick = onPickModel, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(Icons.Outlined.Hub, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.model_picker_title))
                }
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    // Only expose the document and media pickers enabled in Chat Menu.
                    // Taking a photo still uses the composer's camera permission flow.
                    for (key in attachKeys) {
                        val launch = when (key) {
                            AttachActionCatalog.CHOOSE_PHOTOS -> onPickMedia
                            AttachActionCatalog.ADD_FILE -> onPickFile
                            else -> continue
                        }
                        val spec = AttachActionCatalog.spec(key) ?: continue
                        FilledTonalButton(onClick = launch, modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(spec.icon, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(spec.titleRes))
                        }
                    }
                }
            }
        }
    }
}
