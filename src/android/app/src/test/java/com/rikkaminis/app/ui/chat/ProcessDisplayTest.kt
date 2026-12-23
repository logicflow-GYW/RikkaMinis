package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ProcessDisplayTest {
    @Test fun `removed panel token always falls back to folded`() {
        for (present in listOf(false, true)) for (legacy in listOf(false, true)) {
            assertEquals(ProcessDisplay.FOLDED, resolveProcessDisplay("panel", present, legacy))
        }
    }

    @Test fun `stored inline modes take precedence and legacy values migrate`() {
        assertEquals(ProcessDisplay.FOLDED, resolveProcessDisplay("folded", true, false))
        assertEquals(ProcessDisplay.EXPANDED, resolveProcessDisplay("expanded", true, true))
        assertEquals(ProcessDisplay.FOLDED, resolveProcessDisplay(null, false, false))
        assertEquals(ProcessDisplay.FOLDED, resolveProcessDisplay(null, false, true))
        assertEquals(ProcessDisplay.FOLDED, resolveProcessDisplay(null, true, true))
        assertEquals(ProcessDisplay.EXPANDED, resolveProcessDisplay(null, true, false))
        assertEquals(ProcessDisplay.FOLDED, resolveProcessDisplay("invalid", false, false))
        assertEquals(ProcessDisplay.EXPANDED, resolveProcessDisplay("invalid", true, false))
    }

    @Test fun `only folded and expanded wire tokens are accepted`() {
        assertEquals(2, ProcessDisplay.values().size)
        for (mode in ProcessDisplay.values()) assertEquals(mode, ProcessDisplay.fromWireToken(mode.wireToken))
        assertEquals(null, ProcessDisplay.fromWireToken("panel"))
        assertEquals(null, ProcessDisplay.fromWireToken("other"))
        assertFalse(ProcessDisplay.values().any { it.wireToken == "" })
    }
}
