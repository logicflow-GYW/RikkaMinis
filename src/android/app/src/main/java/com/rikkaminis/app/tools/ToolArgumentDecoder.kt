package com.rikkaminis.app.tools

import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.provider.ToolJsonRepair
import java.math.BigDecimal
import org.json.JSONArray
import org.json.JSONObject

/**
 * Repairs and decodes a private execution copy of one model tool input.
 *
 * This is deliberately a small policy over the schemas already published by the
 * app, not a JSON Schema implementation. Strict scalar conversion applies only
 * to the reviewed fields of an exactly matching built-in definition. Dynamic
 * definitions retain their existing required-field repair behavior.
 */
object ToolArgumentDecoder {
    data class Outcome(
        val args: JSONObject,
        val repairs: List<String>,
        val error: String?,
    )

    private val scalarTypes = setOf("string", "integer", "number", "boolean")
    private val integerFields = setOf("offset", "lines", "max_length")
    private val booleanFields = mapOf(
        "file_write" to setOf("append", "create_dirs", "overwrite"),
        "file_edit" to setOf("replace_all"),
        "browser_use" to setOf("fuzzy", "reset"),
    )
    private val canonicalDefinitions by lazy {
        AgentTools.makeAgentTools().associateBy { it.name }
    }
    private val intMinimum = BigDecimal.valueOf(Int.MIN_VALUE.toLong())
    private val intMaximum = BigDecimal.valueOf(Int.MAX_VALUE.toLong())
    private val decimalSpelling = Regex("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
    private const val MAX_ERRORS = 5

    fun emptyStringAllowed(tool: String, field: String): Boolean =
        tool == "file_edit" && field == "new_string"

    fun decode(
        name: String,
        source: JSONObject,
        rawTail: String?,
        tools: List<AgentToolDefinition>,
    ): Outcome {
        // A serialize/parse round-trip would change some Number representations
        // even when the model input needed no repair, invalidating native replay.
        val args = copyObject(source)
        val repairs = ToolJsonRepair.repair(name, args, rawTail, tools).toMutableList()
        val definition = tools.firstOrNull { it.name == name }
        if (definition != null && isCanonical(definition)) {
            for ((field, _) in definition.parameters) {
                if (!args.has(field) || args.isNull(field)) continue
                val raw = args.opt(field)
                when {
                    name == "file_read" && field in integerFields -> {
                        val value = exactInt(raw) ?: continue
                        if (raw !is Int || raw != value) {
                            args.put(field, value)
                            repairs.add("integer:$field")
                        }
                    }
                    field in booleanFields[name].orEmpty() -> {
                        val value = exactBoolean(raw) ?: continue
                        if (raw !is Boolean || raw != value) {
                            args.put(field, value)
                            repairs.add("boolean:$field")
                        }
                    }
                }
            }
        }
        return Outcome(args, repairs.toList(), validate(name, args, tools))
    }

    /** Checks without repairing, changing defaults, or mutating [args]. */
    fun validate(name: String, args: JSONObject, tools: List<AgentToolDefinition>): String? {
        // The existing unknown-tool leaf owns the error for an unknown name.
        val definition = tools.firstOrNull { it.name == name } ?: return null
        val enforced = definition.required.filter { it != "tool_title" }
        if (args.length() == 0 && enforced.isNotEmpty()) {
            return "Tool '$name' was called with empty arguments {} but requires: ${enforced.take(MAX_ERRORS).joinToString(", ")}."
        }
        val missing = enforced.filter { field ->
            !args.has(field) || args.isNull(field) ||
                (args.opt(field) is String && args.optString(field).isEmpty() &&
                    !emptyStringAllowed(name, field))
        }
        if (missing.isNotEmpty()) {
            return "Tool '$name' is missing required parameter(s): ${missing.take(MAX_ERRORS).joinToString(", ")}."
        }

        val strict = isCanonical(definition)
        val errors = mutableListOf<String>()
        for ((field, parameter) in definition.parameters) {
            if (errors.size >= MAX_ERRORS) break
            // Preserve explicit optional null: several leaves distinguish it
            // from absence, and the decoder must not inject schema defaults.
            if (!args.has(field) || args.isNull(field)) continue
            val raw = args.opt(field)
            if (raw is JSONObject || raw is JSONArray) {
                if (parameter.type in scalarTypes) {
                    val shape = if (raw is JSONObject) "an object" else "an array"
                    errors.add("Tool '$name' parameter '$field' expects ${parameter.type} but received $shape.")
                }
                continue
            }
            when {
                strict && name == "file_read" && field in integerFields && exactInt(raw) == null ->
                    errors.add("Tool '$name' parameter '$field' expects an integer in ${Int.MIN_VALUE}..${Int.MAX_VALUE}.")
                strict && field in booleanFields[name].orEmpty() && exactBoolean(raw) == null ->
                    errors.add("Tool '$name' parameter '$field' expects a boolean (true or false).")
                parameter.enumValues != null && (raw !is String || raw !in parameter.enumValues) ->
                    // Report the expected values, never echo the supplied value
                    // (which may be a command, file body, cookie, or secret).
                    errors.add("Tool '$name' parameter '$field' must be one of ${parameter.enumValues.joinToString(", ")}.")
            }
        }
        return errors.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun isCanonical(definition: AgentToolDefinition): Boolean =
        definition == canonicalDefinitions[definition.name]

    private fun exactBoolean(raw: Any?): Boolean? = when (raw) {
        is Boolean -> raw
        is String -> when {
            raw.equals("true", ignoreCase = true) -> true
            raw.equals("false", ignoreCase = true) -> false
            else -> null
        }
        else -> null
    }

    internal fun strictReadFields(name: String, tools: List<AgentToolDefinition>): Set<String> {
        if (name != "file_read") return emptySet()
        val definition = tools.firstOrNull { it.name == name } ?: return emptySet()
        return if (isCanonical(definition)) integerFields else emptySet()
    }

    internal fun exactInt(raw: Any?): Int? {
        if (raw is Int) return raw
        val spelling = when (raw) {
            is Number -> raw.toString()
            // Android's Double.parseDouble accepts surrounding ASCII whitespace,
            // plus signs and integral decimal/exponent spellings. Check the full
            // spelling, then use exact decimal arithmetic instead of truncation.
            is String -> raw.trim { it <= ' ' }
            else -> return null
        }
        if (!decimalSpelling.matches(spelling)) return null
        val decimal = try {
            BigDecimal(spelling)
        } catch (_: NumberFormatException) {
            return null
        }
        if (decimal.signum() == 0) return 0
        // Compare before any integer expansion; a huge exponent must not allocate
        // a correspondingly huge BigInteger just to discover it is out of range.
        if (decimal < intMinimum || decimal > intMaximum) return null
        if (decimal.stripTrailingZeros().scale() > 0) return null
        return decimal.toInt()
    }

    private fun copyObject(source: JSONObject): JSONObject = JSONObject().apply {
        for (key in source.keys()) put(key, copyValue(source.opt(key)))
    }

    private fun copyValue(value: Any?): Any? = when (value) {
        is JSONObject -> copyObject(value)
        is JSONArray -> JSONArray().apply {
            for (index in 0 until value.length()) put(copyValue(value.opt(index)))
        }
        else -> value
    }
}
