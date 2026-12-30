package com.rikkaminis.app.config

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs as Limits
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Drives the actual ConfigBuiltins runtime registration and the backup value codec. */
class RuntimeContextManagementFieldsTest {
    private class PrefsContext(private val store: SharedPreferences) : ContextWrapper(null) {
        private val otherStores = mutableMapOf<String, SharedPreferences>()
        override fun getApplicationContext(): Context = this
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            if (name == "minis_runtime_limits_prefs") store
            else otherStores.getOrPut(name) { FakeSharedPreferences() }
    }

    private fun registry(prefs: SharedPreferences): ConfigRegistry {
        val ctor = ConfigRegistry::class.java.getDeclaredConstructor().apply { isAccessible = true }
        return ctor.newInstance().also { r -> ConfigBuiltins.registerRuntime(r, PrefsContext(prefs)) }
    }

    private val paths = listOf(
        "runtime.autoContextOffloadEnabled", "runtime.autoCompactEnabled", "runtime.autoContextTrimEnabled",
    )

    @After fun restoreDefaults() {
        Limits.prime(PrefsContext(FakeSharedPreferences()))
    }

    @Test fun missingKeysDefaultToTrueInTheCacheAndRegistry() {
        val prefs = FakeSharedPreferences()
        Limits.prime(PrefsContext(prefs))
        assertTrue(Limits.autoContextOffloadEnabled())
        assertTrue(Limits.autoCompactEnabled())
        assertTrue(Limits.autoContextTrimEnabled())
        assertEquals(paths.sorted(), registry(prefs).allVisibleFieldPaths().filter { it in paths })
        paths.forEach { assertEquals(ConfigValue.Bool(true), registry(prefs).resolveField(it)!!.read()) }
    }

    @Test fun allEightCombinationsSurviveReloadAndSingleKeySavesDoNotOverwritePeers() {
        for (mask in 0..7) {
            val prefs = FakeSharedPreferences()
            val context = PrefsContext(prefs)
            val expected = listOf(mask and 1 != 0, mask and 2 != 0, mask and 4 != 0)
            Limits.prime(context)
            Limits.saveAutoContextOffloadEnabled(context, expected[0])
            Limits.saveAutoCompactEnabled(context, expected[1])
            Limits.saveAutoContextTrimEnabled(context, expected[2])
            Limits.prime(PrefsContext(prefs.cloneHandle()))
            assertEquals("mask=$mask", expected, listOf(
                Limits.autoContextOffloadEnabled(), Limits.autoCompactEnabled(), Limits.autoContextTrimEnabled(),
            ))
            assertEquals(expected, paths.map { (registry(prefs).resolveField(it)!!.read() as ConfigValue.Bool).value })
        }
    }

    @Test fun registryWritesUpdateTheCacheWithoutPassivePreferenceCallbacks() {
        val prefs = FakeSharedPreferences()
        Limits.prime(PrefsContext(prefs))
        val r = registry(prefs)
        r.resolveField(paths[0])!!.write(ConfigValue.Bool(false))
        assertFalse(Limits.autoContextOffloadEnabled())
        assertTrue(Limits.autoCompactEnabled())
        assertTrue(Limits.autoContextTrimEnabled())
        r.resolveField(paths[1])!!.write(ConfigValue.Bool(false))
        r.resolveField(paths[2])!!.write(ConfigValue.Bool(false))
        assertFalse(Limits.autoCompactEnabled())
        assertFalse(Limits.autoContextTrimEnabled())
    }

    @Test fun activeDeliveryReadsTheWritersHandleWhenTheConsumersHandleIsStale() {
        val staleConsumer = FakeSharedPreferences()
        val writer = staleConsumer.cloneHandle()
        Limits.prime(PrefsContext(staleConsumer))
        registry(writer).resolveField(paths[0])!!.write(ConfigValue.Bool(false))
        assertFalse(Limits.autoContextOffloadEnabled())
        assertTrue(staleConsumer.getBoolean("autoContextOffloadEnabled", true))
        assertFalse(writer.getBoolean("autoContextOffloadEnabled", true))
    }

    @Test fun activeDeliveryDoesNotReloadUnrelatedValuesFromAStaleWritersHandle() {
        val consumer = FakeSharedPreferences()
        val staleWriter = consumer.cloneHandle()
        val context = PrefsContext(consumer)
        Limits.prime(context)
        // Use an in-range value: save() intentionally clamps below TURNS_MIN.
        val turnLimit = Limits.TURNS_MIN + 17
        Limits.save(context, maxTurns = turnLimit,
            autoContextOffloadEnabled = false, autoCompactEnabled = false, autoContextTrimEnabled = false,
        )
        registry(staleWriter).resolveField(paths[0])!!.write(ConfigValue.Bool(true))
        assertTrue(Limits.autoContextOffloadEnabled())
        assertFalse(Limits.autoCompactEnabled())
        assertFalse(Limits.autoContextTrimEnabled())
        assertEquals(turnLimit, Limits.maxTurns())
    }

    @Test fun registryBackupCodecPreservesFalseAndAnOldBackupLeavesAbsentKeysUntouched() {
        val original = FakeSharedPreferences()
        Limits.prime(PrefsContext(original))
        val source = registry(original)
        paths.forEach { source.resolveField(it)!!.write(ConfigValue.Bool(false)) }
        // ConfigBackup exports JSON strings per visible registry field, then decodes on restore.
        val exported = source.allVisibleFieldPaths().filter { it in paths }.associateWith { source.resolveField(it)!!.read().jsonString() }
        assertEquals(listOf("false", "false", "false"), paths.map { exported[it] })
        val restored = FakeSharedPreferences()
        val destination = registry(restored)
        exported.forEach { (path, raw) -> destination.resolveField(path)!!.write(requireNotNull(ConfigValue.decode(raw))) }
        Limits.prime(PrefsContext(restored))
        assertEquals(listOf(false, false, false), paths.map { (destination.resolveField(it)!!.read() as ConfigValue.Bool).value })
        // Old backups contain no entries for these paths; no writer is invoked.
        val oldBackup = emptyMap<String, String>()
        oldBackup.forEach { (path, raw) -> destination.resolveField(path)!!.write(requireNotNull(ConfigValue.decode(raw))) }
        Limits.prime(PrefsContext(restored.cloneHandle()))
        assertFalse(Limits.autoContextOffloadEnabled())
        assertFalse(Limits.autoCompactEnabled())
        assertFalse(Limits.autoContextTrimEnabled())
    }

    @Test fun defaultRestorationUsesTheSameThreeConstantsAsTheDataLayer() {
        val prefs = FakeSharedPreferences(mapOf(
            "autoContextOffloadEnabled" to false, "autoCompactEnabled" to false, "autoContextTrimEnabled" to false,
        ))
        val context = PrefsContext(prefs)
        Limits.prime(context)
        Limits.save(context,
            autoContextOffloadEnabled = Limits.DEFAULT_AUTO_CONTEXT_OFFLOAD_ENABLED,
            autoCompactEnabled = Limits.DEFAULT_AUTO_COMPACT_ENABLED,
            autoContextTrimEnabled = Limits.DEFAULT_AUTO_CONTEXT_TRIM_ENABLED,
        )
        assertEquals(listOf(true, true, true), paths.map { (registry(prefs).resolveField(it)!!.read() as ConfigValue.Bool).value })
    }
}
