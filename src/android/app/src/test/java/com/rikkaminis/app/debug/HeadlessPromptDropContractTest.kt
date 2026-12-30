package com.rikkaminis.app.debug

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [deep-audit-1044 A-03] — a headless send dropped by a pre-flight gate used to
 * be reported as `Completed`, carrying the PREVIOUS assistant turn.
 *
 * `ChatViewModel.sendMessage` now returns an explicit admission result after
 * its pre-flight gates. A queued prompt is accepted even though the preempt
 * hand-off briefly clears `_isStreaming`; [HeadlessChatRunner.prompt] waits for
 * the replacement stream to claim the session instead of treating that gap as
 * a dropped send. A genuinely rejected send still returns the structured
 * `send_dropped_before_stream` envelope and cannot reuse a stale assistant row.
 *
 * Layer split: [HeadlessChatRunner] has no Android-free seam (Context /
 * ViewModelProvider / repositories), so — same stance as
 * [HeadlessChatRunnerSessionReadyBarrierTest] — the wiring is asserted on the
 * production text with literal expectations plus a negative control per arm,
 * and the envelope itself is asserted as BEHAVIOUR on the shared helper (which
 * is top level so it can be called here at all).
 *
 * The mechanical twin of the source-shape checks is criterion 15 of
 * `scripts/scan/chat_session_id_binding_check.py`.
 */
class HeadlessPromptDropContractTest {

    private val runnerFile =
        "src/android/app/src/main/java/com/rikkaminis/app/debug/HeadlessChatRunner.kt"

    // ── the envelope, as behaviour (literal expectations) ───────────────────

    @Test
    fun `the dropped-send envelope is a structured error`() {
        val r = droppedSendResult()
        assertEquals("Error", r.status)
        assertEquals("send_dropped_before_stream", r.responseText)
        assertFalse("a dropped send is not a timeout", r.timedOut)
        assertEquals(0, r.deletedMessageCount)
    }

    @Test
    fun `the envelope is a fresh value each time`() {
        // Nothing about it is stateful: two calls must not share or mutate.
        val a = droppedSendResult()
        val b = droppedSendResult()
        assertEquals(a, b)
        assertNotNull(b.responseText)
    }

    @Test
    fun `context pause returns an explicit user-action result`() {
        val r = pausedPromptResult("image_budget")
        assertEquals("Paused", r.status)
        assertEquals("image_budget", r.pauseReason)
        assertTrue(r.requiresUserAction)
        assertFalse(r.timedOut)
        assertEquals(0, r.deletedMessageCount)
    }

    @Test
    fun `a paused queue settles the headless handoff without waiting forever`() {
        val body = fnBody(codeOnly(readRunner()), "suspend fun prompt(")
        assertTrue("the queued wait must observe a context pause", pauseSettlesQueuedWait(body))
        val pauseAdmission = body.indexOf("admission == SendAdmission.CONTEXT_PAUSED")
        val rejected = body.indexOf("if (!started)")
        assertTrue("pause admission must settle before ordinary rejection", pauseAdmission >= 0 && pauseAdmission < rejected)
    }

    @Test
    fun `negative control - ignoring pause in the queued wait is caught`() {
        val original = readRunner()
        val mutated = original.replace("pause != null || streaming", "streaming")
        assertFalse("the mutation must apply", original == mutated)
        assertFalse(pauseSettlesQueuedWait(fnBody(codeOnly(mutated), "suspend fun prompt(")))
    }

    // ── the source shape: prompt() decides before it drains ─────────────────

    @Test
    fun `prompt distinguishes rejected sends from accepted queued sends`() {
        val body = fnBody(codeOnly(readRunner()), "suspend fun prompt(")
        assertTrue(
            "prompt() must await the queue hand-off and drain through loadMessages",
            body.contains("withTimeoutOrNull(") && body.contains("loadMessages("),
        )
        assertTrue("send admission must not be inferred from isStreaming alone", body.contains("val admission = vm.sendMessage(text)"))
        assertTrue("a rejected admission must return the dropped envelope", body.contains("if (!started)"))
        assertTrue("a queued admission must wait for the replacement stream", body.contains("admission == SendAdmission.QUEUED"))
    }

