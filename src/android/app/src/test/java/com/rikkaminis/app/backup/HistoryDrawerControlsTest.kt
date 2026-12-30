package com.rikkaminis.app.backup

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.rikkaminis.app.config.ChatMenuPrefs
import com.rikkaminis.app.config.ConfigBuiltins
import com.rikkaminis.app.config.ConfigRegistry
import com.rikkaminis.app.config.ConfigValue
import com.rikkaminis.app.config.FakeSharedPreferences
import com.rikkaminis.app.ui.chat.ChatActionState
import java.io.StringWriter
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryDrawerControlsTest {
    private val tasksPath = "appearance.drawerHeader.tasks"
    private val searchPath = "appearance.drawerHeader.search"

    @Test
    fun defaultsAndAllFourCombinationsSurviveReloadWithoutChangingExistingMenus() {
        assertButtons(FakeSharedPreferences(), tasks = true, search = true)
        val prefs = FakeSharedPreferences()
        ChatMenuPrefs.writeOrder(prefs, listOf(ChatMenuPrefs.EXPORT, ChatMenuPrefs.TERMINAL))
        ChatMenuPrefs.writePinOrder(prefs, listOf(ChatMenuPrefs.SETTINGS, ChatMenuPrefs.BROWSER))
        ChatMenuPrefs.writeAttachOrder(prefs, listOf("attach_add_file", "attach_take_photo"))
        ChatMenuPrefs.setVisible(prefs, ChatMenuPrefs.EXPORT, true)
        ChatMenuPrefs.setPinned(prefs, ChatMenuPrefs.BROWSER, true)
        ChatMenuPrefs.setTopBarInputHistoryVisible(prefs, true)
        ChatMenuPrefs.setComposerModelPickerVisible(prefs, false)
        val original = prefs.all
        val before = ChatActionState(prefs)
        assertButtons(prefs, tasks = true, search = true)

        for (tasks in listOf(false, true)) {
            for (search in listOf(false, true)) {
                ChatMenuPrefs.setDrawerHeaderTasksVisible(prefs, tasks)
                ChatMenuPrefs.setDrawerHeaderSearchVisible(prefs, search)
                val reloaded = prefs.cloneHandle()
                assertButtons(reloaded, tasks, search)
                assertEquals(original + mapOf(
                    "chatMenu.drawerHeader.tasks.visible" to tasks,
                    "chatMenu.drawerHeader.search.visible" to search,
                ), reloaded.all)
                val after = ChatActionState(reloaded)
                assertEquals(before.menuOrder, after.menuOrder)
                assertEquals(before.footerOrder, after.footerOrder)
                assertEquals(before.visibleAttachOrder, after.visibleAttachOrder)
                assertEquals(before.topBarInputHistoryVisible, after.topBarInputHistoryVisible)
                assertEquals(before.composerModelPickerVisible, after.composerModelPickerVisible)
            }
        }
    }

    @Test
    fun externalConfigWritesAndSettingsUseTheSameIndependentBooleans() {
        val prefs = FakeSharedPreferences()
        val registry = chatRegistry(prefs)
        val tasks = requireNotNull(registry.resolveField(tasksPath))
        val search = requireNotNull(registry.resolveField(searchPath))
        assertEquals(ConfigValue.Bool(true), tasks.read())
        assertEquals(ConfigValue.Bool(true), search.read())
        tasks.write(ConfigValue.Bool(false))
        assertButtons(prefs, tasks = false, search = true)
        search.write(ConfigValue.Bool(false))
        assertButtons(prefs, tasks = false, search = false)
        ChatMenuPrefs.setDrawerHeaderTasksVisible(prefs, true)
        assertEquals(ConfigValue.Bool(true), tasks.read())
        assertEquals(ConfigValue.Bool(false), search.read())
    }

    @Test
    fun backupRestoresBothButtonsAndOlderBackupsLeaveMissingFieldsAlone() = runBlocking {
        val store = RestoreTestStore()
        store.repo.awaitConfigLoaded()
        val prefs = FakeSharedPreferences()
        val singleton = ConfigRegistry::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
        val previous = singleton.get(null)
        singleton.set(null, chatRegistry(prefs))
        try {
            ChatMenuPrefs.setDrawerHeaderTasksVisible(prefs, false)
            val writer = StringWriter()
            ConfigBackup.exportToWriter(store.repo, includeSecrets = false, writer = writer)
            val document = JSONObject(writer.toString())
            val fields = document.getJSONObject("fields")
            assertEquals("false", fields.getString(tasksPath))
            assertEquals("true", fields.getString(searchPath))

            ChatMenuPrefs.setDrawerHeaderTasksVisible(prefs, true)
            ChatMenuPrefs.setDrawerHeaderSearchVisible(prefs, false)
            val report = ConfigBackup.import(store.repo, document.toString())
            assertNull(report.fatal)
            assertTrue(report.skipped.toString(), report.skipped.isEmpty())
            assertButtons(prefs.cloneHandle(), tasks = false, search = true)

            fields.remove(tasksPath)
            fields.remove(searchPath)
            ChatMenuPrefs.setDrawerHeaderSearchVisible(prefs, false)
            val legacy = ConfigBackup.import(store.repo, document.toString())
            assertNull(legacy.fatal)
            assertEquals(report.fieldsApplied - 2, legacy.fieldsApplied)
            assertButtons(prefs.cloneHandle(), tasks = false, search = false)
        } finally {
            singleton.set(null, previous)
            store.flush()
        }
    }

    private fun assertButtons(prefs: SharedPreferences, tasks: Boolean, search: Boolean) {
        val state = ChatActionState(prefs)
        assertEquals(tasks, state.drawerHeaderTasksVisible)
        assertEquals(search, state.drawerHeaderSearchVisible)
    }

    private fun chatRegistry(prefs: SharedPreferences): ConfigRegistry {
        val context = object : ContextWrapper(null) {
            private val stores = mutableMapOf("appearance_prefs" to prefs)
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                stores.getOrPut(name) { FakeSharedPreferences() }
        }
        val constructor = ConfigRegistry::class.java.getDeclaredConstructor().apply { isAccessible = true }
        return constructor.newInstance().also { ConfigBuiltins.registerChat(it, context) }
    }
}
