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
 * Background prompts may only start a new, independent run. Interactive
 * messages still queue and preempt. Both rejection paths must preserve their
 * respective input, and only an owned terminal receipt can return an answer.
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
    fun `a paused dispatch settles from its own reason`() {
        val body = fnBody(codeOnly(readRunner()), "suspend fun prompt(")
        assertTrue(body.contains("\"Paused\" -> return@withContext pausedPromptResult(dispatch.pauseReason"))
        assertFalse(body.contains("vm.contextPause.value"))
    }

    @Test
    fun `background send waits for readiness and rejects a busy composer before admission`() {
        val body = fnBody(codeOnly(readRunner()), "suspend fun prompt(")
        val ready = body.indexOf("session_not_loaded_in_5s")
        val idle = body.indexOf("vm.backgroundRefusal()")
        val send = body.indexOf("vm.sendMessage(text, background = dispatch, backgroundAttachments = attachments)")
        val guard = body.indexOf("if (!started)")
        val wait = body.indexOf("dispatch.await()")
        assertTrue(ready >= 0 && idle > ready && send > idle && guard > send && wait > guard)
        assertFalse(body.contains("vm.addAttachment("))
        assertTrue(body.contains("val started = admission == SendAdmission.STARTED"))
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
    fun `result reads both receipt ids and never scans the transcript`() {
        val body = fnBody(codeOnly(readRunner()), "suspend fun prompt(")
        assertTrue(ownedReceipt(body))
        assertFalse(ownedReceipt(body.replace("dispatch.userMessageId", "old.id")))
        assertFalse(ownedReceipt(body.replace("dispatch.assistantMessageId", "old.id")))
        assertFalse(ownedReceipt(body.replace("dispatch.await()", "vm.isStreaming.first { !it }")))
        assertFalse(ownedReceipt(body.replace("readDispatchAnswer(sessionId, userId, answerId)", "loadMessages(sessionId)")))
    }

    @Test
    fun `headless prompt leaves interactive input staging alone even on setup failure`() {
        val vm = sourceFile("src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatViewModel.kt").readText()
        val body = fnBody(codeOnly(vm), "internal fun sendMessage(")
        assertTrue(body.contains("if (background == null) Utf16Sanitizer.sanitize(expandPastedText(rawText))"))
        assertTrue(body.contains("if (background == null && _isStreaming.value"))
        assertTrue(body.contains("if (background == null) clearAttachments()"))
        assertTrue(body.contains("if (background == null) _editingMessageId.value else null"))
        assertTrue(body.contains("if (background == null) _attachments.value else backgroundAttachments"))
        assertTrue(body.contains("else if (background == null) {\n                            _attachments.value ="))
        assertTrue(body.contains("background?.persistedUser(persistedUser.id)"))
        assertTrue(body.contains("background?.attach(job)"))
    }

    private fun ownedReceipt(body: String): Boolean {
        val wait = body.indexOf("dispatch.await()")
        val user = body.indexOf("val userId = dispatch.userMessageId")
        val answer = body.indexOf("val answerId = dispatch.assistantMessageId")
        val read = body.indexOf("readDispatchAnswer(sessionId, userId, answerId)")
        return wait >= 0 && user > wait && answer > wait && read > user && read > answer &&
            !body.contains("loadMessages(") && !body.contains("vm.isStreaming.first")
    }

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
