package com.rikkaminis.app.ui.chat

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import com.rikkaminis.app.ui.theme.ChatColors
import com.rikkaminis.app.ui.theme.DarkChatPalette
import com.rikkaminis.app.ui.theme.DarkColorScheme
import com.rikkaminis.app.ui.theme.LightChatPalette
import com.rikkaminis.app.ui.theme.LightColorScheme
import com.rikkaminis.app.ui.theme.LocalChatPalette

// Keep the original composer colors local. Chat sheets and settings use the
// app theme, even when they are opened from the same chat screen.
private val LightComposerPalette = LightChatPalette.copy(
    inputIconBg = Color(0xFFF2F2F7),
    inputBorder = Color(0x4D3C3C43),
    primaryText = Color.Black,
    secondaryText = Color(0x993C3C43),
    sendButton = Color.Black,
    sendButtonDisabled = Color(0x2E3C3C43),
    toolCapsuleBg = Color(0xFFF2F2F7),
    thinking = Color(0xFF007AFF),
    error = Color(0xFFFF3B30),
)

private val DarkComposerPalette = DarkChatPalette.copy(
    inputBg = Color(0xFF2C2C30),
    inputIconBg = Color(0xFF1C1C1E),
    inputIconBorder = Color(0xFF595959),
    inputBorder = Color(0x40545458),
    primaryText = Color.White,
    secondaryText = Color(0xFFB5B5B8),
    sendButton = Color.White,
    sendButtonDisabled = Color(0x2EEBEBF5),
    toolBorder = Color(0x40545458),
    toolCapsuleBg = Color(0xFF28282C),
    thinking = Color(0xFF0A84FF),
    error = Color(0xFFFF453A),
)

// Attachment icons, the caret and the text field use Material color roles.
private val LightComposerColors = LightColorScheme.copy(
    primary = Color(0xFF2E8B8B),
    onSurface = Color(0xFF171D1C),
    onSurfaceVariant = Color(0xFF3F4947),
    surface = Color(0xFFF2F2F7),
)

private val DarkComposerColors = DarkColorScheme.copy(
    primary = Color(0xFF4DD9D9),
    onSurface = Color(0xFFF4F5F4),
    onSurfaceVariant = Color(0xFFC2C6C4),
    surface = Color.Black,
    surfaceVariant = Color(0xFF1C1C1E),
)

@Composable
internal fun ComposerTheme(content: @Composable () -> Unit) {
    val dark = ChatColors.isDark
    val palette = if (dark) DarkComposerPalette else LightComposerPalette
    CompositionLocalProvider(LocalChatPalette provides palette) {
        MaterialTheme(colorScheme = if (dark) DarkComposerColors else LightComposerColors, content = content)
    }
}
