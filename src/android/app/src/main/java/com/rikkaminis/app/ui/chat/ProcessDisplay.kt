package com.rikkaminis.app.ui.chat

/** The two remaining inline presentations for execution blocks. */
enum class ProcessDisplay(val wireToken: String) {
    /** Fold consecutive tool calls into inline summary rows. */
    FOLDED("folded"),

    /** Render thinking and tools inline without folding tool runs. */
    EXPANDED("expanded");

    companion object {
        fun fromWireToken(token: String?): ProcessDisplay? =
            values().firstOrNull { it.wireToken == token }
    }
}

/**
 * Resolve the string preference while preserving the old boolean setting.
 * The removed `panel` token deliberately falls back to the default folded
 * presentation, regardless of the stale legacy key. This is read-only: the
 * legacy key remains available to backup restore.
 */
fun resolveProcessDisplay(
    stored: String?,
    legacyPresent: Boolean,
    legacyValue: Boolean,
): ProcessDisplay {
    ProcessDisplay.fromWireToken(stored)?.let { return it }
    if (stored == "panel") return ProcessDisplay.FOLDED
    return when {
        legacyPresent && !legacyValue -> ProcessDisplay.EXPANDED
        else -> ProcessDisplay.FOLDED
    }
}
