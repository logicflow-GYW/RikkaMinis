package com.rikkaminis.app.speech

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

/** Use the actual manager with the unit-test SDK's unavailable system recognizer. */
class SpeechRecognitionFirstUseTest {
    private val manager = SpeechRecognitionManager

    private class App : ContextWrapper(null) {
        var opens = 0
        var reads = 0
        override fun getApplicationContext(): Context = this

        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
            assertEquals("speech_recognition", name)
            opens++
            return Proxy.newProxyInstance(
                javaClass.classLoader, arrayOf(SharedPreferences::class.java),
            ) { _, method, args ->
                check(method.name == "getString") { "Unexpected preference write or lookup: $method" }
                reads++
                when (args[0]) {
                    "engineId" -> "provider"
                    "locale" -> "ja-JP"
                    else -> error("Unknown preference ${args[0]}")
                }
            } as SharedPreferences
        }
    }

    private val app = App()

    // The singleton can hold fake engines left by SpeechActiveEngineTest.
    @Before fun setUp() {
        manager.shutdown()
        manager.init(app)
    }

    @After fun tearDown() = manager.shutdown()

    @Test fun initIdleObserversAndTeardownDoNotOpenPreferencesOrBuildEngines() {
        manager.init(app)
        assertEquals(RecognitionState.IDLE, manager.state.value)
        assertEquals("", manager.recognizedText.value)
        assertTrue(manager.audioLevels.value.all { it == 0f })
        manager.stopRecording()
        manager.cancelRecording()
        val engines = manager.javaClass.getDeclaredField("engines").apply { isAccessible = true }
        assertTrue((engines.get(manager) as List<*>).isEmpty())
        manager.shutdown()
        assertEquals(0, app.opens)
        assertTrue(manager.availableEngines().isEmpty())
    }

    @Test fun settingsRestoreOnceAndKeepUnavailableSavedSelection() {
        assertEquals("ja-JP", manager.locale.value.toLanguageTag())
        assertEquals("provider", manager.selectedEngineId.value)
        val engines = manager.availableEngines()
        assertEquals(listOf("system", "provider"), engines.map { it.id })
        assertFalse(manager.isAvailable.value)
        assertTrue(manager.supportedLocales.value.isEmpty())
        manager.selectEngine("provider")
        manager.selectLocale(java.util.Locale.JAPAN)
        manager.refreshAvailability()
        manager.refreshSupportedLocales()
        manager.init(app)
        assertSame(engines.last(), manager.availableEngines().last())
        assertEquals(1, app.opens)
        assertEquals(2, app.reads)
    }

    @Test fun recordingWithoutPriorSettingsAccessRestoresBeforeReportingNoService() {
        val errors = mutableListOf<RecognitionError>()
        manager.startRecording({ _, _ -> error("no microphone expected") }) { error, _ ->
            assertEquals(2, app.reads)
            errors.add(error)
        }
        assertEquals(listOf(RecognitionError.OEM_NO_SERVICE), errors)
        assertEquals(RecognitionState.IDLE, manager.state.value)
        assertEquals(1, app.opens)
    }

    @Test fun eachCapabilityEntryCanBeFirstAndShutdownAllowsFreshRegistration() {
        val queries = listOf<() -> Unit>(
            { manager.isAvailable.value }, { manager.supportedLocales.value },
            { manager.selectedEngineId.value }, { manager.availableEngines() },
            { manager.refreshAvailability() }, { manager.refreshSupportedLocales() },
            { manager.selectEngine("provider") }, { manager.selectLocale(java.util.Locale.JAPAN) },
        )
        queries.forEachIndexed { index, query ->
            manager.init(app)
            assertEquals(index, app.opens)
            query()
            assertEquals(index + 1, app.opens)
            manager.shutdown()
        }
    }
}
