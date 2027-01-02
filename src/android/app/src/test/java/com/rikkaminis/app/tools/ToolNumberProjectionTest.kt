package com.rikkaminis.app.tools

import com.rikkaminis.app.provider.ToolNumberProjection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ToolNumberProjectionTest {
    private val canonical = FileReadTool.definition()
    private val tools = listOf(canonical)

    @Test fun `lossy projections are refused before admission even after JSON transport`() {
        for (key in listOf("offset", "lines", "max_length")) {
            for (literal in listOf("1.0000000000000001", "1e-400", "2147483647.00000001", "-2147483648.0000001")) {
                val source = """{"path":"/test","$key":$literal,"other":{"$key":30}}"""
                val rounded = JSONObject(source).put(key, literal.toDouble())
                val preserved = ToolNumberProjection.preserve("file_read", source, rounded, tools)
                val transported = JSONObject(preserved.toString())
                val outcome = ToolArgumentDecoder.decode("file_read", transported, null, tools)
                assertNotNull("$key $literal", outcome.error)
                assertFalse(outcome.error!!.contains(literal))
                assertEquals(30, transported.getJSONObject("other").getInt(key))
                assertEquals(literal.toDouble(), rounded.getDouble(key), 0.0)
            }
        }
    }

    @Test fun `provider envelopes use the authoritative object and survive real JSONL framing`() {
        val raw = """{"path":"/test","lines":1.0000000000000001}"""
        val start = """{"content_block":{"type":"tool_use","name":"file_read","input":$raw}}"""
        val gemini = """{"candidates":[{"content":{"parts":[{"text":"ignore me"},{"functionCall":{"name":"file_read","args":$raw}}]}}]}"""
        val rounded = JSONObject().put("path", "/test").put("lines", 1)
        val initial = ToolNumberProjection.preserveNested("file_read", rounded, tools) {
            ToolNumberProjection.anthropicInput(start)
        }
        val parts = ToolNumberProjection.geminiParts(gemini)
        val geminiArgs = ToolNumberProjection.preserveNested("file_read", rounded, tools) {
            ToolNumberProjection.geminiInput(parts, 1)
        }
        val projections = listOf(
            ToolNumberProjection.parse("file_read", raw, tools), initial, geminiArgs,
            ToolNumberProjection.preserveDelta("file_read", raw, rounded, tools),
            ToolNumberProjection.preserveDelta("file_read", "{}", initial, tools),
        )
        for (args in projections) {
            val chunk = com.rikkaminis.app.data.model.LLMStreamChunk.ToolCallComplete("read-1", "file_read", args)
            val line = com.rikkaminis.app.sandbox.offload.ChatStreamJsonl.encode(chunk)
            val received = com.rikkaminis.app.sandbox.offload.ChatStreamJsonl.decode(line)
                as com.rikkaminis.app.data.model.LLMStreamChunk.ToolCallComplete
            assertNotNull(ToolArgumentDecoder.decode(received.name, received.args, null, tools).error)
        }
        assertEquals(1, rounded.getInt("lines"))
        val fixed = ToolArgumentDecoder.decode("file_read", JSONObject(), raw.dropLast(1), tools)
        assertNotNull(fixed.error)
        assertTrue(fixed.repairs.any { it.startsWith("truncation+") })
    }

    @Test fun `missing exact proof cannot silently authorize a rounded read`() {
        val rounded = JSONObject().put("path", "/test").put("lines", 1)
        val unknown = ToolNumberProjection.preserveNested("file_read", rounded, tools) { null }
        assertNotNull(ToolArgumentDecoder.decode("file_read", unknown, null, tools).error)
        val original = JSONObject().put("path", "/test").put("lines", " 30 ")
        assertSame(original, ToolNumberProjection.preserveNested("file_read", original, tools) {
            error("strings do not need numeric recovery")
        })
        val typed = ToolArgumentDecoder.decode("file_read", original, null, tools)
        assertNull(typed.error)
        assertEquals(30, typed.args.getInt("lines"))
    }

    @Test fun `valid integral numbers and noncanonical definitions keep their projection`() {
        for (literal in listOf("0", "30.0", "3e1", "-2147483648", "2147483647")) {
            val source = """{"path":"/test","lines":$literal}"""
            val projected = JSONObject(source).put("lines", literal.toDouble())
            val result = ToolNumberProjection.preserve("file_read", source, projected, tools)
            assertSame(projected, result)
            assertNull(ToolArgumentDecoder.decode("file_read", result, null, tools).error)
        }
        val source = """{"path":"/test","lines":1e-400}"""
        val rounded = JSONObject(source).put("lines", 0.0)
        val dynamic = listOf(canonical.copy(description = "different contract"))
        assertSame(rounded, ToolNumberProjection.preserve("file_read", source, rounded, dynamic))
        assertSame(rounded, ToolNumberProjection.preserve("other", source, rounded, tools))
    }
}
