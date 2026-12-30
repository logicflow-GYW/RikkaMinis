package com.rikkaminis.app.debug

import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ContextPauseStatusTest {
    @Test fun `only pending automatic waits defer the user action`() {
        for (reason in listOf("rate_wait_1234", "rate_manual_1234", "rate_wait_0", "rate_wait_x", "run_budget_turn_limit")) {
            val expected = reason != "rate_wait_1234"
            assertEquals(expected, pausedPromptResult(reason).requiresUserAction)
            assertEquals(expected, JSONObject().putContextPauseStatus(reason).getBoolean("requiresUserAction"))
        }
    }

    @Test fun `inactive status names durable pause and required action`() {
        val result = JSONObject().put("sessionId", "s1").put("isRunning", false)
        assertSame(result, result.putContextPauseStatus("image_budget"))
        assertFalse(result.getBoolean("isRunning"))
        assertEquals("s1", result.getString("sessionId"))
        assertEquals("Paused", result.getString("status"))
        assertEquals("image_budget", result.getString("pauseReason"))
        assertTrue(result.getBoolean("requiresUserAction"))
    }

    @Test fun `no durable pause preserves existing status response`() {
        val result = JSONObject().put("isRunning", true)
        result.putContextPauseStatus(null)
        assertTrue(result.getBoolean("isRunning"))
        assertFalse(result.has("status"))
        assertFalse(result.has("pauseReason"))
        assertFalse(result.has("requiresUserAction"))
    }

    @Test fun `active request preparation does not require user action`() {
        val result = JSONObject().put("sessionId", "s-active").put("isRunning", true)
        result.putContextPauseStatus("preparing_request")
        assertTrue(result.getBoolean("isRunning"))
        assertFalse(result.has("status"))
        assertFalse(result.has("pauseReason"))
        assertFalse(result.has("requiresUserAction"))
    }

    @Test fun `abandoned request preparation after cold restart needs user action`() {
        val result = JSONObject().put("sessionId", "s-cold").put("isRunning", false)
        result.putContextPauseStatus("preparing_request")
        assertFalse(result.getBoolean("isRunning"))
        assertEquals("Paused", result.getString("status"))
        assertEquals("preparing_request", result.getString("pauseReason"))
        assertTrue(result.getBoolean("requiresUserAction"))
    }

    @Test fun `status queries durable pause without creating a view model`() {
        val path = "src/android/app/src/main/java/com/rikkaminis/app/debug/ChatMutationMethods.kt"
        var root: File? = File(".").absoluteFile
        while (root != null && !File(root, path).isFile) root = root.parentFile
        val source = File(requireNotNull(root), path).readText()
        val body = source.substringAfter("suspend fun status(").substringBefore("suspend fun cancel(")
        fun wired(text: String) = text.contains("app.chatRepository.execution?.pause(sessionId)") &&
            text.contains("putContextPauseStatus(pause?.reason)") &&
            !text.contains("HeadlessChatRunner.viewModel") && !text.contains("ViewModelProvider")
        assertTrue(wired(body))
        assertFalse(wired(body.replace("app.chatRepository.execution?.pause(sessionId)", "null")))
        assertFalse(wired(body.replace("putContextPauseStatus(pause?.reason)", "putContextPauseStatus(null)")))
    }
}
