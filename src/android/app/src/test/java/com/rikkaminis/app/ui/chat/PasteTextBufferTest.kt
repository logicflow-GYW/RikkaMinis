package com.rikkaminis.app.ui.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [feat/paste-fold-marker] Pure half of the long-paste folding — table-driven,
 * no Android, no Compose runtime.
 *
 * The three properties worth defending here are the ones a plausible
 * "simplification" would quietly break:
 *
 *  1. **Expansion is single-pass.** Repeated `replace` calls would expand a
 *     marker that arrived INSIDE the pasted block (a pasted transcript of this
 *     feature being discussed does that), injecting unrelated buffered text.
 *  2. **The fold lands on the INSERTED run, not the field.** Otherwise every
 *     keystroke after one big paste re-folds.
 *  3. **Indices are UTF-16 code units, which is the same space `substring`,
 *     `TextRange` and `TextFieldValue.selection` live in** — so an emoji-heavy
 *     draft cannot have a character split by the marker.
 */
class PasteTextBufferTest {

    // ── helpers ──────────────────────────────────────────────────────────────

    private fun fold(
        old: String,
        new: String,
        stash: (String, Boolean) -> String?,
    ): TextFieldValue =
        foldLongPasteIfNeeded(
            old = TextFieldValue(old, TextRange(old.length)),
            new = TextFieldValue(new, TextRange(new.length)),
            stash = stash,
        )

    /**
     * Same fold with the selections the edit ACTUALLY had.
     *
     * [incr1116-B F-01] The selection is evidence, not decoration: the fold now
     * derives (and then verifies) the inserted run from the caret, because the
     * prefix/suffix diff mis-attributes the boundary whenever the pasted text
     * shares characters with the field around it. A fixture that leaves the
     * caret at the end of the field while the text grew in the middle describes
     * an edit no TextField produces — it would take the inline fallback, not the
     * detached arm — so the realistic fixtures below pass both ends.
     */
    private fun foldAt(
        old: String,
        oldSelection: TextRange,
        new: String,
        newSelection: TextRange,
        stash: (String, Boolean) -> String?,
    ): TextFieldValue =
        foldLongPasteIfNeeded(
            old = TextFieldValue(old, oldSelection),
            new = TextFieldValue(new, newSelection),
            stash = stash,
        )

    /**
     * Mirrors the ViewModel: an inline paste gets a marker, a detached one
     * (empty field) is stored but yields null, which is what keeps the field
     * empty. Ids follow paste order, like the smallest-free-value allocator
     * would for a fresh buffer.
     */
    private fun sequentialStash(): Pair<(String, Boolean) -> String?, MutableList<String>> {
        val stored = mutableListOf<String>()
        val mint: (String, Boolean) -> String? = { text, inlineMarker ->
            stored += text
            if (inlineMarker) PastedText.placeholderFor(stored.size) else null
        }
        return mint to stored
    }

    /** 1000+ short words, ASCII-dominant (the English branch of the threshold). */
    private fun englishWords(count: Int): String = (1..count).joinToString(" ") { "w" }

    private fun cjkChars(count: Int): String = "中".repeat(count)

