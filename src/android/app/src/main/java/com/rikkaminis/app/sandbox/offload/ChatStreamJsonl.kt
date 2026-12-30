package com.rikkaminis.app.sandbox.offload

import com.rikkaminis.app.data.model.LLMError
import com.rikkaminis.app.data.model.isContextCapacityError
import com.rikkaminis.app.data.model.reportedContextWindow

import com.rikkaminis.app.data.model.AnthropicReplayCodec
import com.rikkaminis.app.data.model.LLMMediaAttachment
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.LLMUsage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject

/**
 * JSONL (one JSON object per line) codec for [LLMStreamChunk].
 *
 * Used by the :modelservice streaming protocol:
 *   - service process appends one line per emitted chunk to stream.jsonl
 *   - main process reads incremental bytes and decodes each line back
 *     into [LLMStreamChunk]
 *
 * Line schema:
 *   {"t":"started"}
 *   {"t":"started","run":"<runId>","seq":0}      optional correlation (provider-rss v2 / TF-A)
 *   {"t":"text","v":"..."}
 *   {"t":"td","v":"..."}                  ThinkingDelta
 *   {"t":"rc","v":"..."}                  ReasoningContent
 *   {"t":"tu_start","id":"...","name":"..."}
 *   {"t":"tu_delta","id":"...","v":"..."}
 *   {"t":"tu_done","id":"...","name":"...","args":{...}}
 *   {"t":"usage","in":123,"out":45,"cache_creation":0,"cache_read":0,"ctx":0}
 *     cache_creation / cache_read are OPTIONAL: the key is omitted when the
 *     provider did not report cache tokens (null) and present (even when 0)
 *     when caching is enabled. Presence is the discriminator — see F-05.
 *   {"t":"finished","stop":"stop_reason","truncated":false}  optional `anthropic_replay` capsule
 *   {"t":"media","type":"image","mime":"image/png","b64":"..."}
 *   {"t":"error","m":"message"}
 *   {"t":"done"}                          sentinel: stream complete
 *
 * Correlation fields (v2): every encoded line MAY carry optional `run` (runId) and
 * `seq` (chunk ordinal) for cross-referencing [provider-rss] log lines with the stream
 * that produced them. They are NOT emitted by default (decode stays backwards-compatible:
 * absent → run=null / seq=-1) and are purely observational — they never affect chunk
 * semantics.
 *
 * Errors are represented as {"t":"error","m":"..."} lines — the consumer
 * surfaces them as failures and falls back to in-process, never as a fake
 * successful Finished (hard-won rule: remote failure must NOT masquerade
 * as success).
 */
object ChatStreamJsonl {

    /** Encode a chunk as a single JSONL line (no trailing newline). */
    fun encode(chunk: LLMStreamChunk): String = when (chunk) {
        LLMStreamChunk.Started -> """{"t":"started"}"""
        is LLMStreamChunk.Text -> JSONObject().put("t", "text").put("v", chunk.text).toString()
        is LLMStreamChunk.ThinkingDelta -> JSONObject().put("t", "td").put("v", chunk.text).toString()
        is LLMStreamChunk.ReasoningContent -> JSONObject().put("t", "rc").put("v", chunk.content).toString()
        is LLMStreamChunk.ToolUseStart -> JSONObject()
            .put("t", "tu_start").put("id", chunk.id).put("name", chunk.name).toString()
        is LLMStreamChunk.ToolInputDelta -> JSONObject()
            .put("t", "tu_delta").put("id", chunk.id).put("v", chunk.accumulated).toString()
        is LLMStreamChunk.ToolCallComplete -> JSONObject()
            .put("t", "tu_done").put("id", chunk.id).put("name", chunk.name).put("args", chunk.args).toString()
        is LLMStreamChunk.Usage -> JSONObject().apply {
            put("t", "usage")
            put("in", chunk.usage.inputTokens)
            put("out", chunk.usage.outputTokens)
            // [rhub1105 F-05] Key PRESENCE carries "caching enabled" — exactly
            // the `json.has(...)` discriminator AnthropicProvider.parseUsage
            // uses to tell "provider did not report" (null) from "reported a
            // real zero". `?: 0` collapsed both into one integer and the
            // main-process decode then turned every 0 back into null, so
            // MessageMetadata.hasCacheRead / hasCacheCreation were always
            // false on the :modelservice (default) streaming path.
            chunk.usage.cacheCreationInputTokens?.let { put("cache_creation", it) }
            chunk.usage.cacheReadInputTokens?.let { put("cache_read", it) }
            put("ctx", chunk.usage.latestContextTokens)
        }.toString()
        is LLMStreamChunk.Finished -> {
            val replay = chunk.anthropicReplay
            // Keep the legacy frame byte-for-byte for all existing producers.
            if (replay == null) JSONObject()
                .put("t", "finished").put("stop", chunk.stopReason ?: "").put("truncated", chunk.truncated).toString()
            else buildJsonObject {
                put("t", "finished")
                put("stop", chunk.stopReason.orEmpty())
                put("truncated", chunk.truncated)
                put(AnthropicReplayCodec.FIELD, AnthropicReplayCodec.encode(replay))
            }.toString()
        }
        is LLMStreamChunk.MediaAttachment -> JSONObject()
            .put("t", "media")
            .put("type", chunk.attachment.type.value)
            .put("mime", chunk.attachment.mimeType)
            .put("b64", java.util.Base64.getEncoder().encodeToString(chunk.attachment.data))
            .toString()
        // [feat/provider-exec-concurrency] queue-position frame: emitted by
        // the worker while waiting for an execution slot. See QueueStatus.
        is LLMStreamChunk.QueueStatus -> JSONObject()
            .put("t", "queue")
            .put("w", chunk.waiting)
            .toString()
    }


