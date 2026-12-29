package com.rikkaminis.app.sandbox.offload

import com.rikkaminis.app.sandbox.NativeOffloadRequest
import com.rikkaminis.app.speech.TextToSpeechManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SpeakOffloadIdleTest {
    private fun SpeakOffloadHandler.runCommand(vararg args: String) = handle(
        NativeOffloadRequest(1, listOf("android-speak", *args), emptyMap(), "/"),
    )

    @Test
    fun registrationHelpInvalidInputAndColdStopNeverCreateAnEngine() {
        var starts = 0
        val handler = SpeakOffloadHandler { starts++; TextToSpeechManager() }
        assertEquals(0, starts)
        assertEquals(0, handler.runCommand("--help").exitCode)
        assertEquals(2, handler.runCommand().exitCode)
        assertEquals(2, handler.runCommand("speak", "  ").exitCode)
        for (command in listOf("stop", "--stop")) {
            val result = handler.runCommand(command)
            assertEquals(0, result.exitCode)
            assertEquals("stopped", JSONObject(result.output).getString("status"))
        }
        assertEquals(0, starts)
    }

    @Test
    fun coldSpeakStartsOnceAndUnavailableEngineIsNotReportedAsSpeaking() {
        var starts = 0
        // No Android engine on the JVM: exercise the real bounded wait and error path.
        val handler = SpeakOffloadHandler { starts++; TextToSpeechManager() }
        val result = handler.runCommand("speak", "hello")
        assertEquals(1, starts)
        assertEquals(1, result.exitCode)
        assertEquals("tts_unavailable", JSONObject(result.output).getString("error"))
        val status = JSONObject(handler.runCommand("--status").output)
        assertFalse(status.getBoolean("ready"))
        assertFalse(status.getBoolean("speaking"))
        assertEquals(0, status.getJSONArray("available_engines").length())
        assertEquals(1, starts)
    }
}
