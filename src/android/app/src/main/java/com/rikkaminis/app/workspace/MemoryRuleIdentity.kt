package com.rikkaminis.app.workspace

import java.security.MessageDigest

/**
 * Identity of a rule's text, not a judgement of semantic equivalence or authority.
 * Keep case, punctuation and internal spacing: code literals may depend on them.
 */
object MemoryRuleIdentity {
    fun canonicalText(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n').trim()

    fun idFor(text: String): String = MessageDigest.getInstance("SHA-256")
        .digest(canonicalText(text).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /**
     * SHA-256 of the exact bytes, hex-encoded. Distinct from [idFor] on purpose:
     * coverage/version bookkeeping asks "are these the same bytes", not "is this
     * the same rule text", so it must not canonicalise first.
     */
    fun hashOf(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun hashOf(text: String): String = hashOf(text.toByteArray(Charsets.UTF_8))
}
