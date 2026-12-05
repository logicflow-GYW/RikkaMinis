package com.rikkaminis.app.ui.settings

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Real source contracts, not a claim about Compose touch/rendering behavior. */
class SettingsConsistencyWiringTest {
    private val root: File = run {
        var dir: File? = File(System.getProperty("minis.test.sourceRoot") ?: ".").absoluteFile
        var found: File? = null
        while (dir != null && found == null) {
            if (File(dir, "src/android/app/src/main/java").isDirectory) found = dir
            dir = dir.parentFile
        }
        checkNotNull(found) { "repository source root missing" }
    }
    private val ui = "src/android/app/src/main/java/com/rikkaminis/app/ui/"

    /** Length-preserving projection: comments/literals cannot satisfy code assertions. */
    private fun mask(text: String): String {
        val out = text.toCharArray()
        var i = 0
        while (i < text.length) {
            val start = i
            when {
                text.startsWith("//", i) -> { i = text.indexOf('\n', i).let { if (it < 0) text.length else it } }
                text.startsWith("/*", i) -> {
                    i += 2
                    var depth = 1
                    while (i < text.length && depth > 0) {
                        when {
                            text.startsWith("/*", i) -> { depth++; i += 2 }
                            text.startsWith("*/", i) -> { depth--; i += 2 }
                            else -> i++
                        }
                    }
                    check(depth == 0) { "unclosed comment" }
                }
                text.startsWith("\"\"\"", i) -> {
                    val end = text.indexOf("\"\"\"", i + 3)
                    check(end >= 0) { "unclosed raw string" }; i = end + 3
                }
                text[i] == '"' || text[i] == '\'' -> {
                    val quote = text[i++]
                    var closed = false
                    while (i < text.length) {
                        if (text[i] == '\\') i += 2
                        else if (text[i++] == quote) { closed = true; break }
                    }
                    check(closed) { "unclosed literal" }
                }
                else -> { i++; continue }
            }
            for (j in start until minOf(i, out.size)) if (out[j] != '\n') out[j] = ' '
        }
        return String(out)
    }
    private fun code(rel: String): String {
        val f = File(root, ui + rel)
        check(f.isFile) { "missing production file $rel" }
        return mask(f.readText())
    }
    private fun balanced(text: String, open: Int, left: Char, right: Char): Int {
        check(open >= 0 && text[open] == left) { "opening delimiter missing" }
        var depth = 0
        for (i in open until text.length) {
            if (text[i] == left) depth++
            if (text[i] == right) { depth--; if (depth == 0) return i }
        }
        error("unbalanced $left")
    }
    private fun function(rel: String, name: String): String {
        val c = code(rel)
        val m = Regex("fun\\s+(?:Modifier\\.)?${Regex.escape(name)}\\s*\\(").find(c)
        checkNotNull(m) { "missing function $name" }
        val p = c.indexOf('(', m.range.first)
        val endParams = balanced(c, p, '(', ')')
        val body = c.indexOf('{', endParams + 1)
        check(body >= 0) { "missing function body $name" }
        return c.substring(m.range.first, balanced(c, body, '{', '}') + 1)
    }
    private fun row(rel: String, anchor: String): String {
        val c = code(rel)
        val at = c.indexOf(anchor)
        check(at >= 0) { "missing row anchor $anchor" }
        val start = c.lastIndexOf("SettingsRow(", at)
        check(start >= 0)
        return c.substring(start, balanced(c, c.indexOf('(', start), '(', ')') + 1)
    }
    private fun menuContract(block: String, action: String) {
        assertTrue("menu opener must not execute the action", block.contains("onClick = { showMenu = true }"))
        assertTrue("menu must be anchored in a Box", block.contains("Box {"))
        assertTrue(block.contains("Icons.Default.MoreVert"))
        assertTrue(block.contains("MinisMenu("))
        assertTrue(block.contains("expanded = showMenu"))
        assertTrue("dismiss must only close", block.contains("onDismissRequest = { showMenu = false }"))
        assertTrue("select closes before old action", Regex("onClick\\s*=\\s*\\{\\s*showMenu = false\\s*${Regex.escape(action)}").containsMatchIn(block))
    }

