package com.rikkaminis.app.ui.chat

/** The three ways execution blocks can be presented in an assistant message. */
enum class ProcessDisplay(val wireToken: String) {
    /** Keep the existing status row and process detail sheet. */
    PANEL("panel"),

    /** Fold consecutive tool calls into inline summary rows. */
    FOLDED("folded"),

    /** Render thinking and tools inline without a process projection. */
    EXPANDED("expanded");

    companion object {
        fun fromWireToken(token: String?): ProcessDisplay? =
            values().firstOrNull { it.wireToken == token }
    }
}

/**
 * Resolve the new string preference while preserving the old boolean setting.
 * This is deliberately read-only: migration must never rewrite or delete the
 * legacy key, so backup restore can still see the old value when needed.
 */
fun resolveProcessDisplay(
    stored: String?,
    legacyPresent: Boolean,
    legacyValue: Boolean,
): ProcessDisplay = ProcessDisplay.fromWireToken(stored) ?: when {
    legacyPresent && legacyValue -> ProcessDisplay.PANEL
    legacyPresent -> ProcessDisplay.EXPANDED
    else -> ProcessDisplay.FOLDED
}
