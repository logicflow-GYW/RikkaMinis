package com.rikkaminis.app.ui.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [ui-redundant-arrows-1204] Source-shape wiring for the six settings rows whose
 * trailing `>` was decoration, not navigation.
 *
 * `SettingsRow` derives `showChevron` from `onClick != null` (SettingsComponents
 * `.kt`), so every actionable row used to sprout a `>` whether it opened a page,
 * a sheet, or ran an action in place. This batch turns the arrow off on exactly
 * six rows and keeps everything else: the row click, the independent Switch /
 * refresh touch targets, and the rows that ARE real navigation.
 *
 * A source-shape arm fails loudly when the file is missing or the anchor is gone
 * — a `?: return` would make every arm green forever, which is the failure mode
 * this file exists to prevent. These arms prove WIRING only; Compose rendering,
 * touch-target geometry and dark-mode/large-font layout are verified on device
 * by the integrator, not here.
 */
class RedundantChevronWiringTest {

    private val settingsDir = "src/android/app/src/main/java/com/rikkaminis/app/ui/settings"

    private fun sourceFileOrNull(rel: String): File? {
        val viaAndroid = "src/android/app/$rel"
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            val d = dir
            if (File(d, rel).isFile) return File(d, rel)
            if (File(d, viaAndroid).isFile) return File(d, viaAndroid)
            dir = d.parentFile
        }
        return null
    }

    private fun codeOnly(body: String): String = body.lines().joinToString("\n") { line ->
        val t = line.trimStart()
        if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) " ".repeat(line.length) else line
    }

    private fun requireSource(rel: String): String =
        sourceFileOrNull(rel)?.let { codeOnly(it.readText()) }
            ?: throw IllegalStateException("cannot locate $rel — a source-shape arm must never skip")

    /**
     * The `SettingsRow(...)` call that encloses [anchor]: the nearest preceding
     * `SettingsRow(` plus the balanced parentheses after it. String literals are
     * skipped while balancing so a `)` inside text cannot truncate the block.
     */
    private fun rowAround(code: String, anchor: String): String {
        val at = code.indexOf(anchor)
        if (at < 0) throw IllegalStateException("anchor not found: $anchor")
        val start = code.lastIndexOf("SettingsRow(", at)
        if (start < 0) throw IllegalStateException("no enclosing SettingsRow for $anchor")
        var depth = 0
        var inString = false
        var i = start
        while (i < code.length) {
            val c = code[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return code.substring(start, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException("unbalanced parens around $anchor")
    }

    private fun assertArrowOff(file: String, anchor: String, label: String) {
        val block = rowAround(requireSource("$settingsDir/$file"), anchor)
        assertTrue("$label: expected `showChevron = false`", block.contains("showChevron = false"))
        assertFalse("$label: `showChevron = true` must not remain", block.contains("showChevron = true"))
    }

    // ─── the six rows whose arrow was removed ──────────────────────────────

    @Test
    fun `skill row drops the chevron and keeps click plus switch`() {
        val block = rowAround(
            requireSource("$settingsDir/SkillsManagementScreen.kt"),
            "onClick = { onSkillClick(skill.id) },",
        )
        assertTrue("skill row: chevron off", block.contains("showChevron = false"))
        assertFalse("skill row: no chevron", block.contains("showChevron = true"))
        assertTrue("skill row: body tap still opens the detail page", block.contains("onSkillClick(skill.id)"))
        assertTrue("skill row: enable switch still present", block.contains("Switch("))
        assertTrue("skill row: switch still writes through setEnabled", block.contains("setEnabled("))
    }

    @Test
    fun `mcp server row drops the chevron and keeps edit plus switch`() {
        val block = rowAround(
            requireSource("$settingsDir/MCPIntegrationsScreen.kt"),
            "onClick = { editServer = server },",
        )
        assertTrue("mcp row: chevron off", block.contains("showChevron = false"))
        assertFalse("mcp row: no chevron", block.contains("showChevron = true"))
        assertTrue("mcp row: tap still opens the edit form", block.contains("editServer = server"))
        assertTrue("mcp row: enable switch still present", block.contains("Switch("))
        assertTrue("mcp row: switch still writes through setEnabled", block.contains("setEnabled("))
    }

    @Test
    fun `manage all models row drops the chevron and keeps sheet plus refresh`() {
        val block = rowAround(
            requireSource("$settingsDir/ProviderDetailScreen.kt"),
            "onClick = { showManageModelsSheet = true },",
        )
        assertTrue("manage-models row: chevron off", block.contains("showChevron = false"))
        assertFalse("manage-models row: no chevron", block.contains("showChevron = true"))
        assertTrue("manage-models row: tap still opens the sheet", block.contains("showManageModelsSheet = true"))
        assertTrue("manage-models row: refresh affordance still in trailing", block.contains("IconButton("))
        assertTrue("manage-models row: progress still in trailing", block.contains("CircularProgressIndicator("))
    }

    @Test
    fun `run now row turns its chevron off and still runs the backup`() {
        val block = rowAround(
            requireSource("$settingsDir/BackupSettingsScreen.kt"),
            "icon = Icons.Filled.Refresh,",
        )
        assertTrue("run-now row: chevron off", block.contains("showChevron = false"))
        assertFalse("run-now row: no chevron", block.contains("showChevron = true"))
        assertTrue("run-now row: still claims the restore payload", block.contains("claimRestorePayload()"))
        assertTrue("run-now row: still executes runNow", block.contains("runNow("))
        assertTrue("run-now row: busy state still disables the tap", block.contains("autoBackupRunning) null else"))
    }

    @Test
    fun `runtime permission batch row turns its chevron off and still launches`() {
        val block = rowAround(
            requireSource("$settingsDir/OffloadPermissionScreen.kt"),
            "R.string.perm_runtime_batch_title)",
        )
        assertTrue("runtime-batch row: chevron off", block.contains("showChevron = false"))
        assertFalse("runtime-batch row: no chevron", block.contains("showChevron = true"))
        assertTrue("runtime-batch row: still launches the batch", block.contains("runtimePermissionLauncher.launch"))
        assertTrue("runtime-batch row: still reports all-granted", block.contains("perm_runtime_batch_all_granted"))
    }

    @Test
    fun `shizuku unrestrict row turns its chevron off and still repairs`() {
        val block = rowAround(
            requireSource("$settingsDir/SystemPermissionsScreen.kt"),
            "R.string.system_permissions_a11y_restricted_shizuku)",
        )
        assertTrue("shizuku row: chevron off", block.contains("showChevron = false"))
        assertFalse("shizuku row: no chevron", block.contains("showChevron = true"))
        assertTrue("shizuku row: still calls clearWithShizuku", block.contains("clearWithShizuku(context)"))
        assertTrue("shizuku row: keeps the re-entry guard", block.contains("if (unrestricting) return@SettingsRow"))
    }

    // ─── rows that must KEEP their arrow (real navigation) ─────────────────

    @Test
    fun `provider connection row keeps its navigation chevron`() {
        val block = rowAround(
            requireSource("$settingsDir/ProviderDetailScreen.kt"),
            "onClick = onConnectionClick,",
        )
        assertTrue("connection row: chevron kept", block.contains("showChevron = true"))
        assertFalse("connection row: must not be turned off", block.contains("showChevron = false"))
    }

    @Test
    fun `manual restricted settings row keeps its chevron`() {
        val code = requireSource("$settingsDir/SystemPermissionsScreen.kt")
        val block = rowAround(code, "R.string.system_permissions_a11y_restricted_manual)")
        assertFalse("manual row: chevron must stay (opens App info)", block.contains("showChevron = false"))
        assertTrue("manual row: still opens app details", block.contains("openAppDetailsSettings"))
    }

    @Test
    fun `backup remote target row keeps its chevron`() {
        val code = requireSource("$settingsDir/BackupSettingsScreen.kt")
        val block = rowAround(code, "null else openAutoRemoteList,")
        assertFalse("remote row: chevron must stay (opens the target list)", block.contains("showChevron = false"))
        assertTrue("remote row: still opens the list", block.contains("openAutoRemoteList"))
    }

    @Test
    fun `skill detail file rows keep their arrow`() {
        val code = requireSource("$settingsDir/SkillsManagementScreen.kt")
        assertTrue(
            "skill detail file list: row arrow must survive the list-row cleanup",
            code.contains("Icons.AutoMirrored.Filled.KeyboardArrowRight"),
        )
        assertTrue(
            "skill detail file list: file tap still wired",
            code.contains("onFileClick(skill.id, relativePath)"),
        )
    }
}
