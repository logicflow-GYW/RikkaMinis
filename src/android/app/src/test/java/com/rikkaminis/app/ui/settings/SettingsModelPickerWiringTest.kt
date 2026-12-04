package com.rikkaminis.app.ui.settings

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Source wiring only; does not claim Compose rendering or touch geometry. */
class SettingsModelPickerWiringTest {
    private fun source(name: String): String {
        val rel = "src/android/app/src/main/java/com/rikkaminis/app/$name"
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            for (path in listOf(rel, rel.removePrefix("src/android/app/"))) {
                val file = File(dir, path)
                if (file.isFile) return file.readText().replace(Regex("(?s)/\\*.*?\\*/|//[^\\n]*")) {
                    " ".repeat(it.value.length)
                }
            }
            dir = dir.parentFile
        }
        error("cannot locate $rel")
    }

    /** Pair braces while skipping quoted literals; never use a fixed character window. */
    private fun block(text: String, anchor: String): String {
        val at = text.indexOf(anchor)
        check(at >= 0) { "missing anchor $anchor" }
        val start = text.indexOf('{', at + anchor.length)
        check(start >= 0)
        var depth = 0
        var quoted = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else {
                if (c == '"') quoted = true
                else if (c == '{') depth++
                else if (c == '}' && --depth == 0) return text.substring(start + 1, i)
            }
        }
        error("unbalanced anchor $anchor")
    }

    private fun memory() = source("ui/settings/MemoryManagementScreen.kt")
    private fun picker() = source("ui/components/SettingsModelPickerDialog.kt")

    @Test fun `status starts collapsed and only disclosure contains details`() {
        val s = memory()
        assertTrue(s.contains("var statusExpanded by remember { mutableStateOf(false) }"))
        assertTrue(s.contains("onClick = { statusExpanded = !statusExpanded }"))
        assertTrue(s.contains("Modifier.settingsExpansionState(statusExpanded)"))
        val expanded = block(s, "if (statusExpanded)")
        assertTrue(expanded.contains("maintenanceStatusDetails(status, choices, fallbackIds)"))
        assertFalse(expanded.contains("AgentRuntimeLimitsPrefs.save"))
        assertFalse(expanded.contains("runManual"))
        assertTrue("details call must not also occur outside the disclosure",
            s.split("maintenanceStatusDetails(status, choices, fallbackIds)").size == 2)
    }

    @Test fun `collapsed error summaries still contain readable reasons`() {
        val s = memory().substringAfter("private fun maintenanceStatusLabel(")
            .substringBefore("private fun maintenanceReasonText(")
        for (status in listOf("backoff", "failed", "blocked")) {
            val line = s.lines().first { it.contains("state.status == \"$status\"") }
            assertTrue(status, line.contains("maintenanceReasonText(state.maintenance.lastError)"))
        }
    }

    @Test fun `both settings use the same picker with full model ids from live config`() {
        val a = source("ui/settings/ModelGroupsScreen.kt")
        val b = memory()
        for (s in listOf(a,b)) {
            assertTrue(s.contains("SettingsModelPickerDialog("))
            assertTrue(s.contains("modelId = entry.model.id"))
            assertTrue(s.contains("remember(config)"))
            assertTrue(s.contains("settingsModelIdentity("))
        }
        assertTrue(b.contains("config?.collectAsState()?.value"))
        assertFalse(b.contains("lastUsedVisibleEntry()"))
        assertFalse(b.contains("suggested"))
    }

    @Test fun `model dialog has no action bar and dismiss never selects`() {
        val s = picker()
        assertFalse(s.contains("confirmButton"))
        assertFalse(s.contains("dismissButton"))
        assertFalse(s.contains("TextButton("))
        assertTrue(s.contains("onDismissRequest = onDismiss"))
        assertTrue(s.contains("dismissOnBackPress = true"))
        assertTrue(s.contains("dismissOnClickOutside = true"))
        val action = block(s, "dismiss ")
        assertTrue(action.contains("onDismiss()"))
        assertFalse(action.contains("onPick"))
    }

    @Test fun `model options expose selected state and full untruncated source`() {
        val s = picker()
        assertTrue(s.contains("choices.filter { it.matches(query) }"))
        assertTrue(s.contains("choice.sourceLabel"))
        assertTrue(s.contains("choice.entryId == selectedEntryId"))
        assertTrue(s.contains("onPick(choice.entryId)"))
        val option = block(s, "private fun SettingsModelOption(")
        assertTrue(option.contains(".selectable(selected = selected, role = Role.RadioButton"))
        assertFalse(option.contains("maxLines"))
        assertFalse(option.contains("Ellipsis"))
    }

    @Test fun `clear options and existing fallback order are retained without consent writes`() {
        val s = picker()
        assertTrue(s.contains("selectedEntryId.isBlank()"))
        assertTrue(s.contains("onPick(\"\")"))
        val a = source("ui/settings/ModelGroupsScreen.kt")
        assertTrue(a.contains("runtime_limits_compact_model_follow_desc"))
        assertTrue(a.contains("if (id.isBlank()) onClear() else onPick(id)"))
        val b = memory()
        assertTrue(b.contains("memory_maint_dialog_clear_subtitle"))
        assertTrue(b.contains("memoryMaintenancePrimaryEntryId = id"))
        assertTrue(b.contains("fallbackIds.mapIndexed"))
        assertFalse(b.contains("memoryMaintenanceFallbackEntryIds ="))
        val pick = block(b, "onPick =")
        assertFalse(pick.contains("memoryMaintenanceAiEnabled"))
    }
}
