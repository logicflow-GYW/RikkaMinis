package com.rikkaminis.app.sandbox.offload

import com.rikkaminis.app.data.SessionHistoryPolicy

/** Strict destructive argv grammar; existing four query/send grammars are untouched. */
internal fun sessionHistoryArgumentsProblem(sub: String, raw: List<String>, args: OffloadArgs): String? {
    if (sub !in setOf("candidates", "delete")) return null
    if (args.positional != listOf(sub)) return "Unexpected positional argument"
    val switches = setOf("dry-run", "compact", "q", "quiet", "help", "h")
    val values = if (sub == "delete") setOf("ids") else setOf("limit", "cursor")
    val seen = mutableSetOf<String>()
    var i = 0
    while (i < raw.size) {
        val token = raw[i++]
        if (token == sub) continue
        if (!token.startsWith('-') || token == "--") return "Unexpected positional argument"
        val key = token.trimStart('-').substringBefore('=')
        if (!seen.add(key)) return "Duplicate option --$key"
        if (key in switches) {
            if ('=' in token || (key == "dry-run" && sub != "delete")) return "Invalid switch --$key"
        } else if (key in values) {
            val value = if ('=' in token) token.substringAfter('=') else raw.getOrNull(i++)
            if (value.isNullOrEmpty() || value.startsWith('-')) return "--$key needs a value"
        } else return "Unknown option --$key"
    }
    if (sub == "delete") {
        return runCatching { SessionHistoryPolicy.ids(args.get("ids") ?: error("--ids is required")); null }
            .getOrElse { it.message ?: "Invalid IDs" }
    }
    val limit = args.get("limit")
    if (limit != null && (limit.toIntOrNull() ?: 0) !in 1..100) return "--limit must be in 1..100"
    return runCatching { args.get("cursor")?.let { SessionHistoryPolicy.Cursor.decode(it) }; null }
        .getOrElse { "Invalid cursor" }
}