    /** Sentinel line marking the end of a stream. */
    const val DONE_LINE: String = """{"t":"done"}"""

    /** Error line template (m = message, k = optional machine-readable kind). */
    fun errorLine(message: String): String =
        JSONObject().put("t", "error").put("m", message).toString()

    /**
     * Typed error line: carries a machine-readable kind alongside the human
     * message so the client can classify the failure WITHOUT re-parsing raw
     * error text. `k` is optional — consumers must treat a missing kind as
     * "unknown" (backward compatible with older workers that only write m).
     */
    fun errorLine(message: String, kind: String?): String =
        JSONObject().put("t", "error").put("m", message)
            .putOpt("k", kind?.takeIf { it.isNotBlank() }).toString()

    /** Keep the legacy kind and outer message. Never copy nested provider bodies into a frame. */
    internal fun providerErrorLine(t: Throwable): String {
        val kind = ChatStreamErrorPolicyKind.of(t)
        val obj = JSONObject(errorLine(t.message ?: "stream_failed", kind))
        val failure = generateSequence(t) { it.cause }.take(6).filterIsInstance<LLMError>().firstOrNull()
        if (kind == ChatStreamErrorPolicyKind.KIND_RATE_LIMITED && failure is LLMError.RateLimited) {
            failure.retryAfterMs?.takeIf { it >= 0L }?.let { obj.put("retryAfterMs", it) }
            if (failure.quotaExhausted) obj.put("quotaExhausted", true)
        }
        if (kind == ChatStreamErrorPolicyKind.KIND_PROVIDER && failure is LLMError.ProviderError &&
            isContextCapacityError(failure.detail)) {
            obj.put("contextExceeded", true)
            reportedContextWindow(failure.detail)?.let { obj.put("windowTokens", it) }
        }
        return obj.toString()
    }

    internal fun streamFailure(line: String, hadChunks: Boolean): ModelStreamErrorException {
        val obj = JSONObject(line)
        val kind = errorKind(line)
        val rateLimit = if (kind == ChatStreamErrorPolicyKind.KIND_RATE_LIMITED) {
            LLMError.RateLimited(
                retryAfterMs = obj.opt("retryAfterMs")?.toString()?.toLongOrNull()?.takeIf { it >= 0L },
                quotaExhausted = obj.optBoolean("quotaExhausted", false),
            )
        } else null
        val contextExceeded = kind == ChatStreamErrorPolicyKind.KIND_PROVIDER &&
            obj.optBoolean("contextExceeded", false)
        return ModelStreamErrorException(
            errorMessage(line), hadChunks, kind, rateLimit, contextExceeded,
            reportedWindowTokens = if (contextExceeded) {
                obj.opt("windowTokens")?.toString()?.toIntOrNull()?.takeIf { it >= 1000 }
            } else null,
        )
    }

