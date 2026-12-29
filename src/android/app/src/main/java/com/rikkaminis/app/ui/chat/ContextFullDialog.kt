package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.rikkaminis.app.R

/** Cancelling with the button, Back or an outside tap must restore the same draft. */
@Composable
internal fun ContextFullDialog(
    onNewChat: () -> Unit,
    onClearChat: () -> Unit,
    onCancel: () -> Unit,
) {
    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(dismissOnBackPress = true, dismissOnClickOutside = true),
    ) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.context_full_dialog_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp),
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.context_full_dialog_body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
                Spacer(modifier = Modifier.height(8.dp))
                // New Chat
                TextButton(
                    onClick = onNewChat,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                ) { Text(stringResource(R.string.chat_menu_new_chat)) }
                // Clear Chat (destructive, iOS parity)
                TextButton(
                    onClick = onClearChat,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.chat_menu_clear_chat),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                // Cancel — restore the stashed message to the input
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                ) { Text(stringResource(R.string.common_cancel)) }
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}
