package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessDisplayTest {
    @Test fun `all stored and legacy combinations resolve deterministically`() {
        val tokens = listOf(null, "panel", "folded", "expanded", "invalid")
        for (stored in tokens) for (present in listOf(false, true)) for (legacy in listOf(false, true)) {
            val actual = resolveProcessDisplay(stored, present, legacy)
            val expected = when (stored) {
                "panel" -> ProcessDisplay.PANEL
                "folded" -> ProcessDisplay.FOLDED
                "expanded" -> ProcessDisplay.EXPANDED
                else -> if (!present) ProcessDisplay.FOLDED
                    else if (legacy) ProcessDisplay.PANEL else ProcessDisplay.EXPANDED
            }
            assertEquals("stored=$stored present=$present legacy=$legacy", expected, actual)
        }
    }

    @Test fun `wire tokens round trip and unknown tokens are rejected`() {
        for (mode in ProcessDisplay.values()) assertEquals(mode, ProcessDisplay.fromWireToken(mode.wireToken))
        assertEquals(null, ProcessDisplay.fromWireToken("other"))
        assertFalse(ProcessDisplay.values().any { it.wireToken == "" })
        assertTrue(resolveProcessDisplay(null, false, true) == ProcessDisplay.FOLDED)
    }
}
