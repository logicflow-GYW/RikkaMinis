package com.rikkaminis.app.backup

import org.json.JSONObject
import org.json.JSONTokener

/** Side-effect-free admission shared by local restore and WebDAV fetch. */
internal object BackupPayload {
    const val MAX_BYTES = 64L * 1024 * 1024
    const val VERSION = 1

    fun parse(json: String, maxBytes: Long = MAX_BYTES): JSONObject {
        require(maxBytes >= 0 && utf8Length(json) <= maxBytes) { "Backup exceeds the size limit ($maxBytes bytes)" }
        val root = try {
            val tokener = JSONTokener(json)
            val value = tokener.nextValue() as? JSONObject
                ?: throw IllegalArgumentException("Backup root is not a JSON object")
            while (tokener.more()) {
                require(tokener.next().isWhitespace()) { "Unexpected data after backup document" }
            }
            value
        } catch (e: Exception) {
            throw IllegalArgumentException("Malformed backup JSON: ${e.message}", e)
        }
        require(root.optString("format") == "openminis.config.backup") { "Not a RikkaMinis backup file" }
        // Pre-versioning backups omitted this key. Explicit versions must be usable integers.
        if (root.has("version")) {
            val version = root.opt("version") as? Number
            require(version != null && version.toDouble() == VERSION.toDouble()) {
                "Unsupported backup format version: ${root.opt("version")}. Update the app or choose another backup."
            }
        }
        return root
    }

    /** Measures without allocating a second document-sized byte array. */
    fun utf8Length(value: CharSequence): Long {
        var bytes = 0L
        var i = 0
        while (i < value.length) {
            val c = value[i]
            bytes += when {
                c.code < 0x80 -> 1
                c.code < 0x800 -> 2
                Character.isHighSurrogate(c) && i + 1 < value.length && Character.isLowSurrogate(value[i + 1]) -> {
                    i++
                    4
                }
                else -> 3
            }
            i++
        }
        return bytes
    }
}
