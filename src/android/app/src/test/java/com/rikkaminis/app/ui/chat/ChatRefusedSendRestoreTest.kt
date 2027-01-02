package com.rikkaminis.app.ui.chat

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [incr1118 D1-F04] A refused send must hand the composer back.
 *
 * The send contract is "ChatInputArea clears the field FIRST, then calls
 * sendMessage" — that is what makes a send feel instant and what every other
 * early return compensates for (`setInputText(text)` for the edit-while-
 * streaming refusal, `pendingExhaustedText` for the Context-Full stash,
 * `enqueuePrompt` for the mid-stream queue). Two branches returned bare:
 * `_isCompacting` and `initialProvider == null`, so the text the user had just
 * typed (and the paste ChatInputArea had already expanded into it) was
 * destroyed in exchange for an inline notice.
 *
 * This is a SHAPE test on purpose: the guards live inside a 4,000-line
 * ViewModel that no JVM test can instantiate (it needs an Android Context, a
 * repository, a provider factory). The assertion is the rule, not a line
 * number: **every early `return` a send can take before it claims the turn must
 * be preceded by something that gives the text back.**
 *
 * The share-arm rule is pinned the same way but as order, because it IS order:
 * `_hasInjectedShareContent` records "this draft came from a system share and
 * can be moved", so it may only be spent by a send that actually starts.
 */
class ChatRefusedSendRestoreTest {

    private fun repoFile(vararg candidates: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var hops = 0
        while (dir != null && hops < 8) {
            val here: File = dir
            for (rel in candidates) {
                val f = File(here, rel)
                if (f.exists()) return f
            }
            dir = here.parentFile
            hops++
        }
        throw IllegalStateException(
            "repo file not found walking up from ${System.getProperty("user.dir")}",
        )
    }

    private fun chatSrc(name: String): String = repoFile(
        "src/main/java/com/rikkaminis/app/ui/chat/$name",
        "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/$name",
    ).readText()

    /**
     * `sendMessage`'s body, from the `fun` line to the claim of the turn
     * (`_isStreaming.value = true`). Everything before that claim is a refusal
     * surface: nothing has been persisted and the composer is already empty.
     */
    private fun sendMessageRefusalRegion(): List<String> {
        val src = chatSrc("ChatViewModel.kt")
        val funAt = src.indexOf("fun sendMessage(")
        assertTrue("sendMessage not found", funAt >= 0)
        val setupAt = src.indexOf("val currentAttachments =", funAt)
        assertTrue("send setup boundary not found", setupAt > funAt)
        return src.substring(funAt, setupAt).lines()
    }

    /**
     * Statements that put the user's text back somewhere they can reach it.
     *
     * [W1118-COMPOSER F-06] `restoreComposerAfterRefusal(text)` joined this list:
     * a bare `setInputText` restores only the ViewModel string, leaving the FIELD
     * and the caret alone (the mirror put the caret at index 0, and did nothing
     * at all while an IME was dictating). The contract is unchanged — the refusal
     * must hand the text back — so the list grows by the one implementation that
     * now satisfies it. Both the helper's name and its body are accepted, so the
     * arm keeps measuring the contract if the helper is ever inlined back.
     *
     * [W1118-COMPOSER A6] `ComposerCommand.ReplaceText(text = text` alone was
     * BLIND: the intent only restores the text if the composer lands the caret at
     * the END of it (`caretOverride = text.length`). Without the override the
     * funnel falls back to `lastTrueCaretEnd` — stale by then — or to the
     * ViewModel's parked intent, so the user got his message back with the caret
     * in the wrong place (or in the middle of the text). A bare
     * `ComposerCommand.ReplaceText(text = text)` with no override is not a hand
     * back, so the entry now names the override too.
     */
    private val handBack = listOf(
        "setInputText(text)",
        "restoreComposerAfterRefusal(text)",
        "restoreComposerAfterRefusal(rawText)",
        "ComposerCommand.ReplaceText(text = text, caretOverride = text.length",
        "enqueuePrompt(",
        "pendingExhaustedText =",
    )

