package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.ThinkingLevel
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkingVisibilityTest {
    @Test fun `legacy null defaults enabled and OFF suppresses inline reasoning`() {
        assertTrue(canShowThinkingInline(null))
        assertFalse(canShowThinkingInline(ThinkingLevel.OFF))
        assertTrue(canShowThinkingInline(ThinkingLevel.MEDIUM))
        assertTrue(canShowThinkingInline(ThinkingLevel.AUTO))
    }
}
