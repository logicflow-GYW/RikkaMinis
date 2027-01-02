package com.rikkaminis.app.tools

import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.AgentToolParam
import java.math.BigDecimal
import java.math.BigInteger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Locks the published T3 compatibility boundary, rather than leaf business rules. */
class ToolArgumentDecoderTest {
    private val tools = AgentTools.makeAgentTools()
    private val read = tools.single { it.name == "file_read" }
    private val booleanFields = listOf(
        "file_write" to "append",
        "file_write" to "create_dirs",
        "file_write" to "overwrite",
        "file_edit" to "replace_all",
        "browser_use" to "fuzzy",
        "browser_use" to "reset",
    )

    private fun base(name: String): JSONObject = when (name) {
        "file_read" -> JSONObject().put("path", "/fixture.txt")
        "file_write" -> JSONObject().put("path", "/fixture.txt").put("content", "payload")
        "file_edit" -> JSONObject().put("path", "/fixture.txt")
            .put("old_string", "before").put("new_string", "after")
        "browser_use" -> JSONObject().put("action", "get_page_info")
        "shell_execute" -> JSONObject().put("command", "pwd")
        else -> JSONObject()
    }

    private fun decode(name: String, args: JSONObject) =
        ToolArgumentDecoder.decode(name, args, null, tools)

    private fun readValue(field: String, value: Any): ToolArgumentDecoder.Outcome =
        decode("file_read", base("file_read").put(field, value))

    private fun assertAcceptedInt(field: String, input: Any, expected: Int) {
        val outcome = readValue(field, input)
        assertNull("$field input $input: ${outcome.error}", outcome.error)
        val actual = outcome.args.get(field)
        assertTrue("$field input $input must become Int, got ${actual.javaClass}", actual is Int)
        assertEquals(expected, actual)
    }

    @Test fun `Android compatible integer strings reach one exact Int value`() {
        for (field in listOf("offset", "lines", "max_length")) {
            for (input in listOf("30", " 30 ", "+30", "030", "30.0", "3e1", "3E+1")) {
                assertAcceptedInt(field, input, 30)
            }
        }
    }

    @Test fun `already typed integers stay unchanged without repair tags`() {
        val source = base("file_read").put("offset", 30)
        val outcome = decode("file_read", source)
        assertNull(outcome.error)
        assertEquals(30, outcome.args.get("offset"))
        assertTrue(outcome.args.get("offset") is Int)
        assertTrue("unchanged payload must retain native replay eligibility", outcome.repairs.isEmpty())
    }

    @Test fun `integral Number representations normalize without truncation`() {
        for (input in listOf<Any>(30L, 30.0, BigDecimal("30.000"), BigInteger("30"))) {
            assertAcceptedInt("offset", input, 30)
        }
    }

    @Test fun `every scalar value or runtime type normalization records a repair`() {
        for (input in listOf<Any>("30", 30L, 30.0, BigDecimal("30.000"), BigInteger("30"))) {
            val outcome = readValue("offset", input)
            assertNull(outcome.error)
            assertEquals(30, outcome.args.get("offset"))
            assertTrue("normalizing ${input.javaClass} must invalidate original replay", outcome.repairs.isNotEmpty())
        }
        for ((name, field) in booleanFields) {
            for (input in listOf("true", "FALSE")) {
                val outcome = decode(name, base(name).put(field, input))
                assertNull(outcome.error)
                assertTrue(outcome.args.get(field) is Boolean)
                assertTrue("normalizing $name.$field must invalidate original replay", outcome.repairs.isNotEmpty())
            }
        }
    }

    @Test fun `already typed strict scalars keep empty repairs when payload is unchanged`() {
        val integerOutcome = decode("file_read", base("file_read")
            .put("offset", 30).put("lines", 0).put("max_length", 15000))
        assertNull(integerOutcome.error)
        assertTrue(integerOutcome.repairs.isEmpty())
        for ((name, field) in booleanFields) {
            for (input in listOf(true, false)) {
                val outcome = decode(name, base(name).put(field, input))
                assertNull(outcome.error)
                assertEquals(input, outcome.args.get(field))
                assertTrue("unchanged $name.$field must preserve replay eligibility", outcome.repairs.isEmpty())
            }
        }
    }

    @Test fun `Int endpoints are accepted as strings and wide Number values`() {
        for (expected in listOf(Int.MIN_VALUE, Int.MAX_VALUE)) {
            for (input in listOf<Any>(expected, expected.toLong(), expected.toString(), BigDecimal(expected))) {
                assertAcceptedInt("offset", input, expected)
            }
        }
    }