    @Test
    fun `no early refusal in sendMessage drops the composer text`() {
        // Comments are noise: several refusals are explained by 15-line
        // rationales, so a raw line window measures prose, not statements.
        val lines = sendMessageRefusalRegion().filterNot { line ->
            val t = line.trim()
            t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
        }
        val offenders = mutableListOf<String>()
        var checked = 0
        for ((i, line) in lines.withIndex()) {
            if (line.trim() != "return SendAdmission.REJECTED") continue
            checked++
            val window = lines.subList(maxOf(0, i - 8), i)
            // NOTE: the blank-draft guard needs no exemption — it writes `return`
            // on the same line as its condition, so it never reaches this loop.
            // Exempting its neighbours (the previous version did) silently
            // covered the compaction branch a few statements below it: M5 proved
            // that arm could then lose its `setInputText` and stay green.
            if (window.none { w -> handBack.any { w.contains(it) } }) {
                offenders += "line ${i + 1}: ${window.joinToString(" | ") { it.trim() }}"
            }
        }
        assertTrue("the nonempty rejected-send branches must be inspected", checked >= 4)
        assertTrue(
            "these refusals returned without restoring the composer:\n" + offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    private fun importedChildRefusalRestoresRawText(body: String): Boolean {
        val guard = body.indexOf("if (refuseImportedChildRecovery()) {")
        val expansion = body.indexOf("expandPastedText(rawText)")
        if (guard < 0 || expansion <= guard) return false
        val branch = braceBlockAt(body, guard)
        if (body.indexOf('{', guard) + branch.length > expansion) return false
        // No paste expansion or foreground composer mutation may run for a
        // background refusal. The foreground must receive the untouched input.
        return Regex(
            """\{\s*if \(background == null\) restoreComposerAfterRefusal\(rawText\)\s*return SendAdmission\.REJECTED\s*}""",
        ).matches(branch)
    }

    @Test
    fun `an imported child refusal restores only foreground raw input before paste expansion`() {
        val source = chatSrc("ChatViewModel.kt")
        val body = braceBlockAt(source, source.indexOf("fun sendMessage("))
        assertTrue("the imported-child refusal must restore raw foreground input and leave background drafts alone",
            importedChildRefusalRestoresRawText(body))
        val guard = body.indexOf("if (refuseImportedChildRecovery()) {")
        val restore = body.indexOf("restoreComposerAfterRefusal(rawText)", guard)
        val deletedRestore = body.removeRange(restore, restore + "restoreComposerAfterRefusal(rawText)".length)
        assertTrue("deleting the imported-child restore must fail the same contract",
            !importedChildRefusalRestoresRawText(deletedRestore))
        assertTrue("restoring processed text before its declaration must fail the same contract",
            !importedChildRefusalRestoresRawText(body.replace("restoreComposerAfterRefusal(rawText)",
                "restoreComposerAfterRefusal(text)")))
        assertTrue("a background refusal must not overwrite the foreground draft",
            !importedChildRefusalRestoresRawText(body.replace(
                "if (background == null) restoreComposerAfterRefusal(rawText)",
                "restoreComposerAfterRefusal(rawText)")))
        assertTrue("expanding pasted text before rejection must fail the same contract",
            !importedChildRefusalRestoresRawText(body.substring(0, guard) +
                "expandPastedText(rawText)\n" + body.substring(guard)))
    }

    private fun queueRejectionRestoresText(body: String): Boolean {
        val queue = body.indexOf("val queued = enqueuePromptIfStreaming(text)")
        if (queue < 0) return false
        val reject = body.indexOf("if (!queued) {", queue)
        if (reject < 0) return false
        val branch = braceBlockAt(body, reject)
        val restore = branch.indexOf("restoreComposerAfterRefusal(text)")
        val refused = branch.indexOf("return SendAdmission.REJECTED")
        return restore >= 0 && refused > restore
    }

    @Test
    fun `an enqueue race rejection restores the cleared composer`() {
        // The stream can finish on IO between the initial busy read and the
        // queue's second admission check. A refusal still owes the text back.
        val source = chatSrc("ChatViewModel.kt")
        val body = braceBlockAt(source, source.indexOf("fun sendMessage("))
        assertTrue("the failed queue admission must restore before rejecting", queueRejectionRestoresText(body))
        val queue = body.indexOf("val queued = enqueuePromptIfStreaming(text)")
        val restore = body.indexOf("restoreComposerAfterRefusal(text)", queue)
        val mutated = body.removeRange(restore, restore + "restoreComposerAfterRefusal(text)".length)
        assertTrue("deleting only the failed-queue restore must fail the same pin",
            !queueRejectionRestoresText(mutated))
    }

    @Test
    fun `a shared compact waits only after the input is durable`() {
        // Capacity admission now belongs to the final request projection. A
        // shared compact must preserve the send before waiting, including
        // attachments, rather than refuse it using stale compact/usage state.
        val source = chatSrc("ChatViewModel.kt")
        val body = braceBlockAt(source, source.indexOf("fun sendMessage("))
        assertTrue("old compact refusal must not precede request preparation",
            !sendMessageRefusalRegion().joinToString("\n").contains("if (_isCompacting.value)"))
        val attachments = body.indexOf("prepareUserAttachments(currentAttachments, activeSessionId)")
        val persisted = body.indexOf("appendMessage(activeSessionId, \"user\", userPartsJson)")
        val staged = body.indexOf("stageContextPendingSend()")
        val awaited = body.indexOf("awaitAutoCompactIfNeeded()")
        assertTrue("attachment preparation must exist", attachments >= 0)
        assertTrue("user row must persist prepared attachments", persisted > attachments)
        assertTrue("restartable pending intent must be saved after the user row", staged > persisted)
        assertTrue("compact wait must occur after the restartable send is saved", awaited > staged)
    }

    @Test
    fun `missing provider refusal restores the text`() {
        val body = sendMessageRefusalRegion().joinToString("\n")
        val at = body.indexOf("if (initialProvider == null)")
        assertTrue("provider gate not found", at >= 0)
        val gate = body.substring(at, minOf(body.length, at + 400))
        assertTrue(
            "a send refused for lack of a provider must hand the text back",
            handBack.any { gate.contains(it) },
        )
    }

    @Test
    fun `the share arm is spent only after the provider gate`() {
        val body = sendMessageRefusalRegion().joinToString("\n")
        val gateAt = body.indexOf("if (initialProvider == null)")
        val armAt = body.indexOf("_hasInjectedShareContent.value = false")
        assertTrue("provider gate not found", gateAt >= 0)
        assertTrue("share arm clear not found", armAt >= 0)
        assertTrue(
            "clearing the arm above the gate burns it on a send that never starts " +
                "(the 'Move to…' capsule then has nothing to move)",
            armAt > gateAt,
        )
    }

    /**
     * [W1118-COMPOSER A6] The hand-back contract lives in ONE function, so the
     * shape arm above can be satisfied by its NAME alone — replacing the body with
     * `setInputText(text)` (the very defect F-06 fixed: no field write, caret at
     * index 0, dead while dictating) left all four arms green. Pin the body: the
     * restore must go through the composer intent channel, and it must land the
     * caret at the end of the text.
     */
    @Test
    fun `the restore helper hands the text back through the composer intent channel`() {
        val src = chatSrc("ChatViewModel.kt")
        val decl = src.indexOf("private fun restoreComposerAfterRefusal(")
        assertTrue("restoreComposerAfterRefusal is gone", decl >= 0)
        val body = braceBlockAt(src, decl)
        assertTrue(
            "the refusal restore must go through the composer's intent channel, so the " +
                "FIELD and the caret are written too (a bare setInputText leaves the " +
                "box empty while dictating): ${body.replace("\n", " ").take(160)}",
            body.contains("requestComposerCommand(") && body.contains("ComposerCommand.ReplaceText("),
        )
        assertTrue(
            "the restore must land the caret at the end of the text",
            body.contains("caretOverride = text.length"),
        )
    }

    /**
     * The brace-matched block starting at [anchor]'s first `{`. String literals
     * and comments are skipped so a brace inside prose cannot desynchronise the
     * count — this test file reads Kotlin, and the KDoc above every refusal is
     * full of braces and quotes.
     */
    private fun braceBlockAt(text: String, anchor: Int): String {
        var i = text.indexOf('{', anchor)
        assertTrue("no block opens after the anchor", i >= 0)
        val start = i
        var depth = 0
        while (i < text.length) {
            when {
                text.startsWith("//", i) -> {
                    val nl = text.indexOf('\n', i)
                    if (nl < 0) break
                    i = nl
                    continue
                }
                text.startsWith("/*", i) -> {
                    val end = text.indexOf("*/", i)
                    if (end < 0) break
                    i = end + 2
                    continue
                }
                text.startsWith("\"\"\"", i) -> {
                    val end = text.indexOf("\"\"\"", i + 3)
                    if (end < 0) break
                    i = end + 3
                    continue
                }
                text[i] == '"' -> {
                    var j = i + 1
                    while (j < text.length && text[j] != '"') {
                        if (text[j] == '\\') j++
                        j++
                    }
                    i = j + 1
                    continue
                }
                text[i] == '{' -> depth++
                text[i] == '}' -> {
                    depth--
                    if (depth == 0) return text.substring(start, i + 1)
                }
            }
            i++
        }
        throw AssertionError("unbalanced block at $anchor")
    }
}
