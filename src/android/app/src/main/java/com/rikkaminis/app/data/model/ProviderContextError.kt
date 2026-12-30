package com.rikkaminis.app.data.model

/** Shared by the model service and the chat engine. Only numbers cross the process
 * boundary when the provider error is wrapped in a generic stream failure. */
internal fun isContextCapacityError(detail: String): Boolean {
    val desc = detail.lowercase()
    // [fix/audit-0917-b9] "max_tokens" was dropped: it appears in OUTPUT
    // parameter errors ("max_tokens must be at most N") which halving the
    // input does NOT fix — classifying them here sent the retry loop into
    // repeated non-converging halvings. True input-overflow texts are all
    // covered by the remaining substrings (context window / context length /
    // too many tokens / prompt is too long / …). Deliberate deviation from
    // the iOS implementation this was mirrored from.
    return desc.contains("too many tokens") ||
        desc.contains("context length") ||
        desc.contains("content is too long") ||
        desc.contains("exceeds the model") ||
        desc.contains("request too large") ||
        desc.contains("prompt is too long") ||
        desc.contains("token limit") ||
        desc.contains("context window") ||
        desc.contains("context_window_exceeded") ||
        desc.contains("maximum prompt length is") ||
        desc.contains("maximum input length is")
}

internal fun reportedContextWindow(detail: String?): Int? {
    if (detail.isNullOrBlank()) return null
    val text = detail.lowercase()
    // A request's own token count is NOT a limit — the 400-teacher
    // parse in AgentLoopEngine already reads that ("at least N input
    // tokens"). Requiring a limit-ish word in front keeps the two apart.
    val patterns = listOf(
        Regex("""maximum context length is\s+(\d{3,})"""),
        Regex("""maximum (?:prompt|input) length is\s+(\d{3,})"""),
        Regex("""context window of\s+(\d{3,})"""),
        Regex("""context[ _]window[^0-9]{0,40}?(\d{3,})"""),
        Regex("""(?:at most|max(?:imum)? (?:of )?)\s*(\d{3,})\s*tokens"""),
        Regex("""limit[^0-9]{0,20}(\d{3,})"""),
    )
    for (p in patterns) {
        val v = p.find(text)?.groupValues?.get(1)?.toIntOrNull()
        if (v != null && v >= 1_000) return v
    }
    return null
}
