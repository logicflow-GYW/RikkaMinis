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

    private fun picker() = source("ui/components/SettingsModelPickerDialog.kt")

    @Test fun `model group picker shows full model ids from live config`() {
        val a = source("ui/settings/ModelGroupsScreen.kt")
        assertTrue(a.contains("SettingsModelPickerDialog("))
        assertTrue(a.contains("modelId = entry.model.id"))
        assertTrue(a.contains("remember(config)"))
        assertTrue(a.contains("settingsModelIdentity("))
        assertFalse(a.contains("lastUsedVisibleEntry()"))
        assertFalse(a.contains("suggested"))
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

    @Test fun `clear options keep the follow-session escape hatch`() {
        val s = picker()
        assertTrue(s.contains("selectedEntryId.isBlank()"))
        assertTrue(s.contains("onPick(\"\")"))
        val a = source("ui/settings/ModelGroupsScreen.kt")
        assertTrue(a.contains("runtime_limits_compact_model_follow_desc"))
        assertTrue(a.contains("if (id.isBlank()) onClear() else onPick(id)"))
    }
}