    @Test fun `fractional values are rejected rather than truncated or rounded`() {
        for (input in listOf<Any>(30.5, "30.5", "3.05e1", BigDecimal("30.00000000000000000001"))) {
            val outcome = readValue("offset", input)
            assertNotNull("fractional input $input must be refused", outcome.error)
            assertTrue(outcome.error!!.contains("offset"))
        }
    }

    @Test fun `out of Int range values cannot wrap or saturate`() {
        for (input in listOf<Any>(
            2147483648L, -2147483649L, "2147483648", "-2147483649",
            "2.147483648e9", BigInteger("999999999999999999999999"),
        )) {
            assertNotNull("out of range input $input must be refused", readValue("lines", input).error)
        }
    }

    @Test fun `incomplete and non finite integer strings are rejected`() {
        for (input in listOf("oops", "", " ", "NaN", "Infinity", "-Infinity", "30tail", "3e", "0x1e", "30f", "--30")) {
            assertNotNull("invalid spelling '$input' must be refused", readValue("max_length", input).error)
        }
    }

    @Test(timeout = 2000) fun `huge exponents fail without expanding enormous integers`() {
        for (input in listOf("1e2147483647", "1e-2147483647", "1e999999999999999999999999999999")) {
            assertNotNull(readValue("offset", input).error)
        }
    }

    @Test fun `boolean and container values cannot stand in for an integer`() {
        for (input in listOf<Any>(true, false, JSONObject().put("value", 30), JSONArray().put(30))) {
            assertNotNull(readValue("offset", input).error)
        }
    }

    @Test fun `missing and null integer fields preserve their distinct wire forms`() {
        val absent = decode("file_read", base("file_read"))
        assertNull(absent.error)
        for (field in listOf("offset", "lines", "max_length")) {
            assertFalse(absent.args.has(field))
            val explicitNull = readValue(field, JSONObject.NULL)
            assertNull(explicitNull.error)
            assertTrue(explicitNull.args.has(field))
            assertTrue(explicitNull.args.isNull(field))
        }
    }

    @Test fun `decoder leaves paging zero negatives and business caps to existing leaf`() {
        for ((field, values) in listOf(
            "offset" to listOf(0, -1),
            "lines" to listOf(0, -1),
            "max_length" to listOf(0, -1, 80001),
        )) {
            for (value in values) assertAcceptedInt(field, value.toString(), value)
        }
    }

    @Test fun `all six public boolean fields accept real and legacy case insensitive values`() {
        for ((name, field) in booleanFields) {
            for ((input, expected) in listOf(
                true to true, false to false, "true" to true, "false" to false,
                "TRUE" to true, "False" to false,
            )) {
                val outcome = decode(name, base(name).put(field, input))
                assertNull("$name.$field: ${outcome.error}", outcome.error)
                assertEquals(expected, outcome.args.get(field))
                assertTrue(outcome.args.get(field) is Boolean)
            }
        }
    }

    @Test fun `boolean spellings are neither trimmed nor extended to zero and one`() {
        for ((name, field) in booleanFields) {
            for (input in listOf<Any>(0, 1, "0", "1", "", " true ", "yes", "FALSE\n", JSONObject(), JSONArray())) {
                val outcome = decode(name, base(name).put(field, input))
                assertNotNull("$name.$field input '$input' must be refused", outcome.error)
                assertTrue(outcome.error!!.contains(field))
            }
        }
    }

    @Test fun `boolean defaults are not materialized and optional null stays null`() {
        for ((name, field) in booleanFields) {
            val absent = decode(name, base(name))
            assertNull(absent.error)
            assertFalse("no schema description may introduce a new default", absent.args.has(field))
            val explicitNull = decode(name, base(name).put(field, JSONObject.NULL))
            assertNull(explicitNull.error)
            assertTrue(explicitNull.args.has(field))
            assertTrue(explicitNull.args.isNull(field))
        }
    }

    @Test fun `same named definition changes disable built in strict policy`() {
        val variants = listOf(
            read.copy(description = read.description + " custom"),
            read.copy(parameters = read.parameters + ("offset" to read.parameters.getValue("offset").copy(description = "custom"))),
            read.copy(required = listOf("path")),
            read.copy(propertyOrdering = read.propertyOrdering!!.reversed()),
        )
        for (definition in variants) {
            val source = base("file_read").put("offset", "oops")
            val outcome = ToolArgumentDecoder.decode("file_read", source, null, listOf(definition))
            assertNull("a custom schema must retain legacy scalar semantics", outcome.error)
            assertEquals("oops", outcome.args.get("offset"))
        }
    }

