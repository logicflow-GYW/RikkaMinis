package com.rikkaminis.app.provider

import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.tools.ToolArgumentDecoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONObject

/** Android JSONTokener may turn a fractional token into an integer before preflight.
 * Preserve just those rejected spellings as text across the existing JSONObject/JSONL path.
 * Accepted values, noncanonical tools and unrelated fields retain their original projection.
 */
internal object ToolNumberProjection {
    fun parse(name: String, raw: String, tools: List<AgentToolDefinition>): JSONObject {
        val projected = try { JSONObject(raw) } catch (_: org.json.JSONException) { return JSONObject() }
        return preserve(name, raw, projected, tools)
    }

    private fun root(raw: String): JsonObject? = try {
        Json.parseToJsonElement(raw) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    fun anthropicInput(raw: String): JsonObject? =
        (root(raw)?.get("content_block") as? JsonObject)?.get("input") as? JsonObject

    fun geminiParts(raw: String): JsonArray? {
        val first = (root(raw)?.get("candidates") as? JsonArray)?.firstOrNull() as? JsonObject
        return (first?.get("content") as? JsonObject)?.get("parts") as? JsonArray
    }

    fun geminiInput(parts: JsonArray?, index: Int): JsonObject? {
        val part = parts?.getOrNull(index) as? JsonObject
        return (part?.get("functionCall") as? JsonObject)?.get("args") as? JsonObject
    }

    fun preserveDelta(name: String, raw: String, args: JSONObject, tools: List<AgentToolDefinition>): JSONObject {
        // A blank or empty delta falls back to the already checked announcement.
        if (raw.isBlank() || args.length() == 0 || name != "file_read") return args
        val delta = root(raw)
        if (delta != null && delta.isEmpty()) return args
        return preserveNested(name, args, tools) { delta }
    }

    fun preserve(name: String, raw: String, args: JSONObject, tools: List<AgentToolDefinition>): JSONObject =
        preserveNested(name, args, tools) { root(raw) }

    fun preserveNested(
        name: String, args: JSONObject, tools: List<AgentToolDefinition>, exact: () -> JsonObject?,
    ): JSONObject {
        val numeric = ToolArgumentDecoder.strictReadFields(name, tools).filter { args.opt(it) is Number }
        if (numeric.isEmpty()) return args
        val source = exact()
        var copy: JSONObject? = null
        for (key in numeric) {
            val token = source?.get(key) as? JsonPrimitive
            val spelling = token?.takeUnless { it.isString || it === JsonNull }?.content
            val value = spelling?.let { ToolArgumentDecoder.exactInt(it) }
            if (value != null && value == ToolArgumentDecoder.exactInt(args.opt(key))) continue
            if (copy == null) {
                copy = JSONObject().apply { for (field in args.keys()) put(field, args.opt(field)) }
            }
            // A missing token cannot authorize a rounded value; the existing field error is value-free.
            copy.put(key, spelling ?: "")
        }
        return copy ?: args
    }
}
