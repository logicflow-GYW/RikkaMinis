package com.rikkaminis.app.data

/** Shared by transcript restoration and message search. Keep display cleanup
 * separate from the CLI transcript's media and tool summaries. */
internal object MessageDisplayText {
    /** Regex matching `<system-reminder>…</system-reminder>` blocks (DOTALL). */
    private val systemReminderRegex: Regex =
        Regex("\\s*<system-reminder>.*?</system-reminder>\\s*", RegexOption.DOT_MATCHES_ALL)

    /**
     * (was ChatViewModel.stripSystemReminders)
     * Remove `<system-reminder>…</system-reminder>` blocks from display text.
     * No-op when the text contains no `<system-reminder>` tag.
     */
    fun stripSystemReminders(text: String): String =
        if (!text.contains("<system-reminder>")) text
        else systemReminderRegex.replace(text, "")

    /**
     * (was ChatViewModel.stripAttachedFilesXml)
     * Remove `<user-attached-files>…</user-attached-files>` XML inventory from
     * display text. No-op when the tag is absent.
     */
    fun stripAttachedFilesXml(text: String): String {
        val startIdx = text.indexOf("<user-attached-files>")
        if (startIdx < 0) return text
        val endTag = "</user-attached-files>"
        val endIdx = text.indexOf(endTag, startIdx)
        return if (endIdx >= 0) {
            text.substring(0, startIdx) + text.substring(endIdx + endTag.length)
        } else {
            text.substring(0, startIdx)
        }
    }

    /** Merge the two display strips; trim only when something was actually stripped. */
    fun clean(text: String): String {
        val out = stripAttachedFilesXml(stripSystemReminders(text))
        return if (out != text) out.trim() else out
    }

    /** Current bridge wording — MUST stay byte-identical to the string
     *  written in ChatViewModel.injectQueuedPromptsAsNewTurn. */
    private const val INTERNAL_BRIDGE_TEXT =
        "(Interrupted mid-task by a new user message. Decide based on the new " +
            "message and overall context whether the prior task should continue — do " +
            "not forget or abandon it unless the user explicitly says to stop, or the " +
            "new message makes clear it is no longer needed.)"

    /**
     * Every bridge text this app has ever generated. Matching only the
     * current constant would miss a message produced by an OLDER build
     * carrying the previous wording — exactly the leak class iOS hit after
     * its 2026-07-23 wording change (d2e111e9). Match against the full set
     * so old and new bridges are both recognized. Mirrors iOS
     * `RawMessage.internalBridgeTexts`.
     */
    private val INTERNAL_BRIDGE_TEXTS = listOf(
        INTERNAL_BRIDGE_TEXT,
        // Pre-2026-07-23 wording.
        "(Interrupted mid-task to handle your new message. Will return to the prior task after.)",
    )

    /** True when [text] is any known internal-bridge string. Trims
     *  leading/trailing whitespace to tolerate encoding drift from any
     *  round-trip, matching iOS `RawMessage.isInternalBridgeText`. */
    fun isInternalBridgeText(text: String): Boolean {
        val trimmed = text.trim()
        return INTERNAL_BRIDGE_TEXTS.any { trimmed == it }
    }
}
