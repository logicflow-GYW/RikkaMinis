package com.rikkaminis.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceContrastTest {
    private fun contrast(ink: Color, base: Color, minimum: Float) {
        val a = ink.luminance()
        val b = base.luminance()
        val ratio = (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
        assertTrue("$ink on $base has contrast $ratio, expected at least $minimum", ratio >= minimum)
    }

    @Test fun darkSheetAndExpandedRowsAreRaisedAboveTheTranscript() {
        val colors = DarkColorScheme
        val sheet = colors.surfaceContainer
        assertTrue(sheet.luminance() > DarkChatPalette.background.luminance())
        assertTrue(colors.surfaceContainerHigh.luminance() > sheet.luminance())
        contrast(colors.outline, sheet, 3f)
        contrast(colors.outline, DarkChatPalette.background, 3f)
    }

    @Test fun skillImportIconsStandOutEvenOverAWhiteWebPage() {
        val brightestHud = Color.Black.copy(alpha = 0.75f).compositeOver(Color.White)
        contrast(DarkChatPalette.success, brightestHud, 3f)
        contrast(DarkChatPalette.error, brightestHud, 3f)
        contrast(DarkChatPalette.link, brightestHud, 3f)
    }

    @Test fun textAndActionsAreReadableInBothThemes() {
        for (colors in listOf(LightColorScheme, DarkColorScheme)) {
            for (base in listOf(colors.surfaceContainerLow, colors.surfaceContainer, colors.surfaceContainerHigh)) {
                contrast(colors.onSurface, base, 4.5f)
                contrast(colors.onSurfaceVariant, base, 4.5f)
                contrast(colors.primary, base, 4.5f)
            }
            contrast(colors.onSecondaryContainer, colors.secondaryContainer, 4.5f)
            contrast(colors.onSurfaceVariant, colors.secondaryContainer, 4.5f)
            contrast(colors.onPrimary, colors.primary, 4.5f)
        }
        for (chat in listOf(LightChatPalette, DarkChatPalette)) {
            contrast(chat.primaryText, chat.userBubble, 4.5f)
            contrast(chat.tertiaryText, chat.background, 4.5f)
            contrast(chat.secondaryText, chat.inputIconBg, 4.5f)
            contrast(chat.codeBlockText, Color.Black, 4.5f)
            contrast(chat.codeBlockText, Color(0xFF141414), 4.5f)
            contrast(chat.sendButton, chat.inputBg, 3f)
        }
    }
}
