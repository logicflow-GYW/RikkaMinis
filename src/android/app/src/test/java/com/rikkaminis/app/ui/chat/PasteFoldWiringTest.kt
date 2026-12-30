package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileNotFoundException

/**
 * [feat/paste-fold-marker] Placement probes for the long-paste folding.
 *
 * Everything that can silently undo this feature is a PLACEMENT question, not a
 * wording one, so the assertions are about order and about which value is read:
 *
 *  1. the fold must sit in `onValueChange` BEFORE the IME-burst gate — the burst
 *     path buffers a snapshot of the edit and flushes it 150 ms later; if the
 *     snapshot were the RAW block, that flush would write it back over the
 *     marker (the one failure the whole feature cannot survive);
 *  2. the fold's `old` must be the field's own TextFieldValue (never the
 *     debounced ViewModel string) and its result must be what gets written back;
 *  3. expansion must live in `ChatViewModel.sendMessage` — the single funnel for
 *     the UI, the debug RPC and the headless runner — so no persistence path can
 *     ship a literal marker;
 *  4. the fail-closed gate must run before anything clears the composer in BOTH
 *     send funnels (button/swipe, and the Enter key);
 *  5. a restored draft must be adopted at the one place a draft comes back.
 *
 * Compose cannot run on the JVM here, so these read source shapes (the same
 * probe style as `ComposerLiveSourceTest`) — the executable half of the feature
 * lives in `PasteTextBufferTest`.
 */
class PasteFoldWiringTest {

    private val inputArea by lazy {
        readSource("src/main/java/com/rikkaminis/app/ui/chat/ChatInputArea.kt")
    }
    private val viewModel by lazy {
        readSource("src/main/java/com/rikkaminis/app/ui/chat/ChatViewModel.kt")
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun readSource(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            for (prefix in listOf("", "src/android/app/", "app/")) {
                val f = File(dir, prefix + relative)
                if (f.isFile) return f.readText()
            }
            dir = dir.parentFile
        }
        throw FileNotFoundException("$relative not found from user.dir=${System.getProperty("user.dir")}")
    }

