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
}