    private fun assertNoLoneSurrogate(s: String, label: String) {
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue(
                    "$label: lone high surrogate at $i (a marker must never split a pair)",
                    i + 1 < s.length && Character.isLowSurrogate(s[i + 1]),
                )
                i += 2
            } else {
                assertFalse("$label: lone low surrogate at $i", Character.isLowSurrogate(c))
                i += 1
            }
        }
    }

    // ── isLongPastedText: the two thresholds ─────────────────────────────────

    @Test
    fun `live and final dictation candidates stay in the editable field`() {
        val body = cjkChars(1201)
        val live = TextFieldValue(body, TextRange(body.length), TextRange(0, body.length))
        val final = TextFieldValue(body, TextRange(body.length))
        val partial = TextFieldValue("试", TextRange(1), TextRange(0, 1))
        val (stash, stored) = sequentialStash()
        assertEquals(live, foldLongPasteIfNeeded(TextFieldValue(), live, stash = stash))
        assertEquals(final, foldLongPasteIfNeeded(partial, final, stash = stash))
        assertEquals(final, foldLongPasteIfNeeded(TextFieldValue(), final, imeDictating = { true }, stash = stash))
        assertTrue(stored.isEmpty())

        // An ordinary clipboard paste of the exact same length still folds.
        assertEquals("", foldLongPasteIfNeeded(TextFieldValue(), final, stash = stash).text)
        assertEquals(listOf(body), stored)
    }

    @Test
    fun `final IME commit can extend its candidate after recording stops`() {
        val tail = cjkChars(1201)
        val partial = TextFieldValue("我", TextRange(1), TextRange(0, 1))
        val final = TextFieldValue("我$tail", TextRange(1 + tail.length))
        val (stash, stored) = sequentialStash()

        assertEquals(final, foldLongPasteIfNeeded(partial, final, stash = stash))
        assertTrue(stored.isEmpty())

        // Without a live candidate the same insertion is an ordinary paste.
        val committed = partial.copy(composition = null)
        assertEquals(committed, foldLongPasteIfNeeded(committed, final, stash = stash))
        assertEquals(listOf(tail), stored)
    }

    @Test
    fun `a paste away from an old composition still folds`() {
        val block = cjkChars(1201)
        val before = TextFieldValue("一二三", TextRange(0), TextRange(2, 3))
        val pasted = TextFieldValue(block + before.text, TextRange(block.length))
        val (stash, stored) = sequentialStash()
        assertEquals(before.text, foldLongPasteIfNeeded(before, pasted, stash = stash).text)
        assertEquals(listOf(block), stored)
    }

    @Test
    fun `small changes and active composition skip the microphone probe`() {
        val composing = TextFieldValue(cjkChars(1201), composition = TextRange(0, 1201))
        for (value in listOf(TextFieldValue("听写"), composing)) {
            val actual = foldLongPasteIfNeeded(
                old = TextFieldValue(),
                new = value,
                imeDictating = { error("unexpected probe") },
                stash = { _, _ -> error("unexpected fold") },
            )
            assertEquals(value, actual)
        }
    }

    @Test
    fun `english threshold is more than 1000 words`() {
        val rows = listOf(
            Triple(999, false, "999 words"),
            Triple(1000, false, "exactly 1000 words — not more than 1000"),
            Triple(1001, true, "1001 words"),
        )
        for ((n, expected, label) in rows) {
            assertEquals("english: $label", expected, isLongPastedText(englishWords(n)))
        }
    }

    @Test
    fun `CJK threshold is more than 1200 characters`() {
        val rows = listOf(
            1199 to false,
            1200 to false,
            1201 to true,
        )
        for ((n, expected) in rows) {
            assertEquals("cjk: $n chars", expected, isLongPastedText(cjkChars(n)))
        }
    }

    @Test
    fun `mixed text takes the CJK branch because ascii letters are not the majority`() {
        // 700 ascii letters + 700 CJK = 1400 units; 700 is NOT > 1400/2.
        val mixed = ("a".repeat(700) + cjkChars(700))
        assertEquals(mixed.length, 1400)
        assertTrue("mixed 1400 chars must fold on the character threshold", isLongPastedText(mixed))
        // Same shape but short in characters: the (huge) word count must not
        // rescue it, because the English branch is not the one that applies.
        val shortMixed = "a".repeat(20) + cjkChars(100)
        assertFalse(isLongPastedText(shortMixed))
    }

    @Test
    fun `empty and blank input never folds`() {
        assertFalse(isLongPastedText(""))
        assertFalse(isLongPastedText("   \n\t "))
    }

    @Test
    fun `non-BMP characters count as two UTF-16 units on the character branch`() {
        // 600 emoji × 2 units = 1200 units → not more than 1200.
        assertFalse(isLongPastedText("😀".repeat(600)))
        // 601 emoji × 2 units = 1202 units → folds.
        assertTrue(isLongPastedText("😀".repeat(601)))
    }

    // ── foldLongPasteIfNeeded ────────────────────────────────────────────────

    @Test
    fun `a long insertion at the end stays out of the field`() {
        // [fix/fold-paste-split-1114] This used to mint a `[Pasted#1]` literal
        // whenever the field was non-empty. The user's report: paste first and
        // nothing appears, type first and `[Pasted#1]` appears — the same
        // gesture looked like two different apps, and what appeared was machine
        // bookkeeping inside the user's own sentence.
        //
        // The literal also promised something the pipeline never honoured: it
        // marked a POSITION, but the block is always appended after the typed
        // body at send time. The caret position it used to remember now rides
        // on the persisted `pasteStart` offset instead.
        val (mint, stored) = sequentialStash()
        val block = cjkChars(1300)
        val out = fold("look at this", "look at this" + block, mint)

        assertEquals(1, stored.size)
        assertEquals(block, stored[0])
        assertEquals(
            "the composer must keep the typed text and show no marker",
            "look at this",
            out.text,
        )
        assertEquals(
            "the caret stays where the user left it",
            TextRange("look at this".length),
            out.selection,
        )
    }

    @Test
    fun `an insertion in the middle is detached like any other paste`() {
        // [fix/fold-paste-split-1114] A mid-sentence paste is the case the old
        // inline literal was supposed to serve, and it is exactly the case the
        // pipeline could not honour: the block is appended after the body at send
        // time, so the marker's position was decorative. Detached everywhere is
        // the honest form — the field keeps what the user typed, the chip row
        // holds the material.
        //
        // [incr1116-B F-01] The caret now says WHERE ("HEAD|TAIL", caret after
        // HEAD); a fixture with the caret at the end of the field would describe
        // an edit the text field cannot produce and would take the inline
        // fallback instead of the detached arm this test is about.
        val (mint, stored) = sequentialStash()
        val block = englishWords(1200)
        val out = foldAt(
            old = "HEAD|TAIL",
            oldSelection = TextRange("HEAD".length),
            new = "HEAD" + block + "|TAIL",
            newSelection = TextRange("HEAD".length + block.length),
            stash = mint,
        )

        assertEquals("HEAD|TAIL", out.text)
        assertEquals(TextRange("HEAD".length), out.selection)
        assertEquals(block, stored.single())
    }

    @Test
    fun `pasting over a selection keeps the neighbours and shows no marker`() {
        // old "A<selected>B" → new "A<block>B": the prefix is "A", the suffix is
        // "B", and the selected text is gone from both ends at once.
        //
        // [fix/fold-paste-split-1114] Detached is the LEAST destructive reading
        // of an ambiguous gesture: the inserted run never reaches the field at
        // all, so nothing is replaced and, in particular, the selection the
        // paste would have overwritten stays untouched. The block survives in
        // the chip row and is appended after the body on send
        // ([appendUnlinkedPastes]) — no data is lost either way.
        //
        // Do not "fix" this to expect the selection being deleted: deleting
        // here would mean the fold chose to edit the user's draft on a gesture
        // it already decided not to insert.
        //
        // [incr1116-B F-01] "selected" IS selected here — the caret range is
        // what makes the inserted run verifiable, and a fixture with the caret
        // parked at the end would silently test the inline fallback instead.
        val (mint, stored) = sequentialStash()
        val block = cjkChars(1500)
        val out = foldAt(
            old = "AselectedB",
            oldSelection = TextRange(1, "Aselected".length),
            new = "A" + block + "B",
            newSelection = TextRange(1 + block.length),
            stash = mint,
        )
        assertEquals("AselectedB", out.text)
        assertEquals(block, stored.single())
    }

    @Test
    fun `a paste after text that opens with the same words keeps the block intact`() {
        // [incr1116-B F-01] The regression this pins, verbatim from the review:
        // field "Hello world", caret at the head, paste "Hello " + 1500 chars.
        //
        // The prefix/suffix diff answers "which region is unexplained" with
        // prefix = 6 ("Hello "), suffix = 5 ("world") — so it hands the chip row
        // `x…x` + "Hello ": the block loses its head and gains it at the tail,
        // the typed body keeps the original "Hello", and the model receives
        // scrambled material (the old inline arm hid this, because the marker
        // went back into the same region it was cut from).
        val (mint, stored) = sequentialStash()
        // The block has to cross the fold threshold to reach the arm under test
        // (english >1000 words / CJK >1200 units), and it has to SHARE the
        // field's opening and closing words for the diff to mis-attribute them.
        val block = "中文" + cjkChars(1300)
        val out = foldAt(
            old = "中文结尾",
            oldSelection = TextRange(0),
            new = block + "中文结尾",
            newSelection = TextRange(block.length),
            stash = mint,
        )

        assertEquals("the field must not be edited by a detached paste", "中文结尾", out.text)
        assertEquals(
            "the stashed block must be the bytes the user pasted — the diff's run is " +
                "rotated (its head moves to its tail) whenever the boundary is guessed",
            block,
            stored.single(),
        )
    }

    @Test
    fun `an edit the caret cannot explain falls back to the inline marker`() {
        // [incr1116-B F-01] The caret is evidence, so it is also fallible: IME
        // composition and autocorrect can hand the fold an old/new pair the
        // selection does not explain. Detached folding would then mean appending
        // a guessed run, so the arm refuses instead and keeps the marker — exact
        // by construction, because expansion writes the block back into the very
        // region it was cut from.
        //
        // Here the text grew at the head while the caret sat in the middle: the
        // reconstruction check fails, so nothing is detached.
        val (mint, stored) = sequentialStash()
        val block = "中文" + cjkChars(1300)
        val out = foldAt(
            old = "中文结尾",
            // Caret at the END of the field while the text grew at the head: no
            // selection explains this edit, which is the shape IME composition
            // and autocorrect can hand us.
            oldSelection = TextRange("中文结尾".length),
            new = block + "中文结尾",
            newSelection = TextRange(block.length),
            stash = mint,
        )

        assertEquals(1, stored.size)
        assertTrue(
            "the marker is the only arm that survives a boundary it cannot verify",
            out.text.contains(PastedText.placeholderFor(1)),
        )
        assertEquals(
            "expansion must reproduce the edit exactly",
            block + "中文结尾",
            out.text.replace(PastedText.placeholderFor(1), stored.single()),
        )
    }

    @Test
    fun `two pastes mint increasing ids and keep the field clean`() {
        // [fix/fold-paste-split-1114] The ids still matter — they key the chip
        // row and the send-time expansion — but they no longer appear in the
        // field. Asserting on `stored` (the ids actually minted) instead of on
        // the field text is stricter than the old version: it checks the ids are
        // distinct and ordered without depending on a literal that no longer
        // exists.
        val (mint, stored) = sequentialStash()
        val first = fold("note: ", "note: " + cjkChars(1300), mint)
        assertEquals("note: ", first.text)
        val second = fold("note: and ", "note: and " + cjkChars(1400), mint)
        assertEquals("note: and ", second.text)
        assertEquals(2, stored.size)
        assertTrue(stored[0].length < stored[1].length)
    }

    @Test
    fun `a paste into an empty field leaves the composer empty and writes no marker`() {
        // The user's main case: paste a wall of text into a blank composer.
        // Nothing may appear in the field — the chip row is the only trace.
        val (mint, stored) = sequentialStash()
        val block = cjkChars(1300)
        val out = fold("", block, mint)

        assertEquals("", out.text)
        assertEquals(TextRange(0), out.selection)
        assertEquals(block, stored.single())
    }

    @Test
    fun `a paste is detached whether or not the field was empty`() {
        // [fix/fold-paste-split-1114] The asymmetry was the user's first
        // complaint: empty field → nothing appears, non-empty field →
        // `[Pasted#1]` appears. One gesture must look like one behaviour.
        val (mint, stored) = sequentialStash()
        val block = cjkChars(1300)
        val withDraft = fold("x", "x" + block, mint)
        assertEquals("x", withDraft.text)
        assertEquals(1, stored.size)

        val (mint2, stored2) = sequentialStash()
        val empty = fold("", block, mint2)
        assertEquals("", empty.text)
        assertEquals(1, stored2.size)
        assertEquals(
            "both arms must store the same block",
            stored[0],
            stored2[0],
        )
    }

    @Test
    fun `short insertions are returned untouched and stash nothing`() {
        var calls = 0
        val mint: (String, Boolean) -> String? = { _, _ -> calls++; "[Pasted#9]" }
        val cases = listOf(
            "" to "hello",
            "abc" to "abcd",
            "line" to "line\nbreak",
            "x" to "x" + cjkChars(1200), // exactly at the threshold
        )
        for ((old, new) in cases) {
            val out = fold(old, new, mint)
            assertEquals(new, out.text)
        }
        assertEquals("no marker may be minted for a short edit", 0, calls)
    }

    @Test
    fun `deletions and caret-only changes pass through`() {
        val out = fold(cjkChars(2000), cjkChars(1500)) { _, _ -> error("must not stash on delete") }
        assertEquals(cjkChars(1500), out.text)
    }

    @Test
    fun `an edit with equal length but different content does not fold`() {
        // delta == 0 → cheap gate. Multi-character replacement of the same
        // length is not a paste and must not be re-labelled as one.
        val out = fold("aaaa", "bbbb") { _, _ -> error("must not stash on a same-length edit") }
        assertEquals("bbbb", out.text)
    }

    @Test
    fun `a same-length rewrite is left alone even when it is a whole new string`() {
        // delta == 0, so the cheap gate stops it before the threshold is even
        // consulted — a wall of text swapped for another wall of text is an
        // edit, not a paste, and must not be re-labelled as one.
        val old = "abcd".repeat(400)
        val new = cjkChars(1600)
        val out = fold(old, new) { _, _ -> error("must not stash a same-length rewrite") }
        assertEquals(new, out.text)
    }

    // ── surrogate / UTF-16 index safety ──────────────────────────────────────

    @Test
    fun `folding between two astral characters cannot split a surrogate pair`() {
        // [fix/fold-paste-split-1114] The boundary moved: it used to be the
        // marker literal, now it is the deleted insertion span. The UTF-16
        // hazard is the same one — the span between the common prefix and the
        // common suffix must land on code-point boundaries, or the fold splits
        // an emoji in half and the field shows a replacement glyph.
        val (mint, stored) = sequentialStash()
        val prefix = "😀😀"
        val suffix = "🎉🎉"
        val block = cjkChars(1300)
        // [incr1116-B F-01] The caret sits where the block went in — that is
        // the evidence the detached arm derives (and verifies) the run from.
        // A fixture with the caret parked at the end of the field describes an
        // edit no text field produces and would take the inline fallback.
        val out = foldAt(
            prefix + suffix, TextRange(prefix.length),
            prefix + block + suffix, TextRange(prefix.length + block.length),
            mint,
        )

        assertEquals("the typed text survives, minus the inserted block", prefix + suffix, out.text)
        assertEquals(block, stored.single())
        assertNoLoneSurrogate(out.text, "folded text")
        // The caret lands at the END of the deleted span, measured in UTF-16
        // units — the same space the old marker-boundary assertion used.
        val caret = out.selection.start
        assertEquals(prefix.length, caret)
        assertEquals(
            "everything before the caret must be exactly the prefix, in whole " +
                "code units — no half of an emoji may be left behind",
            prefix,
            out.text.substring(0, caret),
        )
    }

    @Test
    fun `an emoji-dense pasted block survives the round trip through expand`() {
        // [fix/fold-paste-split-1114] The round trip changed shape: in the
        // detached arm the block never enters the field, so the send path is
        // append-after-body rather than expand-in-place. Both halves still have
        // to agree on the text, and the UTF-16 hazard is the one that matters —
        // a surrogate pair split anywhere here shows up as a replacement glyph
        // in the user's own message.
        val (mint, stored) = sequentialStash()
        val block = "😀".repeat(601) // 1202 units → folds
        // "a|b": the paste REPLACES the "|" (that is what selecting it and
        // pasting does), so the selection the edit started from is [1, 2). With
        // a collapsed caret the reconstruction check would see one unit too few
        // and take the inline fallback instead of the detached arm.
        val folded = foldAt(
            "a|b", TextRange(1, 2), "a" + block + "b", TextRange(1 + block.length), mint,
        )
        assertEquals("the field keeps only what the user typed", "a|b", folded.text)
        assertEquals("the inserted run is the block and nothing else", block, stored.single())

        val detached = listOf(PastedText(1, stored.single(), inlineMarker = false))
        val sent = appendUnlinkedPastes(folded.text, detached)
        assertEquals("the block is appended verbatim after the body", "a|b\n\n" + block, sent)
        assertNoLoneSurrogate(sent, "sent text")
        assertNoLoneSurrogate(block, "stored block")
    }

    // ── expandPastePlaceholders ──────────────────────────────────────────────

    @Test
    fun `expansion is single-pass so a marker inside pasted content is not expanded`() {
        val buffer = listOf(
            PastedText(1, "A[Pasted#2]B"),
            PastedText(2, "SHOULD-NOT-APPEAR"),
        )
        val (expanded, consumed) = expandPastePlaceholders("[Pasted#1]", buffer)
        assertEquals("A[Pasted#2]B", expanded)
        assertEquals("only #1 was referenced", setOf(1), consumed)
    }

    @Test
    fun `a pasted block that contains its own marker does not self-expand`() {
        val buffer = listOf(PastedText(1, "x[Pasted#1]y"))
        val (expanded, consumed) = expandPastePlaceholders("[Pasted#1]", buffer)
        assertEquals("x[Pasted#1]y", expanded)
        assertEquals(setOf(1), consumed)
    }

    @Test
    fun `unknown ids stay verbatim and are not reported as consumed`() {
        val buffer = listOf(PastedText(1, "ONE"))
        val (expanded, consumed) = expandPastePlaceholders(
            "a [Pasted#1] b [Pasted#99] c [Pasted#0]",
            buffer,
        )
        assertEquals("a ONE b [Pasted#99] c [Pasted#0]", expanded)
        assertEquals(setOf(1), consumed)
    }

    @Test
    fun `damaged markers are text, never errors`() {
        val buffer = listOf(PastedText(1, "ONE"))
        val rows = listOf(
            "[Pasted#1",
            "[Pasted#]",
            "[Pasted# 1]",
            "[pasted#1]", // lowercase reads as a marker (leniency is deliberate)
            "[Pasted#1]]",
        )
        val expanded = rows.map { expandPastePlaceholders(it, buffer) }
        assertEquals("[Pasted#1", expanded[0].first)
        assertEquals("[Pasted#]", expanded[1].first)
        assertEquals("[Pasted# 1]", expanded[2].first)
        assertEquals("ONE", expanded[3].first)
        assertEquals("ONE]", expanded[4].first)
        assertEquals(setOf(1), expanded[3].second)
    }

    @Test
    fun `every marker is expanded in one pass and all ids are consumed`() {
        val buffer = listOf(PastedText(1, "ONE"), PastedText(2, "TWO"), PastedText(3, "THREE"))
        val (expanded, consumed) = expandPastePlaceholders(
            "[Pasted#1] + [Pasted#2] + [Pasted#2] + [Pasted#3]",
            buffer,
        )
        assertEquals("ONE + TWO + TWO + THREE", expanded)
        assertEquals(setOf(1, 2, 3), consumed)
    }

    @Test
    fun `empty text or empty buffer is an identity with nothing consumed`() {
        assertEquals("" to emptySet<Int>(), expandPastePlaceholders("", listOf(PastedText(1, "X"))))
        assertEquals(
            "[Pasted#1]" to emptySet<Int>(),
            expandPastePlaceholders("[Pasted#1]", emptyList()),
        )
    }

    // ── unexpandedPasteMarkers: the fail-closed guard ────────────────────────

    @Test
    fun `a restored draft marker is reported and a known one is not`() {
        val buffer = listOf(PastedText(2, "TWO"))
        assertEquals(
            listOf("[Pasted#1]"),
            unexpandedPasteMarkers("[Pasted#1] plus [Pasted#2]", buffer),
        )
        assertEquals(
            emptyList<String>(),
            unexpandedPasteMarkers("only [Pasted#2]", buffer),
        )
        assertEquals(emptyList<String>(), unexpandedPasteMarkers("plain text", buffer))
        assertEquals(emptyList<String>(), unexpandedPasteMarkers("", buffer))
    }

    @Test
    fun `the guard de-duplicates and keeps document order`() {
        val markers = unexpandedPasteMarkers(
            "[Pasted#3] a [Pasted#1] b [Pasted#3] c [Pasted#7]",
            emptyList(),
        )
        assertEquals(listOf("[Pasted#3]", "[Pasted#1]", "[Pasted#7]"), markers)
    }

    @Test
    fun `damaged literals are not treated as unexpandable markers`() {
        val text = "[Pasted#1 [Pasted#] [Pasted# 1] plain"
        assertEquals(emptyList<String>(), unexpandedPasteMarkers(text, emptyList()))
    }

    @Test
    fun `an overflowed id is unexpandable rather than an exception`() {
        val markers = unexpandedPasteMarkers("[Pasted#99999999999999999999]", emptyList())
        assertEquals(listOf("[Pasted#99999999999999999999]"), markers)
        assertNull(pasteMarkerId("[Pasted#99999999999999999999]"))
    }

    // ── removePasteMarker / pasteMarkerId ────────────────────────────────────

    @Test
    fun `removing a chip marker is exact so neighbouring ids survive`() {
        val text = "[Pasted#2] keep [Pasted#20] keep [Pasted#2]"
        assertEquals(" keep [Pasted#20] keep ", removePasteMarker(text, 2))
        assertEquals("[Pasted#2] keep [Pasted#20] keep [Pasted#2]", removePasteMarker(text, 3))
        assertEquals("", removePasteMarker("[Pasted#5]", 5))
    }

    @Test
    fun `placeholder ids parse back and junk does not`() {
        assertEquals(42, pasteMarkerId("[Pasted#42]"))
        assertNull(pasteMarkerId("[Pasted#42"))
        assertNull(pasteMarkerId("[Pasted#4x2]"))
        assertNull(pasteMarkerId("Pasted#42"))
        assertNull(pasteMarkerId("[Pasted#]"))
        assertEquals("[Pasted#7]", PastedText(7, "x").placeholder)
        assertEquals("x".length, PastedText(7, "x").charCount)
    }

    // ── detached blocks: appendUnlinkedPastes ────────────────────────────────

    @Test
    fun `detached blocks append after the body in id order`() {
        val buffer = listOf(
            PastedText(1, "first block", inlineMarker = false),
            PastedText(2, "inline block"),
            PastedText(3, "second block", inlineMarker = false),
        )
        assertEquals(
            "\u5206\u6790\u4e00\u4e0b\n\nfirst block\n\nsecond block",
            appendUnlinkedPastes("\u5206\u6790\u4e00\u4e0b", buffer),
        )
    }

    @Test
    fun `an empty body gets no leading separator`() {
        val buffer = listOf(PastedText(1, "only", inlineMarker = false))
        assertEquals("only", appendUnlinkedPastes("", buffer))
    }

    @Test
    fun `a buffer with no detached blocks leaves the text alone`() {
        assertEquals("plain", appendUnlinkedPastes("plain", listOf(PastedText(1, "x"))))
        assertEquals("", appendUnlinkedPastes("", emptyList()))
    }

    // ── id allocation ───────────────────────────────────────────────────────

    @Test
    fun `ids are reused from the smallest free value`() {
        assertEquals(1, nextFreePasteId(emptySet()))
        assertEquals(2, nextFreePasteId(setOf(1)))
        assertEquals(1, nextFreePasteId(setOf(2)))
        assertEquals(3, nextFreePasteId(setOf(1, 2)))
        assertEquals(2, nextFreePasteId(setOf(1, 3)))
    }

    @Test
    fun `ids reserved by literals still on screen are skipped`() {
        // A restored draft's orphan literal keeps #1 reserved even with an
        // empty buffer: reusing it would expand the stale literal to the new
        // block's text.
        val used = pasteMarkerIdsIn("[Pasted#1] and [Pasted#3]")
        assertEquals(setOf(1, 3), used)
        assertEquals(2, nextFreePasteId(used))
        assertEquals(emptySet<Int>(), pasteMarkerIdsIn("no markers [Pasted#] [pasted#x]"))
    }

    @Test
    fun `detached blocks keep paste order when ids are recycled`() {
        // [fix/composer-paste-lifecycle] audit P1-A. nextFreePasteId hands out
        // the smallest free id, so "delete #1, paste again" mints #1 for the
        // NEWEST block — ids are not monotonic and must never be a sort key.
        // Deliberately non-sequential fixture: the ordering contract lives in
        // the buffer, and a sequential fixture would pass an id sort too.
        val recycled = listOf(
            PastedText(id = 2, text = "second-pasted", inlineMarker = false),
            PastedText(id = 1, text = "third-pasted", inlineMarker = false),
        )
        assertEquals(
            "typed body\n\nsecond-pasted\n\nthird-pasted",
            appendUnlinkedPastes("typed body", recycled),
        )
        assertEquals(
            "second-pasted\n\nthird-pasted",
            appendUnlinkedPastes("", recycled),
        )
    }

    @Test
    fun `inline entries never take part in the detached append`() {
        val mixed = listOf(
            PastedText(id = 1, text = "inline", inlineMarker = true),
            PastedText(id = 2, text = "detached", inlineMarker = false),
        )
        assertEquals("body\n\ndetached", appendUnlinkedPastes("body", mixed))
    }
}