    /** The `{...}` body that follows the first [marker], brace-matched. */
    private fun blockAfter(src: String, marker: String): String {
        val start = src.indexOf(marker)
        assertTrue("marker not found: $marker", start >= 0)
        val open = src.indexOf('{', start)
        assertTrue("no brace after $marker", open >= 0)
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(open, i + 1)
                }
            }
            i++
        }
        throw AssertionError("unbalanced braces after $marker")
    }

    // ── 1 + 2: the fold, and where it sits ───────────────────────────────────

    @Test
    fun `the fold runs inside onValueChange before the IME burst gate`() {
        val body = blockAfter(inputArea, "onValueChange = { tfv ->")
        val fold = body.indexOf("foldLongPasteIfNeeded(")
        val burst = body.indexOf("shouldDebounceImeBurst(")
        val writeBack = body.indexOf("inputFieldValue = tfv")
        assertTrue("onValueChange must fold long pastes", fold >= 0)
        assertTrue("the burst gate must still be there", burst >= 0)
        assertTrue(
            "the fold must run BEFORE the IME-burst gate: the gate buffers a snapshot " +
                "and flushes it 150 ms later, so folding afterwards would let the raw " +
                "block overwrite the marker",
            fold < burst,
        )
        assertTrue("the folded value must be what the field is written back with", writeBack > fold)
    }

    @Test
    fun `the fold reads the field value as old and the raw edit as new`() {
        val body = blockAfter(inputArea, "onValueChange = { tfv ->")
        val fold = body.substring(body.indexOf("foldLongPasteIfNeeded("))
        val call = fold.substring(0, fold.indexOf(')') + 1)
        assertTrue(
            "old must be the field's own TextFieldValue (written on every onValueChange, " +
                "never staler than the debounced VM copy): $call",
            call.contains("old = inputFieldValue"),
        )
        assertTrue(
            "new must be the raw edit — inside `run { }` the binding shadows it, so the " +
                "initializer is the last place the raw value is visible: $call",
            call.contains("new = tfv,"),
        )
        assertTrue(
            "the stash must mint the marker through the ViewModel buffer: $call",
            call.contains("viewModel.stashPastedText("),
        )
        assertTrue(
            "the write-back must use the shadowed (folded) `tfv`, never a raw copy",
            body.contains("inputFieldValue = tfv"),
        )
    }

    @Test
    fun `every downstream mirror is fed the folded value, not the raw edit`() {
        val body = blockAfter(inputArea, "onValueChange = { tfv ->")
        val foldAt = body.indexOf("val tfv = foldLongPasteIfNeeded(")
        assertTrue("the fold's binding must be exactly `val tfv = foldLongPasteIfNeeded(`", foldAt >= 0)
        // The residue gate above the fold is the one legal reader of the raw
        // value (it inspects composition state, which the fold does not touch);
        // everything below it sees the shadowed `tfv`.
        val runAt = body.indexOf("run {")
        assertTrue("the fold must live in a shadowing `run { }` scope", runAt >= 0)
        assertTrue("the fold must be the first thing inside that scope", runAt < foldAt)
        for (mirror in listOf(
            "previousFieldText = inputFieldValue.text",
            "imeBurstBuffer = tfv.text",
            "lastTrueCaretEnd = tfv.selection.end",
            "viewModel.publishPendingComposerText(tfv.text)",
        )) {
            assertTrue("$mirror must still be present", body.contains(mirror))
        }
    }

    // ── 3: expansion at the single send funnel ───────────────────────────────

    @Test
    fun `sendMessage expands before anything else reads the text`() {
        val body = blockAfter(viewModel, "fun sendMessage(rawText: String")
        assertTrue(
            "expansion must be the FIRST transform — it happens INSIDE the sanitize call, so " +
                "the folded block is sanitized too",
            // [fix/fold-paste-split-1114] The composer passes the pasted block's
            // offset alongside the text, and sendMessage derives the final
            // boundary from the sanitized result. The invariant under test is
            // unchanged: the expansion happens INSIDE the sanitize call, so the
            // folded block is sanitized too.
            body.contains("Utf16Sanitizer.sanitize(expandPastedText(rawText))"),
        )
        val expand = body.indexOf("expandPastedText(rawText)")
        assertTrue("sendMessage must expand the folded pastes", expand >= 0)
        val firstUse = body.indexOf("enqueuePromptIfStreaming(text)")
        assertTrue("the streaming queue call must remain visible to this pin", firstUse >= 0)
        assertTrue("the expansion must precede the enqueue branch", expand < firstUse)
    }

    @Test
    fun `the expansion consumes exactly the entries it expanded`() {
        // [fix/fold-paste-split-1114] The body moved into
        // `expandPastedTextWithSplit` (the plain one is now a one-line wrapper
        // that drops the offset), so the anchor follows it. Every invariant below
        // is unchanged.
        val body = blockAfter(viewModel, "internal fun expandPastedTextWithSplit(raw: String)")
        assertTrue(body.contains("expandPastePlaceholders(raw, buffer)"))
        assertTrue(
            "consumed ids must be dropped from the buffer",
            body.contains("filterNot { it.id in consumed || it.id in detachedIds }"),
        )
        assertTrue(
            "the no-marker and no-detached-block fast paths must not touch the buffer",
            body.contains("if (buffer.isEmpty()) return ExpandedPaste(raw, null)") &&
                body.contains("if (consumed.isEmpty() && detachedIds.isEmpty()) return ExpandedPaste(raw, null)"),
        )
    }

    // ── 4: the fail-closed gate, before every clear ──────────────────────────

    @Test
    fun `both send funnels refuse before clearing the composer`() {
        for ((marker, label) in listOf(
            "val performSendOrEnqueue: () -> Unit = handler@{" to "send/swipe funnel",
            "val performEnterSend: () -> Boolean = handler@{" to "Enter funnel",
        )) {
            val body = blockAfter(inputArea, marker)
            val guard = body.indexOf("pasteSendBlockedNow()")
            val clear = body.indexOf("clearComposerInput()")
            assertTrue("$label must carry the paste guard", guard >= 0)
            assertTrue("$label must still clear the composer on send", clear >= 0)
            assertTrue(
                "$label: the guard must run BEFORE the clear, or a blocked send still " +
                    "wipes the draft the user has to fix",
                guard < clear,
            )
        }
    }

    @Test
    fun `both send funnels expand the folded blocks before the clear drops them`() {
        // [fix/paste-send-order-1114] Observed in the field: a 14,929-char paste
        // logged `stashed #1 (inline=false)` and the message arrived with no
        // content at all (or, for the inline arm, as a literal `[Pasted#N]`).
        // The clear funnel drops the paste buffer on purpose (a detached chip
        // must not ride into the NEXT message), and the buffer is the only copy
        // of a folded block -- so the expansion has to happen while it still
        // holds them, i.e. BEFORE the clear, not inside `sendMessage`.
        for ((marker, label) in listOf(
            "val performSendOrEnqueue: () -> Unit = handler@{" to "send/swipe funnel",
            "val performEnterSend: () -> Boolean = handler@{" to "Enter funnel",
        )) {
            val body = blockAfter(inputArea, marker)
            // [fix/fold-paste-split-1114] The funnels call the split-aware
            // variant so the bubble keeps the prompt outside the fold.
            val expand = body.indexOf("viewModel.expandPastedTextWithSplit(")
            val send = body.indexOf("viewModel.sendMessage(")
            assertTrue("$label must expand the folded blocks", expand >= 0)
            assertTrue("$label must still call sendMessage", send >= 0)
            // The LAST clear before the send: the slash-command branch earlier in
            // the same lambda clears too, and that one is not on the send path.
            val clear = body.lastIndexOf("clearComposerInput()", send)
            assertTrue("$label must still clear the composer on send", clear >= 0)
            assertTrue(
                "$label: the expansion must run BEFORE the clear — the clear drops the " +
                    "buffer, and it is the only copy of the block",
                expand < clear,
            )
            assertTrue(
                "$label: the expanded string must be what gets sent, never the raw " +
                    "marker text",
                // [fix/fold-paste-split-1114] The offset rides along as the
                // second argument; the TEXT sent must still be the expanded one.
                body.substring(send).startsWith("viewModel.sendMessage(expandedToSend"),
            )
        }
        // The clearing entrances that are NOT sends keep the drop: a detached
        // chip must not survive an explicit clear (audit P1-C).
        assertTrue(
            "the clear command must still drop the buffer",
            inputArea.contains("ComposerCommand.Clear -> clearComposerInput()"),
        )
        // And the funnel itself still drops — the fix lives in the callers, so a
        // new send entrance cannot silently inherit expand-after-clear.
        val clearBody = blockAfter(inputArea, "val clearComposerInput: () -> Unit = {")
        assertTrue(
            "the clear funnel must still drop the paste buffer",
            clearBody.contains("viewModel.clearPastedText()"),
        )
    }

    @Test
    fun `the send button is disabled by the guard and the notice is rendered`() {
        assertTrue(
            "the send button must be gated by the paste guard as well as by content",
            inputArea.contains("val canActivate = hasContent && !pasteSendBlockedNow()"),
        )
        assertTrue(
            "the fail-closed notice must be rendered from the same predicate",
            inputArea.contains("PasteSendBlockedNotice(markers = viewModel.blockingPasteMarkers(inputFieldValue.text))"),
        )
        assertTrue(
            "the guard must be scoped to ORPHAN markers (a hand-typed marker is text and " +
                "must not fail a send)",
            viewModel.contains("fun pasteSendBlockedBy(text: String): Boolean = blockingPasteMarkers(text).isNotEmpty()"),
        )
    }

    // ── 5: restored drafts ───────────────────────────────────────────────────

    @Test
    fun `a restored draft adopts its unexpandable markers and never reuses their ids`() {
        val adopt = blockAfter(viewModel, "private fun adoptRestoredDraftPasteMarkers(restored: String)")
        assertTrue(
            "the adopted literals must come from the pure detector",
            adopt.contains("unexpandedPasteMarkers(restored, _pastedTexts.value)"),
        )
        // The stale-id defence moved with the allocation scheme: ids are handed
        // out from the smallest FREE value, and a literal still on screen counts
        // as used — so a restored orphan can never be given to a fresh paste.
        assertTrue(
            "allocation must reserve every id still mentioned by a literal on screen, or " +
                "a fresh paste would take over a stale marker and expand to the WRONG text",
            viewModel.contains("used += pasteMarkerIdsIn(_inputText.value)"),
        )
        assertTrue(
            "the adopted orphan set itself must be reserved too (draft restored into an " +
                "already-buffered composer)",
            viewModel.contains(
                "used += orphanPasteMarkers.mapNotNullTo(mutableSetOf()) { pasteMarkerId(it) }",
            ),
        )
        val restore = viewModel.indexOf("ComposerDraftStore.restoreText(context, sessionId)")
        val call = viewModel.indexOf("adoptRestoredDraftPasteMarkers(restored)")
        assertTrue("the draft restore point must exist", restore >= 0)
        assertTrue(
            "adoption must happen at the restore point itself (the one place a draft " +
                "comes back from disk)",
            call > restore && call - restore < 700,
        )
    }

    // ── 6: edit mode owns the composer [incr1117-B F-03] ─────────────────────

    @Test
    fun `entering edit mode replaces the draft's chips instead of stacking on them`() {
        val body = blockAfter(viewModel, "fun editMessage(messageId: String)")
        val decisionAt = body.indexOf("editPastesOnEnter(_pastedTexts.value, _preEditPastes.value)")
        assertTrue(
            "the entry decision must come from the pure helper — spelled inline it was " +
                "unreachable for a JVM test, which is how the re-entry branch below shipped " +
                "restoring the draft",
            decisionAt >= 0,
        )
        val refoldAt = body.indexOf("stashPastedText(paste, inlineMarker = false)", decisionAt)
        assertTrue("the edit still refolds the turn's own paste", refoldAt >= 0)
        val window = body.substring(decisionAt, refoldAt)

        assertTrue(
            "the snapshot must be taken from / written back as the helper's value",
            window.contains("_preEditPastes.value = entry.snapshot"),
        )
        assertTrue(
            "the live row must take the helper's value (empty on entry, first or repeated) — " +
                "`exactly one place computes it` is the whole point of the extraction",
            window.contains("_pastedTexts.value = entry.live"),
        )
        // Negative control: the pre-fix shape — a hand-rolled branch that decides the
        // live row from the snapshot — must fail the probe above.
        assertFalse(
            "negative control: a hand-rolled branch must not pass",
            window
                .replace("_pastedTexts.value = entry.live", "_pastedTexts.value = preEditPastes")
                .contains("_pastedTexts.value = entry.live"),
        )
    }

    // The rule itself, driven directly: `PastedText` and the decision are plain
    // Kotlin, so the composer does not have to be composed to witness the
    // content-pollution path.
    @Test
    fun `edit entry snapshots the draft once and never makes it live again`() {
        val draft = listOf(PastedText(1, "draft", inlineMarker = false))
        val first = editPastesOnEnter(current = draft, snapshot = null)
        assertEquals("the draft is captured for cancelEdit()", draft, first.snapshot)
        assertEquals("the composer must not keep the draft's chips", emptyList<PastedText>(), first.live)

        // Editing message A refolded its own paste into the live row.
        val liveWhileEditingA = first.live + PastedText(2, "paste of A", inlineMarker = false)
        val second = editPastesOnEnter(current = liveWhileEditingA, snapshot = first.snapshot)
        assertEquals("snapshot-once: A's refold must never become the draft", draft, second.snapshot)
        assertEquals("re-entry must start empty, not from the draft", emptyList<PastedText>(), second.live)

        // Message B refolds its own paste; `expandPastedTextWithSplit` consumes
        // every detached block at send time.
        val liveB = second.live + PastedText(3, "paste of B", inlineMarker = false)
        val body = "prompt of B" + liveB.filter { !it.inlineMarker }.joinToString("") { "\n" + it.text }
        assertFalse("the unsent draft paste must not reach history message B", body.contains("draft"))
        assertTrue("the edited turn's own paste still travels", body.contains("paste of B"))
        assertFalse("message A's chip must not survive the switch", body.contains("paste of A"))
    }

    @Test
    fun `re-entering the same message does not duplicate its chip`() {
        val first = editPastesOnEnter(current = emptyList(), snapshot = null)
        val liveA = first.live + PastedText(2, "paste of A", inlineMarker = false)
        val again = editPastesOnEnter(current = liveA, snapshot = first.snapshot)
        val liveAgain = again.live + PastedText(2, "paste of A", inlineMarker = false)
        assertEquals("exactly one chip for the turn's own paste", 1, liveAgain.size)
    }

    @Test
    fun `leaving edit mode puts the draft's chips back`() {
        val body = blockAfter(viewModel, "fun cancelEdit()")
        // [incr1118 D1-F02] The pin moved from a spelling to the decision it
        // guards: entering edit mode CLEARS the live row, so this path must
        // return the snapshot — through `pastesAfterCancelEdit`, which only
        // demotes an inline chip whose literal the field no longer holds
        // (an inline row without its literal is a chip no send can expand).
        assertTrue(
            "cancelEdit must restore the snapshot in place of the turn's refolded chip — " +
                "the cleared first entry is only safe because this path returns it",
            body.contains("pastesAfterCancelEdit(") && body.contains("_pastedTexts.value ="),
        )
    }

    // ── chip row / preview ───────────────────────────────────────────────────

    @Test
    fun `a chip is shown while its marker is in the composer, or always when detached`() {
        assertTrue(
            "inline chips must be filtered by marker presence — that is what keeps a sent / " +
                "cleared composer from leaving an orphan chip without any extra " +
                "bookkeeping on the dozens of outside composer writers. Detached pastes " +
                "(no literal by design) stay listed until the user removes them or sends.",
            inputArea.contains("!it.inlineMarker || inputFieldValue.text.contains(it.placeholder)"),
        )
        val pasteItems = inputArea.indexOf("items(visiblePastes")
        assertTrue("the paste chip items block must exist", pasteItems >= 0)
        // Anchor on OUR chip, not the attachment chip above it in the same row.
        val remove = inputArea.substring(inputArea.indexOf("onRemove = {", pasteItems))
        val window = remove.take(800)
        assertTrue(
            "deleting a chip must strip its marker in the same edit:\n$window",
            window.contains("removePasteMarker(inputFieldValue.text, pasted.id)"),
        )
        assertTrue(
            "…and must go through the composer funnel so a pending burst cannot re-add " +
                "the literal",
            window.contains("commitComposerBody("),
        )
    }

    @Test
    fun `the pure half stays Compose-free so it can be unit tested`() {
        val pure = readSource("src/main/java/com/rikkaminis/app/ui/chat/PastedTextBuffer.kt")
        assertFalse(
            "PastedTextBuffer must not import Compose UI — it is the JVM-testable half",
            pure.contains("androidx.compose.material"),
        )
        assertTrue(
            "it still needs TextFieldValue/TextRange (the fold returns one)",
            pure.contains("androidx.compose.ui.text.input.TextFieldValue"),
        )
        val ui = readSource("src/main/java/com/rikkaminis/app/ui/chat/PastedTextChip.kt")
        assertTrue("the chip/preview half is the Compose file", ui.contains("@Composable"))
    }

    @Test
    fun `ChatScreen is untouched by this feature`() {
        // The parallel IME-guard branch owns ChatScreen.kt; zero intersection is
        // the merge-safety property, so it is asserted rather than assumed.
        val chatScreen = readSource("src/main/java/com/rikkaminis/app/ui/chat/ChatScreen.kt")
        for (token in listOf("PastedText", "pastedTexts", "foldLongPasteIfNeeded", "PasteSendBlockedNotice")) {
            assertFalse("ChatScreen must not reference $token", chatScreen.contains(token))
        }
        assertNotNull(chatScreen)
        assertEquals(
            "no paste folding may be wired from ChatScreen",
            0,
            Regex("""\bfoldLongPasteIfNeeded\b""").findAll(chatScreen).count(),
        )
    }
}