    @Test
    fun `sendMessage reports queue acceptance explicitly`() {
        val vm = sourceFile("src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatViewModel.kt").readText()
        val body = fnBody(codeOnly(vm), "internal fun sendMessage(")
        assertTrue(body.contains("SendAdmission.QUEUED"))
        assertTrue(body.contains("SendAdmission.STARTED"))
        assertTrue(body.contains("SendAdmission.REJECTED"))
        assertTrue(body.contains("enqueuePromptIfStreaming(text)"))
    }

    @Test
    fun `queued admission is treated as accepted before database drain`() {
        val body = fnBody(codeOnly(readRunner()), "suspend fun prompt(")
        val admission = body.indexOf("val admission = vm.sendMessage(text)")
        val acceptedGuard = body.indexOf("if (!started) {")
        val queuedWait = body.indexOf("admission == SendAdmission.QUEUED")
        val drain = body.indexOf("loadMessages(")
        assertTrue(admission >= 0 && acceptedGuard > admission)
        assertTrue("queued handoff must be awaited before DB drain", queuedWait > acceptedGuard && drain > queuedWait)
    }

    @Test
    fun `negative control - queued sends classified as rejected is caught`() {
        val original = readRunner()
        val mutated = original.replace(
            "val started = admission != SendAdmission.REJECTED",
            "val started = admission == SendAdmission.STARTED",
        )
        assertFalse("the mutation must apply", mutated == original)
        val body = fnBody(codeOnly(mutated), "suspend fun prompt(")
        assertFalse("QUEUED must remain accepted", acceptedAdmissionIncludesQueue(body))
    }

    @Test
    fun `negative control - removing the queue wait is caught`() {
        val original = readRunner()
        val mutated = original.replace("admission == SendAdmission.QUEUED", "admission == SendAdmission.STARTED")
        assertFalse("the mutation must apply", mutated == original)
        val body = fnBody(codeOnly(mutated), "suspend fun prompt(")
        assertFalse("queued admission must get a handoff wait", body.contains("admission == SendAdmission.QUEUED"))
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun pauseSettlesQueuedWait(body: String): Boolean {
        val start = body.indexOf("if (admission == SendAdmission.QUEUED")
        if (start < 0) return false
        val wait = braceSlice(body, body.indexOf('{', start))
        return wait.contains("combine(vm.isStreaming, vm.messages, vm.contextPause)") &&
            wait.contains("pause != null || streaming")
    }

    private fun acceptedAdmissionIncludesQueue(body: String): Boolean =
        body.contains("val started = admission != SendAdmission.REJECTED") &&
            body.contains("admission == SendAdmission.QUEUED")

    /** The `{ … }` body of the first function whose declaration starts with [decl]. */
    private fun fnBody(src: String, decl: String): String {
        val start = src.indexOf(decl)
        assertTrue("$decl must exist in HeadlessChatRunner.kt", start >= 0)
        val open = src.indexOf('{', start)
        assertTrue("$decl must have a body", open >= 0)
        return braceSlice(src, open)
    }

    private fun braceSlice(src: String, open: Int): String {
        var depth = 0
        var k = open
        while (k < src.length) {
            when (src[k]) {
                '{' -> depth += 1
                '}' -> {
                    depth -= 1
                    if (depth == 0) return src.substring(open, k + 1)
                }
            }
            k += 1
        }
        assertTrue("unbalanced braces at $open", false)
        return ""
    }

    private fun readRunner(): String = sourceFile(runnerFile).readText()

    private fun sourceFile(rel: String): File {
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            val d = dir
            if (File(d, rel).isFile) return File(d, rel)
            dir = d.parentFile
        }
        error("'$rel' not found from ${File(".").absoluteFile}")
    }

    /**
     * Comments stripped — a comment must not be able to satisfy (or trip) the
     * criterion, and the production KDoc QUOTES the pre-fix shape verbatim.
     */
    private fun codeOnly(src: String): String {
        val out = StringBuilder(src.length)
        var i = 0
        while (i < src.length) {
            val c = src[i]
            if (c == '/' && i + 1 < src.length && src[i + 1] == '/') {
                while (i < src.length && src[i] != '\n') i++
            } else if (c == '/' && i + 1 < src.length && src[i + 1] == '*') {
                i += 2
                while (i + 1 < src.length && !(src[i] == '*' && src[i + 1] == '/')) i++
                i = if (i + 2 > src.length) src.length else i + 2
            } else {
                out.append(c)
                i += 1
            }
        }
        return out.toString()
    }
}
