package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AnthropicReplay
import com.rikkaminis.app.data.model.LLMUsage

/**
 * Pure parts_json / usage-JSON serializers extracted from ChatViewModel
 * (FE-5 route A, byte-stable wire formats).
 *
 * These build the exact on-disk `parts_json` / `token usage` JSON shapes that
 * [com.rikkaminis.app.data.repository.ChatRepository] persists and
 * [ChatViewModelMessageParser.parsePartsJson] reads back. Keeping them as
 * top-level pure functions means the wire format is directly JVM-testable
 * and round-trips (build → parse) can be asserted without a ViewModel.
 *
 * All functions are verbatim moves from ChatViewModel — behavior is
 * byte-for-byte identical to the inline logic they replace.
 */

/**
 * Serialize a turn's [AgentContentPart] list into the on-disk parts_json
 * shape (text + toolUse blocks). Shared by [ChatViewModel.persistAssistantTurn]
 * (the authoritative per-turn row write) and the live session-list preview
 * update ([T-android-session-last-message-live-tool-call]) so both produce
 * an identical payload that [com.rikkaminis.app.data.repository.ChatRepository.extractTextPreview]
 * understands.
 */
internal fun buildAssistantTurnPartsJson(
    parts: List<AgentContentPart>,
    toolBlockMeta: Map<String, AssistantBlock>,
    anthropicReplay: AnthropicReplay? = null,
): String {
    // [fix/session-load-redaction-cost-1123] ONE credential read for the whole
    // parts list. Each single-shot redaction call decrypts every env var and
    // every provider key; this loop used to pay that up to 4x per tool part.
    //
    // Declared at FUNCTION scope, not inside the buildString block: the
    // replay-eligibility argument below is a SIBLING lambda, and CI caught the
    // narrower scope as `Unresolved reference 'snap'` (run 45185943724).
    val snap = com.rikkaminis.app.data.EnvVarRedactor.snapshot()
    // [feat/privacy-mode-toggle-1124] The persisted tool_use payload follows the
    // same switch as the live model view: with Privacy Mode OFF the row keeps
    // the real bytes, so a reload does not hand the model a placeholder in
    // place of an argument it must execute.
    val redact = com.rikkaminis.app.data.EnvVarPrivacyStore.isEnabled
    fun view(text: String): String =
        if (redact) com.rikkaminis.app.data.EnvVarRedactor.redactWithSnapshot(text, snap, null).text else text
    return appendAnthropicReplayPart(buildString {
    append("[")
    // [audit-0917] Track what was actually emitted instead of using the loop
    // index. A skipped part (blank-name ToolUse) left the separator decision
    // for the NEXT part already taken: if part 0 was skipped, part 1 emitted
    // a leading comma → "[,{...}]", and a skipped tail part left a trailing
    // comma. Both are malformed JSON that the persistence reader then fails
    // to parse.
    var emitted = 0
    parts.forEach { part ->
        when (part) {
            is AgentContentPart.Text -> {
                if (emitted++ > 0) append(",")
                append("""{"type":"text","value":${escapeJson(part.text)}}""")
            }
            is AgentContentPart.ToolUse -> {
                // Skip tool_use with blank name — upstream bug guard.
                val name = part.name
                if (name.isBlank()) return@forEach
                if (emitted++ > 0) append(",")
                val inputStr = view(part.input.toString())
                val meta = toolBlockMeta[part.id]
                val desc = view(meta?.toolTitle ?: "")
                val pageURL = view(meta?.browserURL ?: "")
                val imgPath = meta?.imageFilePath ?: ""
                // A failed result alone cannot distinguish a timeout after reload.
                val timeout = if (meta?.toolStatus == ToolBlockStatus.TIMEOUT) ""","timedOut":true""" else ""
                append("""{"type":"toolUse","value":{"toolUseId":${escapeJson(part.id)},"name":${escapeJson(name)},"input":${escapeJson(inputStr)},"description":${escapeJson(desc)},"pageURL":${escapeJson(pageURL)},"imageFilePath":${escapeJson(imgPath)},"thoughtSignature":null$timeout}}""")
            }
            else -> { /* tool_result is persisted via persistToolResultMessage */ }
        }
    }
    append("]")
}, anthropicReplay?.takeIf {
    // Same switch as the payload above: with Privacy Mode OFF nothing was
    // rewritten, so the persisted row is byte-identical to the real request and
    // the capsule stays eligible. With it ON, any hit means the stored copy
    // differs from what the provider actually saw, so the capsule is dropped.
    !redact || parts.filterIsInstance<AgentContentPart.ToolUse>().all { tool ->
        com.rikkaminis.app.data.EnvVarRedactor.redactWithSnapshot(tool.input.toString(), snap, null).hits == 0
    }
})
}

