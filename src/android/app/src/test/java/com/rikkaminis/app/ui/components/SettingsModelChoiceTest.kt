package com.rikkaminis.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsModelChoiceTest {
    private val a = SettingsModelChoice("provider/codebuddy-cn/deepseek-v4.1-flash",
        "DeepSeek-V4.1-Flash", " AI聚合网关", "codebuddy-cn/deepseek-v4.1-flash")
    private val b = SettingsModelChoice("provider/trae-cn/deepseek-v4.1-flash",
        "DeepSeek-V4.1-Flash", " AI聚合网关", "trae-cn/deepseek-v4.1-flash")

    @Test fun `same names retain distinct visible channels and identities`() {
        assertNotEquals(a.sourceLabel, b.sourceLabel)
        assertTrue(a.sourceLabel.contains("codebuddy-cn/deepseek-v4.1-flash"))
        assertTrue(b.sourceLabel.contains("trae-cn/deepseek-v4.1-flash"))
        assertEquals(2, listOf(a, b).filter { it.matches("DeepSeek") }.size)
        assertEquals("AI聚合网关 · trae-cn/deepseek-v4.1-flash", b.sourceLabel)
    }

    @Test fun `search includes the channel even when display names collide`() {
        assertEquals(listOf(b.entryId), listOf(a,b).filter { it.matches(" TRAE-CN ") }.map { it.entryId })
        assertEquals(listOf(a.entryId), listOf(a,b).filter { it.matches("codebuddy") }.map { it.entryId })
        assertFalse(a.matches("does-not-exist"))
    }

    @Test fun `search still matches provider and display name and empty query`() {
        for (q in listOf("", "  ", "deepseek", "聚合网关")) {
            assertTrue(q, a.matches(q))
        }
    }

    @Test fun `selected identity resolves by entry id not first equal display name`() {
        val label = settingsModelIdentity(b.entryId, listOf(a,b), "NONE", "MISSING")
        assertTrue(label.contains("trae-cn/"))
        assertFalse(label.contains("codebuddy-cn/"))
        assertFalse(label.contains("provider/"))
    }

    @Test fun `unavailable selection keeps route hint without provider UUID`() {
        val uuid = "75d98589-443c-466d-acf1-316e3666130b"
        val label = settingsModelIdentity("$uuid/trae-cn/deepseek", emptyList(), "NONE", "MISSING")
        assertEquals("MISSING · trae-cn/deepseek", label)
        assertFalse(label.contains(uuid))
        assertEquals("MISSING", settingsModelIdentity("opaque-id", emptyList(), "NONE", "MISSING"))
    }

    @Test fun `unset and unknown identities remain distinct`() {
        assertEquals("NONE", settingsModelIdentity("", listOf(a,b), "NONE", "MISSING"))
        assertEquals("MISSING", settingsModelIdentity(null, listOf(a,b), "NONE", "MISSING"))
    }

    @Test fun `renamed configuration is reflected without changing selection identity`() {
        val renamed = b.copy(displayName = "Renamed", providerLabel = "New provider")
        assertEquals("Renamed\nNew provider · trae-cn/deepseek-v4.1-flash",
            settingsModelIdentity(b.entryId, listOf(a,renamed), "NONE", "MISSING"))
    }
}