    @Test fun `row default stays false and value null follows false`() {
        val base = code("settings/SettingsComponents.kt")
        assertTrue(base.contains("showChevron: Boolean = false"))
        assertTrue(base.contains("showChevron = showChevron ?: false"))
        assertTrue(base.contains("Modifier.clickable(onClick = onClick)"))
        assertTrue(base.contains("onClick = onClick,"))
    }
    @Test fun `home row is clickable without icon gap`() {
        val home = function("settings/SettingsScreen.kt", "SettingsItem")
        assertTrue(home.contains(".clickable(onClick = onClick)"))
        assertFalse(home.contains("KeyboardArrowRight"))
        assertEquals("only the leading icon-to-label spacer remains", 1, Regex("\\bSpacer\\(").findAll(home).count())
    }
    @Test fun `appearance navigation has no forced arrow`() {
        val r = row("settings/AppearanceScreen.kt", "onClick = onChatMenuClick")
        assertTrue(r.contains("showChevron = false"))
    }
    @Test fun `provider connection keeps its callback without forced arrow`() {
        val r = row("settings/ProviderDetailScreen.kt", "onClick = onConnectionClick")
        assertTrue(r.contains("showChevron = false"))
    }
    @Test fun `provider model retains outer tap and long press`() {
        val model = function("settings/ProviderDetailScreen.kt", "ProviderModelRow")
        assertTrue(model.contains(".combinedClickable("))
        assertTrue(model.contains("onClick = onClick"))
        assertTrue(model.contains("onLongClick = onLongClick"))
        assertTrue(model.contains("onClick = null"))
        assertTrue(model.contains("showChevron = false"))
        assertTrue(model.contains("minHeight = 72.dp"))
    }
    @Test fun `permission status keeps detail callback without forced arrow`() {
        val r = row("settings/OffloadPermissionScreen.kt", "onClick = onStatusRowClick")
        assertTrue(r.contains("showChevron = false"))
        assertTrue(r.contains("showDivider = onStatusRowClick == null && !systemReady"))
    }
    @Test fun `standalone entries retain navigation but no decoration`() {
        val group = function("settings/ModelGroupsScreen.kt", "AgentLoopEntryRow")
        val storage = function("settings/StorageManagementScreen.kt", "StorageOverviewRow")
        val mirror = function("sandbox/MirrorSettingsScreen.kt", "MirrorCategoryRow")
        for (r in listOf(group, storage, mirror)) {
            assertFalse(r.contains("KeyboardArrowRight")); assertTrue(r.contains("clickable(onClick = onClick)"))
        }
        assertTrue(mirror.contains("vm.selectMirror(context, suggestion.mirror)"))
        val rootfs = code("sandbox/RootfsManagementScreen.kt")
        assertFalse(rootfs.contains("KeyboardArrowRight"))
        assertTrue(rootfs.contains("clickableListItem(onClick = onBrowseFiles)"))
        val skill = code("settings/SkillsManagementScreen.kt")
        assertFalse(skill.contains("KeyboardArrowRight"))
        assertTrue(skill.contains("onFileClick(skill.id, relativePath)"))
    }
    @Test fun `storage l2s label uses the same unpadded resource binding as other rows`() {
        val section = function("settings/StorageManagementScreen.kt", "StorageInventorySection")
        val anchor = section.indexOf("R.string.storage_inventory_l2s,")
        assertTrue("the L2S reading must remain visible", anchor >= 0)
        val start = section.lastIndexOf("StorageOverviewRow(", anchor)
        assertTrue("the L2S label must use the shared overview row", start >= 0)
        val row = section.substring(start, balanced(section, section.indexOf('(', start), '(', ')') + 1)
        assertTrue(
            "labels align through the shared row, not spaces prepended to the resource",
            Regex("\\blabel\\s*=\\s*stringResource\\(").containsMatchIn(row),
        )
    }
    @Test fun `storage l2s subreading keeps parent scope status and review marker`() {
        val section = function("settings/StorageManagementScreen.kt", "StorageInventorySection")
        assertTrue(section.contains("if (reading.domain == StorageDomain.CONTAINER) {"))
        assertTrue(section.contains("inventory.l2sBacking?.let { l2s ->"))
        assertTrue(section.contains("value = domainValueLabel(context, l2s.status, l2s.bytes)"))
        assertTrue(section.contains("if (inventory.l2sNeedsReview()) {"))
        assertTrue(section.contains("R.string.storage_inventory_l2s_review"))
    }
    @Test fun `skill fallback still hosts separate toggle and row tap`() {
        val r = function("settings/SkillRowItem.kt", "SkillRowItem")
        assertFalse(r.contains("KeyboardArrowRight"))
        assertTrue(r.contains("Modifier.clickable(onClick = onClick)"))
        assertTrue(r.contains("onCheckedChange = onToggle"))
    }
    @Test fun `expansion pair and state description share the same boolean`() {
        val icon = function("settings/SettingsComponents.kt", "SettingsExpansionIndicator")
        assertTrue(icon.contains("if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore"))
        val semantics = function("settings/SettingsComponents.kt", "settingsExpansionState")
        assertTrue(semantics.contains("if (expanded) R.string.settings_state_expanded else R.string.settings_state_collapsed"))
        assertTrue(semantics.contains("stateDescription = description"))
        assertTrue(function("settings/SettingsComponents.kt", "SettingsRow").contains("modifier = modifier"))
    }
    @Test fun `auto backup expansion is wired to its state and click`() {
        val r = row("settings/BackupSettingsScreen.kt", "onClick = { autoBackupsExpanded = !autoBackupsExpanded }")
        assertTrue(r.contains("Modifier.settingsExpansionState(autoBackupsExpanded)"))
        assertTrue(r.contains("SettingsExpansionIndicator(expanded = autoBackupsExpanded)"))
        assertTrue(code("settings/BackupSettingsScreen.kt").contains("if (autoBackupsExpanded) {"))
    }
    @Test fun `snapshot expansion is wired to its state and click`() {
        val r = row("settings/BackupSettingsScreen.kt", "onClick = { snapshotsExpanded = !snapshotsExpanded }")
        assertTrue(r.contains("Modifier.settingsExpansionState(snapshotsExpanded)"))
        assertTrue(r.contains("SettingsExpansionIndicator(expanded = snapshotsExpanded)"))
        assertTrue(code("settings/BackupSettingsScreen.kt").contains("if (snapshotsExpanded) {"))
    }
    @Test fun `model usage expansion is wired to its state and click`() {
        val r = function("settings/UsageStatsScreen.kt", "ExpandableModelRow")
        assertTrue(r.contains(".settingsExpansionState(expanded)"))
        assertTrue(r.contains(".clickable { expanded = !expanded }"))
        assertTrue(r.contains("SettingsExpansionIndicator(expanded = expanded)"))
        assertTrue(r.contains("AnimatedVisibility(visible = expanded)"))
    }
    @Test fun `thinking builtins expansion uses same component`() {
        val r = row("settings/ThinkingRulesSection.kt", "onClick = { defaultsExpanded = !defaultsExpanded }")
        assertTrue(r.contains("Modifier.settingsExpansionState(defaultsExpanded)"))
        assertTrue(r.contains("SettingsExpansionIndicator(expanded = defaultsExpanded)"))
    }
    @Test fun `agent loop removes pins only after menu selection`() {
        val screen = code("settings/AgentLoopModelsScreen.kt")
        val r = function("settings/AgentLoopModelsScreen.kt", "AgentLoopRow")
        menuContract(r, "onRemove()")
        assertFalse(r.contains("Icons.Default.Close"))
        assertFalse(r.contains("onClick = onRemove"))
        assertTrue(r.contains("R.string.agent_loop_section_remove"))
        assertTrue(r.contains("Modifier.size(36.dp)"))
        assertTrue(r.contains(".then(reorderModifier)"))
        assertTrue(r.contains(".then(accessibilityModifier)"))
        assertTrue(screen.contains("onRemove = { providerRepository.removeAgentLoopGroup(group.id) }"))
        assertTrue(screen.contains("onRemove = { providerRepository.removeAgentLoopEntry(entry.id) }"))
        assertEquals(2, Regex("longPressReorder\\(isDragging\\)").findAll(screen).count())
        assertEquals(2, Regex("Modifier\\.reorderAccessibilityActions\\(").findAll(screen).count())
        assertFalse(screen.contains("providerRepository.delete"))
    }
    @Test fun `stale group menu keeps direct removal while normal member retains confirmation`() {
        val c = code("settings/ModelGroupDetailScreen.kt")
        val stale = c.substringAfter("if (entry == null) {").substringBefore("} else {")
        menuContract(stale, "val newIds = memberIds.toMutableList().apply { remove(entryId) }")
        assertTrue(stale.contains("providerRepository.updateGroup(currentGroup().copy(memberEntryIds = newIds.toMutableList()))"))
        assertFalse(stale.contains("Icons.Default.Delete"))
        assertTrue(c.contains("entryToRemove = entryId"))
        assertTrue(c.contains("onDismissRequest = { entryToRemove = null }"))
    }
    @Test fun `environment menu preserves reveal copy and original confirmation`() {
        val c = code("settings/EnvironmentVariablesScreen.kt")
        val r = function("settings/EnvironmentVariablesScreen.kt", "EnvVarListRow")
        menuContract(r, "onDelete()")
        assertTrue(r.contains("remember(entry.id)"))
        assertTrue(r.contains("IconButton(onClick = onToggleVisible)"))
        assertTrue(r.contains("IconButton(onClick = onCopy)"))
        assertTrue(r.contains("onClick = onEdit"))
        assertTrue(c.contains("onDelete = { deleteEntryId = entry.id }"))
        assertTrue(c.contains("onDismissRequest = { deleteEntryId = null }"))
        assertTrue(c.contains("envVarRepository.delete(id)"))
        assertFalse(r.contains("envVarRepository.delete"))
    }
    @Test fun `locked thinking rules never expose a deletion menu`() {
        val r = function("settings/ThinkingRulesSection.kt", "ThinkingRuleRow")
        assertTrue(r.contains("if (!locked && onDelete != null) {"))
        menuContract(r, "onDelete()")
        assertFalse(r.contains("Modifier.clickable(onClick = onDelete)"))
        val c = code("settings/ThinkingRulesSection.kt")
        val builtin = c.substringAfter("if (defaultsExpanded) {").substringBefore("R.string.thinking_rules_add_rule")
        assertTrue(builtin.contains("locked = true"))
        assertFalse(builtin.contains("onDelete ="))
    }
    @Test fun `functional direction controls remain outside the cleanup`() {
        val browser = code("browser/BrowserSheet.kt")
        assertTrue(browser.contains("Icons.AutoMirrored.Filled.ArrowBack"))
        assertTrue(browser.contains("goBack()"))
        assertTrue(browser.contains("goForward()"))
        val files = code("sandbox/FileBrowserScreen.kt")
        assertTrue(files.contains("Icons.AutoMirrored.Filled.KeyboardArrowRight"))
        assertTrue(code("settings/ConfigConfirmDialog.kt").contains("Icons.AutoMirrored.Filled.ArrowForward"))
    }
    @Test fun `settings resources cover every repository language`() {
        val res = File(root, "src/android/app/src/main/res")
        val langs = res.listFiles()!!.filter { File(it, "strings.xml").isFile }
        assertEquals(7, langs.size)
        val keys = setOf("settings_action_more_options", "settings_state_expanded", "settings_state_collapsed")
        for (lang in langs) {
            val f = File(lang, "strings_settings_actions_1204.xml")
            assertTrue("missing locale ${lang.name}", f.isFile)
            assertEquals(keys, Regex("name=\"([^\"]+)\"").findAll(f.readText()).map { it.groupValues[1] }.toSet())
        }
    }
}