    @Test fun `same named custom boolean definition retains legacy optional scalar values`() {
        val canonical = tools.single { it.name == "file_write" }
        val custom = canonical.copy(description = "A separately defined file writer")
        val outcome = ToolArgumentDecoder.decode(
            "file_write", base("file_write").put("append", "yes"), null, listOf(custom),
        )
        assertNull(outcome.error)
        assertEquals("yes", outcome.args.get("append"))
    }

    @Test fun `first published same named definition controls strict policy`() {
        val custom = read.copy(description = "custom first")
        val outcome = ToolArgumentDecoder.decode(
            "file_read", base("file_read").put("offset", "oops"), null, listOf(custom, read),
        )
        assertNull(outcome.error)
        assertEquals("oops", outcome.args.get("offset"))
    }

    @Test fun `other built in integer fields retain their existing scalar input contract`() {
        val samples = listOf(
            Triple("shell_execute", "timeout", "oops"),
            Triple("browser_use", "coordinate_x", "oops"),
            Triple("conversation_history", "max_chars", "oops"),
        )
        for ((name, field, value) in samples) {
            val outcome = decode(name, base(name).put(field, value))
            assertNull(outcome.error)
            assertEquals(value, outcome.args.get(field))
        }
    }

    @Test fun `legacy required numeric and boolean custom fields still become strings`() {
        val custom = AgentToolDefinition(
            "custom", "Legacy dynamic tool",
            mapOf("count" to AgentToolParam("integer", "Count"), "enabled" to AgentToolParam("boolean", "Flag")),
            required = listOf("count", "enabled"),
        )
        val source = JSONObject().put("count", 30).put("enabled", true)
        val outcome = ToolArgumentDecoder.decode("custom", source, null, listOf(custom))
        assertNull(outcome.error)
        assertEquals("30", outcome.args.get("count"))
        assertEquals("true", outcome.args.get("enabled"))
        assertEquals(30, source.get("count"))
        assertEquals(true, source.get("enabled"))
    }

    @Test fun `required string repair and fuzzy repair keep legacy scalar conversion`() {
        val custom = AgentToolDefinition(
            "custom", "Required string", mapOf("command" to AgentToolParam("string", "Command")),
            required = listOf("command"),
        )
        for (key in listOf("command", "comand")) {
            for ((input, expected) in listOf(30 to "30", true to "true")) {
                val source = JSONObject().put(key, input)
                val outcome = ToolArgumentDecoder.decode("custom", source, null, listOf(custom))
                assertNull(outcome.error)
                assertEquals(expected, outcome.args.get("command"))
                assertEquals(input, source.get(key))
                if (key != "command") assertFalse(source.has("command"))
            }
        }
    }

    @Test fun `required null remains missing and never becomes literal null text`() {
        val source = base("file_read").put("path", JSONObject.NULL)
        val outcome = decode("file_read", source)
        assertNotNull(outcome.error)
        assertTrue(outcome.error!!.contains("path"))
        assertTrue(outcome.args.isNull("path"))
    }

    @Test fun `edit empty replacement and whitespace content remain valid`() {
        for ((old, replacement) in listOf("before" to "", "  " to "\n", "\n" to "\t")) {
            val outcome = decode("file_edit", base("file_edit")
                .put("old_string", old).put("new_string", replacement))
            assertNull(outcome.error)
            assertEquals(old, outcome.args.get("old_string"))
            assertEquals(replacement, outcome.args.get("new_string"))
        }
        assertNotNull(decode("file_edit", base("file_edit").put("old_string", "")).error)
        assertNotNull(decode("file_edit", base("file_edit").put("path", "")).error)
    }

    @Test fun `missing tool title stays non blocking and empty args retain required error`() {
        assertNull(decode("file_read", base("file_read")).error)
        val error = decode("file_read", JSONObject()).error
        assertNotNull(error)
        assertTrue(error!!.contains("empty arguments"))
        assertTrue(error.contains("path"))
        val titleOnly = AgentToolDefinition(
            "title_only", "No execution input", mapOf("tool_title" to AgentToolParam("string", "Title")),
            required = listOf("tool_title"),
        )
        assertNull(ToolArgumentDecoder.decode("title_only", JSONObject(), null, listOf(titleOnly)).error)
    }

    @Test fun `scalar containers remain invalid and dynamic containers stay structured`() {
        for (value in listOf<Any>(JSONObject().put("x", 1), JSONArray().put("/fixture.txt"))) {
            val error = decode("file_read", base("file_read").put("path", value)).error
            assertNotNull(error)
            assertTrue(error!!.contains("path"))
        }
        val custom = AgentToolDefinition(
            "structured", "Container tool",
            mapOf("object" to AgentToolParam("object", "Object"), "array" to AgentToolParam("array", "Array")),
            required = listOf("object", "array"),
        )
        val source = JSONObject().put("object", JSONObject().put("n", 1)).put("array", JSONArray().put(2))
        val outcome = ToolArgumentDecoder.decode("structured", source, null, listOf(custom))
        assertNull(outcome.error)
        assertEquals(1, outcome.args.getJSONObject("object").get("n"))
        assertEquals(2, outcome.args.getJSONArray("array").get(0))
    }

