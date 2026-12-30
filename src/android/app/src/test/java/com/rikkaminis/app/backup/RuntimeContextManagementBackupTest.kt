package com.rikkaminis.app.backup

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.rikkaminis.app.config.ConfigRegistry
import com.rikkaminis.app.config.FakeSharedPreferences
import com.rikkaminis.app.config.runtimeContextManagementFields
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs as Limits
import com.rikkaminis.app.data.repository.ProviderRepository
import java.io.StringWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real backup entry points and registered policy fields, with storage adapters in memory. */
class RuntimeContextManagementBackupTest {
    private class PrefsContext(private val prefs: SharedPreferences) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    }

    @Test fun stringAndStreamingBackupsRestoreAllFalseAndOldBackupsPreserveThem() = runBlocking {
        val store = RestoreTestStore()
        store.repo.awaitConfigLoaded()
        val loadScope = ProviderRepository::class.java.getDeclaredField("loadScope").apply { isAccessible = true }
            .get(store.repo) as CoroutineScope
        loadScope.coroutineContext[Job]!!.children.forEach { it.join() }
        try {
            val source = FakeSharedPreferences()
            val sourceContext = PrefsContext(source)
            Limits.prime(sourceContext)
            Limits.save(sourceContext,
                autoContextOffloadEnabled = false, autoCompactEnabled = false, autoContextTrimEnabled = false,
            )
            val documents = withRegistry(source) {
                val text = ConfigBackup.export(store.repo, includeSecrets = false)
                val writer = StringWriter()
                assertEquals(0, ConfigBackup.exportToWriter(store.repo, includeSecrets = false, writer = writer))
                listOf(text, writer.toString())
            }
            for (document in documents) {
                val fields = JSONObject(document).getJSONObject("fields")
                assertEquals(3, fields.length())
                fields.keys().forEach { assertEquals("false", fields.getString(it)) }
                val restored = FakeSharedPreferences()
                val restoredContext = PrefsContext(restored)
                Limits.prime(restoredContext)
                assertTrue(Limits.autoContextOffloadEnabled())
                assertTrue(Limits.autoCompactEnabled())
                assertTrue(Limits.autoContextTrimEnabled())
                withRegistry(restored) {
                    val report = ConfigBackup.import(store.repo, document)
                    assertNull(report.fatal)
                    assertEquals(3, report.fieldsApplied)
                    assertTrue(report.skipped.toString(), report.skipped.isEmpty())
                    assertFalse(Limits.autoContextOffloadEnabled())
                    assertFalse(Limits.autoCompactEnabled())
                    assertFalse(Limits.autoContextTrimEnabled())
                    val oldReport = ConfigBackup.import(store.repo, restoreDocument())
                    assertNull(oldReport.fatal)
                    assertEquals(0, oldReport.fieldsApplied)
                }
                Limits.prime(PrefsContext(restored.cloneHandle()))
                assertFalse(Limits.autoContextOffloadEnabled())
                assertFalse(Limits.autoCompactEnabled())
                assertFalse(Limits.autoContextTrimEnabled())
            }
        } finally {
            store.flush()
            Limits.prime(PrefsContext(FakeSharedPreferences()))
        }
    }

    private suspend fun <T> withRegistry(prefs: SharedPreferences, block: suspend () -> T): T {
        val constructor = ConfigRegistry::class.java.getDeclaredConstructor().apply { isAccessible = true }
        val registry = constructor.newInstance().also { r -> runtimeContextManagementFields(prefs).forEach(r::register) }
        val singleton = ConfigRegistry::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
        val previous = singleton.get(null)
        singleton.set(null, registry)
        return try { block() } finally { singleton.set(null, previous) }
    }
}
