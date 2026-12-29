package com.rikkaminis.app.ui.chat

/**
 * [incr1117-B F-03] What the paste row must look like when edit mode is entered.
 *
 * @property snapshot what `cancelEdit()` hands back — the user's draft, captured
 *   ONCE, on the first entry. A repeated entry (editing B without leaving A)
 *   keeps the original snapshot: the row visible while editing A is A's refolded
 *   chip, which is exactly what must NOT become the draft.
 * @property live the chips the composer holds while editing — always empty.
 *   Entering edit mode means "the composer represents this turn", the same way
 *   the attachment branch replaces `_attachments` with the restaged set; the
 *   edited turn's own paste is put back by the refold that follows, not by
 *   carrying anything over.
 *
 * The defect this replaces: re-entry assigned `live = snapshot`, so the draft's
 * detached blocks sat in the row next to the edited turn's. `stashPastedText`
 * appended B's block after them, and `expandPastedTextWithSplit` consumes EVERY
 * detached block at send time — the unsent draft paste was written permanently
 * into history message B.
 */
internal data class EditPastesEntry(
    val snapshot: List<PastedText>,
    val live: List<PastedText>,
)

/**
 * [incr1118 D1-F02] What the paste row must look like after `cancelEdit()`.
 *
 * The snapshot was taken while the composer still held the DRAFT: an inline
 * chip's `[Pasted#N]` literal sat in the draft text at a caret the user chose.
 * Entering edit mode replaced that text with the edited turn's prefill, and the
 * exit path clears the field on the way out (the prefill is not the draft) —
 * so the literal is gone while the block is not.
 *
 * An inline row without its literal is unexpandable: [expandPastePlaceholders]
 * matches literals only, [appendUnlinkedPastes] takes detached rows only, and
 * [unexpandedPasteMarkers] has nothing to complain about. The chip renders, the
 * send succeeds, the content is GONE. Re-typing the literal to "fix" that would
 * put noise in a field the user just emptied; the honest shape is the detached
 * arm — no literal, block appended after the body — which is exactly how the
 * same paste would travel if it were pasted today.
 *
 * Rule: keep an entry inline only when the composer still carries its literal
 * (a caller that cancels without clearing the field keeps the old shape).
 */
internal fun pastesAfterCancelEdit(
    snapshot: List<PastedText>,
    liveText: String,
): List<PastedText> = snapshot.map { entry ->
    if (entry.inlineMarker && entry.placeholder !in liveText) entry.copy(inlineMarker = false) else entry
}

/**
 * [incr1118 D2-F02] Which paste chips a "Move to…" transfer must carry.
 *
 * `PendingTransfer` used to ship the field text and the attachments only. The
 * source expands its inline markers into the text before stashing
 * ([ChatViewModel.expandPastedText] consumes every entry it can resolve), so
 * what is left in the buffer are the blocks that are NOT in the text: detached
 * pastes (the common "paste a report, then type an instruction" draft) and
 * orphan rows whose literal the user deleted. Both were dropped on the floor —
 * the source's `clearComposerInput()` then emptied the buffer, so the material
 * was unrecoverable and the target session silently sent the instruction alone.
 *
 * They travel as detached rows: nothing in the transferred text references
 * them, so the target appends them after the body on send (the documented
 * "body, then material" order) and no re-written literal can collide with the
 * target session's own chips.
 */
internal fun pastesCarriedByMove(
    pastes: List<PastedText>,
    movedText: String,
): List<PastedText> = pastes.filter { entry ->
    // An inline row whose literal is still in the moved text was already
    // carried BY the text — carrying the block again would send it twice.
    !(entry.inlineMarker && entry.placeholder in movedText)
}.map { entry ->
    if (entry.inlineMarker) entry.copy(inlineMarker = false) else entry
}

/** @see EditPastesEntry */
internal fun editPastesOnEnter(
    current: List<PastedText>,
    snapshot: List<PastedText>?,
): EditPastesEntry = EditPastesEntry(
    snapshot = snapshot ?: current.toList(),
    live = emptyList(),
)

/**
 * [incr1117-B F-03b] Did this drained system share put anything in the composer?
 *
 * The share drain used to call `markShareInjected()` unconditionally. When every
 * item failed to land — the staged file is gone, the byte copy threw, or the
 * shared "text" is whitespace — the flag was armed over an empty draft, so
 * `MoveToCapsuleGate.observeFrame` could never latch `sawContent` and therefore
 * could never spend the arm: the "Move to…" pill reappeared over the next
 * unrelated draft the user typed.
 *
 * @param attachmentLanded which attachment items `addAttachmentFromStagedShare`
 *   actually added (its return value, not its intent).
 */
internal fun shareDrainLanded(
    items: List<com.rikkaminis.app.share.PendingShare.Item>,
    attachmentLanded: (com.rikkaminis.app.share.PendingShare.Item) -> Boolean,
): Boolean = items.any { item ->
    when (item.kind) {
        com.rikkaminis.app.share.PendingShare.Item.Kind.INLINE_TEXT -> item.value.isNotBlank()
        com.rikkaminis.app.share.PendingShare.Item.Kind.ATTACHMENT -> attachmentLanded(item)
    }
}