    @Test fun `unknown fields and tools survive and nested containers are independent copies`() {
        val nested = JSONObject().put("value", 7)
        val array = JSONArray().put(nested).put(JSONObject.NULL)
        val source = base("file_read").put("extra", JSONObject().put("list", array))
        val before = source.toString()
        val outcome = decode("file_read", source)
        assertNull(outcome.error)
        assertNotSame(source, outcome.args)
        assertNotSame(source.getJSONObject("extra"), outcome.args.getJSONObject("extra"))
        val copiedArray = outcome.args.getJSONObject("extra").getJSONArray("list")
        assertNotSame(array, copiedArray)
        assertNotSame(nested, copiedArray.getJSONObject(0))
        copiedArray.getJSONObject(0).put("value", 9)
        assertEquals(before, source.toString())
        val unknown = ToolArgumentDecoder.decode("unknown", source, "{\"salvaged\":true}", tools)
        assertNull(unknown.error)
        assertEquals(before, unknown.args.toString())
        assertTrue(unknown.repairs.isEmpty())
    }

    @Test fun `enum values cannot bypass membership by using non String scalars`() {
        val custom = AgentToolDefinition(
            "enum_tool", "Enum", mapOf("mode" to AgentToolParam("string", "Mode", listOf("30", "true", "safe"))),
        )
        for (value in listOf<Any>(30, true, "other")) {
            val error = ToolArgumentDecoder.decode(
                "enum_tool", JSONObject().put("mode", value), null, listOf(custom),
            ).error
            assertNotNull("optional enum $value must not bypass string membership", error)
        }
        for (value in listOf("30", "true", "safe")) {
            assertNull(ToolArgumentDecoder.decode(
                "enum_tool", JSONObject().put("mode", value), null, listOf(custom),
            ).error)
        }
        // Required Number/Boolean repair precedes enum validation, preserving
        // the legacy accepted spelling when it matches a published String.
        for (value in listOf<Any>(30, true)) {
            assertNull(ToolArgumentDecoder.decode(
                "enum_tool", JSONObject().put("mode", value), null,
                listOf(custom.copy(required = listOf("mode"))),
            ).error)
        }
    }

    @Test fun `validation reports field expectations without echoing rejected secrets`() {
        val secret = "TOP_SECRET_INVALID_VALUE"
        val integerError = readValue("offset", secret).error
        assertNotNull(integerError)
        assertTrue(integerError!!.contains("offset"))
        assertFalse(integerError.contains(secret))
        val custom = AgentToolDefinition(
            "enum_tool", "Enum", mapOf("mode" to AgentToolParam("string", "Mode", listOf("safe"))),
        )
        val enumError = ToolArgumentDecoder.decode(
            "enum_tool", JSONObject().put("mode", secret), null, listOf(custom),
        ).error
        assertNotNull(enumError)
        assertTrue(enumError!!.contains("mode"))
        assertFalse(enumError.contains(secret))
    }

    @Test fun `a large invalid schema cannot produce an unbounded error report`() {
        val parameters = (0 until 12).associate { index ->
            "field_$index" to AgentToolParam("string", "Scalar")
        }
        val custom = AgentToolDefinition("many_fields", "Many invalid fields", parameters)
        val source = JSONObject().apply {
            for (field in parameters.keys) put(field, JSONObject().put("value", "secret"))
        }
        val error = ToolArgumentDecoder.decode("many_fields", source, null, listOf(custom)).error
        assertNotNull(error)
        assertTrue(error!!.contains("field_0"))
        assertFalse("only the first five field errors may be exposed", error.contains("field_5"))
        assertFalse(error.contains("field_11"))
    }

    @Test fun `validate checks without mutating or repairing the supplied object`() {
        val source = base("file_read").put("offset", "30")
        val before = source.toString()
        assertNull(ToolArgumentDecoder.validate("file_read", source, tools))
        assertEquals(before, source.toString())
        assertEquals("30", source.get("offset"))
        assertNotNull(ToolArgumentDecoder.validate("file_read", source.put("offset", "oops"), tools))
        assertTrue(ToolArgumentDecoder.emptyStringAllowed("file_edit", "new_string"))
        assertFalse(ToolArgumentDecoder.emptyStringAllowed("file_edit", "old_string"))
        assertFalse(ToolArgumentDecoder.emptyStringAllowed("file_write", "new_string"))
    }
}
