package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.sandbox.ExecutionCoordinator.CommandResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FE-5 route B tests for the tool-execution layer extracted from
 * ChatViewModel (ChatToolExecutors.kt / ChatShellExecution.kt).
 *
 * JVM-testable surface: wrapForBash wire format, linuxPathToMinisURL, and
 * the streamed-line display buffer. The sub-agent loop these tests used to
 * cover is gone — dispatch is a real session now (see
 * `executeSpawnAgentTool`); the Android-bound executors (browser, shell
 * coordinator, persistBrowserArtifact) are covered by CI's full suite.
 */
class ChatToolExecutorsTest {

    // ── wrapForBash ───────────────────────────────────────────────

    @Test
    fun `wrapForBash marks only a missing interpreter before the script`() {
        val w = wrapForBash("echo hi", "unique")
        assertTrue(w.startsWith("( command -v bash >/dev/null 2>&1 || { echo 'unique'; exit 119; }; "))
        assertTrue(w.contains("| base64 -d > /tmp/.minis-exec-\$\$.sh"))
        assertTrue(w.endsWith("exit " + '$' + "rc )"))
    }

    @Test
    fun `wrapForBash encodes script with guaranteed trailing newline`() {
        val w = wrapForBash("echo hi", "unique")
        // decoded payload must end with newline — base64 of "echo hi\n"
        val expected = android.util.Base64.encodeToString(
            "echo hi\n".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        assertTrue(w.contains("printf %s '$expected'"))
    }

    @Test
    fun `wrapForBash keeps already-newlined script unchanged payload`() {
        val w = wrapForBash("echo hi\n", "unique")
        val expected = android.util.Base64.encodeToString(
            "echo hi\n".toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
        assertTrue(w.contains("'$expected'"))
    }

    @Test fun `script exit 119 and ambiguous outcomes never cause a replay`() = runBlocking {
        for (first in listOf(
            CommandResult("done", 119, 1), CommandResult("", 30464, 1),
            CommandResult("other", 119, 1), CommandResult("unique", 118, 1),
            CommandResult("unique", 119, 1, truncated = true),
            CommandResult("unique", 119, 1, outcomeKnown = false),
        )) {
            var calls = 0
            val result = runWithBashRecovery("unique", first, { calls++; first }) { error("unexpected restore") }
            assertEquals(0, calls)
            assertEquals(first, result)
        }
    }

    @Test fun `missing interpreter can recover once before script starts`() = runBlocking {
        var calls = 0
        val result = runWithBashRecovery("unique", CommandResult("unique\n(exit code: 30464)", 30464, 1), {
            calls++
            CommandResult("once", 119, 1)
        }) { true }
        assertEquals(1, calls)
        assertEquals("once", result.output)
        assertEquals(119, result.exitCode)
    }

    @Test fun `missing interpreter with coordinator exit trailer still recovers`() = runBlocking {
        var calls = 0
        val result = runWithBashRecovery("unique", CommandResult("unique\n(exit code: 119)", 119, 1), {
            calls++
            CommandResult("once", 0, 1)
        }) { true }
        assertEquals(1, calls)
        assertEquals("once", result.output)
        assertTrue(isBashMissingOutput("unique\n(exit code: 119)", "unique"))
        assertTrue(!isBashMissingOutput("unique\nreal script output", "unique"))
        assertTrue(!isBashMissingOutput("unique\n(exit code: 119)\nextra", "unique"))
    }

    @Test fun `failed restore reports missing bash even with an exit trailer`() = runBlocking {
        val first = CommandResult("unique\n(exit code: 119)", 119, 1)
        val result = runWithBashRecovery("unique", first, { first }) { false }
        assertEquals("Bash unavailable; script not started", result.output)
        assertEquals(119, result.exitCode)
    }

    // ── linuxPathToMinisURL ───────────────────────────────────────

    @Test
    fun `browser path maps to minis url`() {
        assertEquals("minis://browser/s.jpg", linuxPathToMinisURL("/var/minis/browser/s.jpg"))
    }

    @Test
    fun `non-minis path returns null and namespaces are preserved`() {
        assertNull(linuxPathToMinisURL("/tmp/x"))
        assertNull(linuxPathToMinisURL("/var/minis/"))
        assertEquals("minis://workspace/f.txt", linuxPathToMinisURL("/var/minis/workspace/f.txt"))
        assertEquals("minis://browser/s.jpg", linuxPathToMinisURL("/var/minis/browser/s.jpg"))
    }

    // ── streamedLinesForDisplay (per-tool accumulation + 50-line window) ──

    @Test
    fun `display buffer accumulates and trims to last 50 lines`() {
        val key = "test-${System.nanoTime()}"
        resetDisplayBuffer(key)
        var last: String? = null
        for (i in 1..60) {
            last = streamedLinesForDisplay("line$i", key)
        }
        assertEquals(50, last!!.lines().size)
        assertEquals("line60", last.lines().last())
        resetDisplayBuffer(key)
    }

    @Test
    fun `display buffer resets between tools`() {
        val key = "test-${System.nanoTime()}"
        resetDisplayBuffer(key)
        streamedLinesForDisplay("a", key)
        resetDisplayBuffer(key)
        val out = streamedLinesForDisplay("b", key)
        assertEquals("b", out)
        resetDisplayBuffer(key)
    }

    @Test
    fun `partial line replaces the previous fragment instead of appending`() {
        val key = "test-${System.nanoTime()}"
        resetDisplayBuffer(key)
        streamedLinesForDisplay("b12: in_progress No", key, isPartial = true)
        // Still the same line growing — one row, not two.
        assertEquals("b12: in_progress No", streamedLinesForDisplay("b12: in_progress No", key, isPartial = true))
        val out = streamedLinesForDisplay("b12: in_progress None", key, isPartial = false)
        assertEquals("b12: in_progress None", out)
        resetDisplayBuffer(key)
    }

    @Test
    fun `partial fragment is superseded by its completed line`() {
        val key = "test-${System.nanoTime()}"
        resetDisplayBuffer(key)
        streamedLinesForDisplay("Wed", key, isPartial = true)
        val out = streamedLinesForDisplay("Wed Sep  9 16:43:51 UTC 2026", key, isPartial = false)
        assertEquals("Wed Sep  9 16:43:51 UTC 2026", out)
        resetDisplayBuffer(key)
    }
}
