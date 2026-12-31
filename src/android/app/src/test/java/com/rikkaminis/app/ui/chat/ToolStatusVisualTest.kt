package com.rikkaminis.app.ui.chat

import androidx.compose.ui.graphics.luminance
import com.rikkaminis.app.ui.theme.DarkChatPalette
import com.rikkaminis.app.ui.theme.LightChatPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolStatusVisualTest {
    @Test fun lightAndDarkUseColorAndShapeToDistinguishOutcomes() {
        for (palette in listOf(LightChatPalette, DarkChatPalette)) {
            val success = toolStatusVisual(ToolBlockStatus.SUCCESS, palette)
            val failed = toolStatusVisual(ToolBlockStatus.FAILED, palette)
            val timeout = toolStatusVisual(ToolBlockStatus.TIMEOUT, palette)
            assertTrue(success.tint.green > success.tint.red && success.tint.green > success.tint.blue)
            assertTrue(failed.tint.red > failed.tint.green && failed.tint.red > failed.tint.blue)
            assertEquals(failed.tint, timeout.tint)
            assertNotEquals(success.icon, failed.icon)
            assertNotEquals(timeout.icon, failed.icon)
            for (s in listOf(ToolBlockStatus.CANCELLED, ToolBlockStatus.DEDUPLICATED, null)) {
                val neutral = toolStatusVisual(s, palette)
                assertEquals(palette.secondaryText, neutral.tint)
                assertNotEquals(success.icon, neutral.icon)
            }
            for (s in listOf(ToolBlockStatus.STREAMING, ToolBlockStatus.PENDING, ToolBlockStatus.RUNNING)) {
                val active = toolStatusVisual(s, palette)
                assertNull(active.icon)
                assertNotEquals(success.tint, active.tint)
                assertNotEquals(failed.tint, active.tint)
            }
            for (s in ToolBlockStatus.entries) {
                val fg = toolStatusVisual(s, palette).tint.luminance()
                for (surface in listOf(palette.toolCapsuleBg, palette.background, palette.inputBg)) {
                    val bg = surface.luminance()
                    assertTrue((maxOf(fg, bg) + 0.05f) / (minOf(fg, bg) + 0.05f) >= 3f)
                }
            }
        }
    }
}