    /** Decode a single line back into a chunk, or null if unparseable. */
    fun decode(line: String): LLMStreamChunk? {
        val t = line.trim()
        if (t.isEmpty()) return null
        // Read replay values from the original line: Android JSONObject rounds numbers
        // outside its Long/Double representation even when the JSON itself is valid.
        if (AnthropicReplayCodec.FIELD in t || "\\u" in t) decodeReplayFinished(t)?.let { return it }
        val obj = try { JSONObject(t) } catch (_: Exception) { return null }
        return when (obj.optString("t", "")) {
            "started" -> LLMStreamChunk.Started
            "text" -> LLMStreamChunk.Text(obj.optString("v", ""))
            "td" -> LLMStreamChunk.ThinkingDelta(obj.optString("v", ""))
            "rc" -> LLMStreamChunk.ReasoningContent(obj.optString("v", ""))
            "tu_start" -> LLMStreamChunk.ToolUseStart(obj.optString("id", ""), obj.optString("name", ""))
            "tu_delta" -> LLMStreamChunk.ToolInputDelta(obj.optString("id", ""), obj.optString("v", ""))
            "tu_done" -> LLMStreamChunk.ToolCallComplete(
                obj.optString("id", ""),
                obj.optString("name", ""),
                obj.optJSONObject("args") ?: JSONObject(),
            )
            "usage" -> LLMStreamChunk.Usage(
                LLMUsage(
                    inputTokens = obj.optInt("in", 0),
                    outputTokens = obj.optInt("out", 0),
                    // [rhub1105 F-05] Mirror the encode side: an absent key
                    // (or an explicit JSONObject.NULL from an older worker)
                    // means "not reported" = null; a present key means a real
                    // value, including 0. `.takeIf { it > 0 }` silently
                    // erased the distinction. Backward compatible with legacy
                    // lines that always wrote 0 — those now decode as 0 (the
                    // only reading those lines ever supported).
                    cacheCreationInputTokens = if (obj.has("cache_creation") && !obj.isNull("cache_creation")) obj.optInt("cache_creation") else null,
                    cacheReadInputTokens = if (obj.has("cache_read") && !obj.isNull("cache_read")) obj.optInt("cache_read") else null,
                    latestContextTokens = obj.optInt("ctx", 0),
                )
            )
            "finished" -> LLMStreamChunk.Finished(
                stopReason = obj.optString("stop", "").ifEmpty { null },
                truncated = obj.optBoolean("truncated", false),
                anthropicReplay = if (obj.has(AnthropicReplayCodec.FIELD)) AnthropicReplayCodec.unavailable() else null,
            )
            "media" -> {
                val b64 = obj.optString("b64", "")
                LLMStreamChunk.MediaAttachment(
                    LLMMediaAttachment(
                        type = LLMMediaAttachment.MediaType.values()
                            .firstOrNull { it.value == obj.optString("type", "") }
                            ?: LLMMediaAttachment.MediaType.IMAGE,
                        mimeType = obj.optString("mime", "application/octet-stream"),
                        // [dv21-A06] One decode entry for the whole wire; the strict
                        // RFC 4648 decoder here threw uncaught out of the chunk reader.
                        data = OffloadWireBase64.decode(b64) ?: ByteArray(0),
                    )
                )
            }
            "error" -> null // errors are surfaced by the handler, not as chunks
            "done" -> LLMStreamChunk.Finished(stopReason = null, truncated = false)
            "queue" -> LLMStreamChunk.QueueStatus(obj.optInt("w", 0))
            else -> null
        }
    }

    /** Exact-tree path only for an existing Finished with its optional structured field. */
    private fun decodeReplayFinished(line: String): LLMStreamChunk.Finished? {
        val obj = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
        if (obj["t"] != JsonPrimitive("finished") || AnthropicReplayCodec.FIELD !in obj) return null
        return LLMStreamChunk.Finished(
            stopReason = (obj["stop"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.ifEmpty { null },
            truncated = (obj["truncated"] as? JsonPrimitive)?.booleanOrNull ?: false,
            anthropicReplay = AnthropicReplayCodec.decode(obj[AnthropicReplayCodec.FIELD]),
        )
    }

    /** True if the line carries a stream-terminal signal. */
    fun isTerminal(line: String): Boolean {
        val t = line.trim()
        return t == DONE_LINE || (runCatching { JSONObject(t).optString("t", "") == "error" }.getOrElse { false })
    }

    /** True if the line is the clean-completion marker. */
    fun isDone(line: String): Boolean = line.trim() == DONE_LINE

    /** True if the line is an error signal. */
    fun isError(line: String): Boolean =
        runCatching { JSONObject(line.trim()).optString("t", "") == "error" }.getOrElse { false }

    /** Extract the message from an error line. */
    fun errorMessage(line: String): String =
        runCatching { JSONObject(line.trim()).optString("m", "stream_failed") }.getOrElse { "stream_failed" }

    /**
     * Extract the machine-readable kind from an error line ("network",
     * "rate_limited", …), or null when absent (legacy worker / untyped path).
     * [ChatStreamErrorPolicy] decides how to treat a null kind.
     */
    fun errorKind(line: String): String? =
        runCatching { JSONObject(line.trim()).optString("k", "").ifEmpty { null } }.getOrElse { null }
}