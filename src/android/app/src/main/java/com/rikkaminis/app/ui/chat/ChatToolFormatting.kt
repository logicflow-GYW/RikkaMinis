package com.rikkaminis.app.ui.chat

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.HelpOutline
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import com.rikkaminis.app.R
import com.rikkaminis.app.ui.theme.ChatPalette
import com.rikkaminis.app.ui.theme.ToolAccents

// [T-android-split-chat] Pure tool-label / duration / timestamp formatting
// helpers have been moved to ChatFormattingUtils.kt for JVM testability.
// This file retains only the Compose-dependent helpers.

// Helper: tool accent color (single source: ToolAccents)
internal fun toolAccentColor(toolName: String): Color = when (toolName) {
    "shell_execute" -> ToolAccents.shell
    "file_read" -> ToolAccents.fileRead
    "file_write" -> ToolAccents.fileWrite
    "file_edit" -> ToolAccents.fileEdit
    "browser_use" -> ToolAccents.browser
    "read_image" -> ToolAccents.image
    "memory_write", "memory_get" -> ToolAccents.memory
    "web_search" -> ToolAccents.search    // iOS: .cyan for search
    else -> ToolAccents.fallback
}

// Helper: tool icon (iOS: distinct SF Symbols per tool type)
internal fun toolIconFor(toolName: String) = when (toolName) {
    "shell_execute" -> Icons.Default.Terminal
    "file_read" -> Icons.Default.Description         // iOS: doc.text
    "file_write" -> Icons.AutoMirrored.Filled.NoteAdd   // iOS: doc.text.fill (filled variant)
    "file_edit" -> Icons.Default.EditNote             // iOS: square.and.pencil
    "browser_use" -> Icons.Default.Language            // iOS: globe
    "read_image" -> Icons.Default.Image                // iOS: photo
    "memory_write", "memory_get" -> Icons.Default.Psychology // iOS: brain.head.profile
    "web_search" -> Icons.Default.Search               // iOS: magnifyingglass
    else -> Icons.Default.Build
}

/** The inline tool, floating bar and detail sheet must agree even when
 * the tool's own accent is green (shell) or pink (memory). */
internal data class ToolStatusVisual(
    val tint: Color,
    val icon: ImageVector?,
    val label: Int,
)

internal fun toolStatusVisual(status: ToolBlockStatus?, palette: ChatPalette): ToolStatusVisual =
    when (status) {
        ToolBlockStatus.SUCCESS -> ToolStatusVisual(
            if (palette.isDark) Color(0xFF48DB75) else Color(0xFF008438),
            Icons.Default.CheckCircle, R.string.overlay_completion_completed,
        )
        ToolBlockStatus.FAILED -> ToolStatusVisual(
            palette.error, Icons.Default.Error, R.string.overlay_completion_failed,
        )
        ToolBlockStatus.TIMEOUT -> ToolStatusVisual(
            palette.error, Icons.Default.Schedule, R.string.overlay_completion_timeout,
        )
        ToolBlockStatus.CANCELLED -> ToolStatusVisual(
            palette.secondaryText, Icons.Default.Cancel, R.string.overlay_completion_cancelled,
        )
        ToolBlockStatus.DEDUPLICATED -> ToolStatusVisual(
            palette.secondaryText, Icons.Default.RemoveCircleOutline, R.string.tool_dedup_skipped,
        )
        null -> ToolStatusVisual(palette.secondaryText, Icons.Default.HelpOutline, R.string.tool_result_unknown)
        ToolBlockStatus.STREAMING, ToolBlockStatus.PENDING, ToolBlockStatus.RUNNING ->
            ToolStatusVisual(palette.link, null, R.string.tool_in_progress)
    }