/**
 * Build a JSON parts array matching the ChatRepository schema so a
 * committed interrupted-assistant turn round-trips across app restarts.
 * Only emits text parts — tool_use / tool_result paths are handled by
 * the existing persistence code in the agent loop.
 *
 * (Interrupted-turn variant of [buildAssistantPartsJson]: text-only, no
 * toolBlockMeta — used by the user-Stop cleanup path.)
 */
internal fun buildTextOnlyAssistantPartsJson(parts: List<AgentContentPart>): String {
    val sb = StringBuilder("[")
    var first = true
    for (p in parts) {
        if (p !is AgentContentPart.Text) continue
        if (!first) sb.append(',') else first = false
        sb.append("""{"type":"text","value":""")
        sb.append(escapeJson(p.text))
        sb.append('}')
    }
    sb.append(']')
    return sb.toString()
}

/**
 * Serialize [LLMUsage] into the compact token-usage JSON persisted alongside
 * a turn row (persistAssistantTurn). Nulls are coalesced to 0 to keep the
 * wire shape stable across providers that omit cache fields.
 *
 * [FIX-1 / F-197a] That coalescing is why the producers now distinguish
 * "reported 0" from "not reported": the numeric fields stay 0 for
 * compatibility, and the boolean `hasCacheRead` / `hasCacheCreation` carry the
 * distinction the numbers cannot. Readers that only want a total are
 * unaffected; readers that want to say "unknown" can.
 */
internal fun buildUsageJson(usage: LLMUsage): String =
    """{"inputTokens":${usage.inputTokens},"outputTokens":${usage.outputTokens},"cacheCreationTokens":${usage.cacheCreationInputTokens ?: 0},"cacheReadTokens":${usage.cacheReadInputTokens ?: 0},"latestContextTokens":${usage.latestContextTokens},"hasCacheRead":${usage.cacheReadInputTokens != null},"hasCacheCreation":${usage.cacheCreationInputTokens != null}}"""

/**
 * Serialize a list of tool results into the user-role parts_json persisted by
 * persistToolResultMessage. Mirrors the inline buildString it replaces.
 * The legacy per-result "snapshot" preview field was dropped [fix/audit-s1l1]:
 * it duplicated the tail of `output`, no parser/UI code reads it (verified
 * via grep + ConfigBackup already strips it on export), and it inflated every
 * persisted tool-result row by up to 30 lines of redundant JSON.
 */
internal fun buildToolResultPartsJson(results: List<AgentContentPart.ToolResult>): String {
    if (results.isEmpty()) return "[]"
    // [fix/replay-guard-cost-1123] One credential snapshot for the whole batch.
    // One result = one decrypt-all was fine; a 10-tool batch paid it 10 times.
    //
    // [feat/privacy-mode-toggle-1124] The persisted copy follows the user's
    // Privacy Mode switch, exactly like the live model view. Storing a masked
    // copy while the switch is OFF put the placeholder back into the context on
    // the next reload — the model then reused `[MINIS_REDACTED]` as if it were
    // the real value (device log 2026-11-24: `eval: line 892: [MINIS_REDACTED]:
    // not found`). Diagnostics stay redacted either way (see EnvVarRedactor).
    val snapshot = com.rikkaminis.app.data.EnvVarRedactor.snapshot()
    val redact = com.rikkaminis.app.data.EnvVarPrivacyStore.isEnabled
    return buildString {
        append("[")
        results.forEachIndexed { index, result ->
            if (index > 0) append(",")
            val output = if (redact) {
                com.rikkaminis.app.data.EnvVarRedactor.redactWithSnapshot(result.content, snapshot, null).text
            } else {
                result.content
            }
            append("""{"type":"toolResult","value":{"toolUseId":${escapeJson(result.id)},"name":${escapeJson(result.name)},"output":${escapeJson(output)},"success":${!result.isError}}}""")
        }
        append("]")
    }
}

// NOTE (FE-5): extractPartialStringValue / findUnescapedEnd /
// unescapePartialJsonString already live in ChatViewModelUtils.kt as
// top-level internal functions — the VM private copies deleted in this
// extraction were historical leftovers of an earlier partial split.
