package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.AnthropicReplay
import com.rikkaminis.app.data.model.AnthropicReplayCodec
import com.rikkaminis.app.data.model.LLMMessage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Exercises the production local snapshot codec without Android or filesystem leaves. */
class ContextWorkingHistoryCodecTest {
    private fun snapshot(history: List<LLMMessage>) = ContextWorkingHistory("run-一", "round-2", "transcript-version", history)

    private fun encode(value: ContextWorkingHistory, imageReference: (ByteArray) -> String = { error("Unexpected image") }): ByteArray =
        ByteArrayOutputStream().also { ContextWorkingHistoryCodec.write(it, value, imageReference) }.toByteArray()

    private fun decode(bytes: ByteArray, originals: List<LLMMessage> = emptyList(), imageBytes: (String) -> ByteArray = { error("Unexpected image: $it") }) =
        ContextWorkingHistoryCodec.read(bytes.inputStream(), originals, imageBytes)

    @Test fun smallFieldsAreBatchedAndTheCallerRetainsBothStreams() {
        val value = snapshot(List(2_000) { LLMMessage(LLMMessage.Role.USER, "消息 $it", dbMessageId = "row-$it") })
        val output = object : ByteArrayOutputStream() {
            var calls = 0
            var flushed = false
            override fun write(b: Int) { calls++; super.write(b) }
            override fun write(b: ByteArray, off: Int, len: Int) { calls++; super.write(b, off, len) }
            override fun flush() { flushed = true }
            override fun close() = error("AtomicFile owns the output")
        }
        ContextWorkingHistoryCodec.write(output, value) { error("Unexpected image") }
        assertTrue(output.flushed)
        assertTrue("${output.calls} underlying writes", output.calls in 1..32)

        val input = object : ByteArrayInputStream(output.toByteArray()) {
            var calls = 0
            override fun read(): Int { calls++; return super.read() }
            override fun read(b: ByteArray, off: Int, len: Int): Int { calls++; return super.read(b, off, len) }
            override fun close() = error("The caller owns the input")
        }
        assertEquals(value, ContextWorkingHistoryCodec.read(input, emptyList()) { error("Unexpected image") })
        assertTrue("${input.calls} underlying reads", input.calls in 1..32)
    }

    @Test fun finalFlushFailureReachesTheAtomicFileOwner() {
        val failure = IOException("Cannot flush")
        val output = object : ByteArrayOutputStream() {
            override fun flush() = throw failure
            override fun close() = error("AtomicFile must still be able to failWrite")
        }
        val error = runCatching { ContextWorkingHistoryCodec.write(output, snapshot(emptyList())) { error("Unexpected image") } }
        assertSame(failure, error.exceptionOrNull())
    }

    @Test fun roundTripPreservesOrderedMessagesToolsImagesAudioAndReasoning() {
        val image = byteArrayOf(0, 1, 2, -1, 31)
        val resultImage = byteArrayOf(9, 8, 7, 6)
        val arguments = JSONObject("""{"path":"/tmp/笔记","nested":{"items":[1,true,null,"x"]}}""")
        val messages = listOf(
            LLMMessage(LLMMessage.Role.USER, "用户 caption\nline two",
                imageParts = listOf(LLMMessage.ImagePart(image, "image/png", "/var/minis/one.png")),
                audioParts = listOf(LLMMessage.AudioPart("wav", "UklGRg==")),
                contentParts = listOf(AgentContentPart.Text("用户 caption\nline two"),
                    AgentContentPart.ImageData(image, "image/png", "/var/minis/one.png")), dbMessageId = "user-row"),
            LLMMessage(LLMMessage.Role.ASSISTANT, "before tool", contentParts = listOf(
                AgentContentPart.Text("before tool"), AgentContentPart.ToolUse("tool-1", "file_read", arguments),
            ), dbMessageId = "assistant-row", reasoningContent = "reasoning\n保留"),
            LLMMessage(LLMMessage.Role.USER, "", contentParts = listOf(
                AgentContentPart.ToolResult("tool-1", "file_read", "permission denied", isError = true,
                    imageData = resultImage, imageMimeType = "image/jpeg", imageLinuxPath = "/var/minis/result.jpg"),
                AgentContentPart.ToolResult("tool-2", "echo", "plain result"),
            ), dbMessageId = "tool-result-row"),
            LLMMessage(LLMMessage.Role.ASSISTANT, "synthetic bridge", contentParts = listOf(AgentContentPart.Text("synthetic bridge"))),
        )
        val source = snapshot(messages)
        val references = mapOf("user-image" to image, "result-image" to resultImage)
        val encoded = encode(source) { if (it === image) "user-image" else { assertSame(resultImage, it); "result-image" } }
        val restored = decode(encoded) { requireNotNull(references[it]) }
        assertEquals(source.runId, restored.runId)
        assertEquals(source.logicalRoundId, restored.logicalRoundId)
        assertEquals(source.transcriptFingerprint, restored.transcriptFingerprint)
        assertEquals(messages.map { it.role }, restored.history.map { it.role })
        assertEquals(messages.map { it.dbMessageId }, restored.history.map { it.dbMessageId })
        assertEquals(messages.map { it.content }, restored.history.map { it.content })
        assertEquals(messages.map { it.reasoningContent }, restored.history.map { it.reasoningContent })
        val user = restored.history[0]
        assertEquals(messages[0].audioParts, user.audioParts)
        assertEquals("image/png", user.imageParts.single().mimeType)
        assertEquals("/var/minis/one.png", user.imageParts.single().linuxPath)
        assertArrayEquals(image, user.imageParts.single().data)
        assertEquals(messages[0].contentParts, user.contentParts)
        assertSame(user.imageParts.single().data, (user.contentParts[1] as AgentContentPart.ImageData).data)
        val call = restored.history[1].contentParts[1] as AgentContentPart.ToolUse
        assertEquals("tool-1", call.id)
        assertEquals("file_read", call.name)
        assertNotSame(arguments, call.input)
        assertEquals("/tmp/笔记", call.input.getString("path"))
        assertEquals("[1,true,null,\"x\"]", call.input.getJSONObject("nested").getJSONArray("items").toString())
        assertEquals(messages[2].contentParts, restored.history[2].contentParts)
        assertNull(restored.history[3].dbMessageId)
    }

    @Test fun replayComesOnlyFromTheMatchingOriginalRowAndNeverFromTheSnapshotBytes() {
        val savedReplay = replay("SNAPSHOT_PRIVATE_SIGNATURE")
        val currentReplay = replay("CURRENT_PRIVATE_SIGNATURE")
        val otherReplay = replay("OTHER_PRIVATE_SIGNATURE")
        val history = listOf(
            LLMMessage(LLMMessage.Role.ASSISTANT, "visible", dbMessageId = "match", anthropicReplay = savedReplay),
            LLMMessage(LLMMessage.Role.ASSISTANT, "disabled", dbMessageId = "disabled"),
            LLMMessage(LLMMessage.Role.ASSISTANT, "missing", dbMessageId = "missing", anthropicReplay = savedReplay),
            LLMMessage(LLMMessage.Role.ASSISTANT, "synthetic", anthropicReplay = savedReplay),
        )
        val originals = listOf(
            history[0].copy(anthropicReplay = currentReplay),
            history[1].copy(anthropicReplay = otherReplay),
            history[2].copy(dbMessageId = "unrelated", anthropicReplay = otherReplay),
            history[3].copy(anthropicReplay = otherReplay),
        )
        val encoded = encode(snapshot(history))
        val binaryText = encoded.toString(Charsets.UTF_8)
        listOf("SNAPSHOT_PRIVATE_SIGNATURE", "CURRENT_PRIVATE_SIGNATURE", "OTHER_PRIVATE_SIGNATURE", "api.anthropic.com", "redacted_thinking")
            .forEach { assertFalse("native capsule leaked into the working file: $it", binaryText.contains(it)) }
        val restored = decode(encoded, originals).history
        assertSame(currentReplay, restored[0].anthropicReplay)
        assertNull(restored[1].anthropicReplay)
        assertNull(restored[2].anthropicReplay)
        assertNull(restored[3].anthropicReplay)
        assertTrue(decode(encoded).history.all { it.anthropicReplay == null })
    }

    @Test fun largeImagesUseSmallReferencesAcrossBothCarriersAndToolResults() {
        val image = ByteArray(4 * 1024 * 1024) { ((it * 31) and 255).toByte() }
        val history = snapshot(listOf(LLMMessage(LLMMessage.Role.USER, "image",
            imageParts = listOf(LLMMessage.ImagePart(image, "image/png")),
            contentParts = listOf(AgentContentPart.ImageData(image, "image/png"),
                AgentContentPart.ToolResult("image-result", "read_image", "image", imageData = image, imageMimeType = "image/png")),
        )))
        var writes = 0
        val encoded = encode(history) { assertSame(image, it); writes++; "image-reference-only" }
        assertEquals(3, writes)
        assertTrue("snapshot size must be independent of the 4 MiB image payload", encoded.size < 1024)
        var reads = 0
        val restored = decode(encoded) { assertEquals("image-reference-only", it); reads++; image }.history.single()
        assertEquals(3, reads)
        assertSame(image, restored.imageParts.single().data)
        assertSame(image, (restored.contentParts[0] as AgentContentPart.ImageData).data)
        assertSame(image, (restored.contentParts[1] as AgentContentPart.ToolResult).imageData)
    }

    @Test fun unknownVersionAndTrailingBytesAreRejected() {
        val encoded = encode(snapshot(emptyList()))
        assertReadFails(withInt(encoded, 0, 99))
        assertReadFails(encoded + byteArrayOf(0))
    }

    @Test fun everyTruncatedPrefixFailsInsteadOfReturningPartialHistory() {
        val encoded = encode(snapshot(listOf(
            LLMMessage(LLMMessage.Role.USER, "first", dbMessageId = "row-1"),
            LLMMessage(LLMMessage.Role.ASSISTANT, "second", reasoningContent = "reason", contentParts = listOf(
                AgentContentPart.ToolUse("call", "echo", JSONObject("""{"value":"kept"}""")),
            )),
        )))
        for (length in encoded.indices) assertReadFails(encoded.copyOf(length), "prefix=$length")
    }

    @Test fun invalidTopLevelAndNestedCountsAndTextLengthsAreRejectedBeforeAllocation() {
        val encoded = encode(snapshot(listOf(LLMMessage(LLMMessage.Role.USER, "content", dbMessageId = "row"))))
        val input = ByteArrayInputStream(encoded)
        val stream = DataInputStream(input)
        stream.readInt()
        repeat(3) { skipText(stream) }
        val historyCountOffset = encoded.size - input.available()
        assertEquals(1, stream.readInt())
        repeat(4) { skipText(stream) }
        stream.readBoolean()
        val imageCountOffset = encoded.size - input.available()
        for (badCount in listOf(-1, 1_000_001, Int.MAX_VALUE)) {
            assertReadFails(withInt(encoded, historyCountOffset, badCount), "history count=$badCount")
            assertReadFails(withInt(encoded, imageCountOffset, badCount), "image count=$badCount")
        }
        for (badLength in listOf(-2, 128 * 1024 * 1024 + 1, Int.MAX_VALUE)) {
            assertReadFails(withInt(encoded, 4, badLength), "text length=$badLength")
        }
    }

    @Test fun missingReferencedImageFailsWithoutReturningTextOnlyHistory() {
        val encoded = encode(snapshot(listOf(LLMMessage(LLMMessage.Role.USER, "retain this image",
            contentParts = listOf(AgentContentPart.ImageData(byteArrayOf(1, 2), "image/png")),
        )))) { "missing-image" }
        try {
            decode(encoded) { throw IOException("Missing saved image $it") }
            fail("an unreadable image must not silently become a text-only history")
        } catch (expected: IOException) {
            assertEquals("Missing saved image missing-image", expected.message)
        }
    }

    private fun replay(signature: String): AnthropicReplay = AnthropicReplayCodec.complete(
        requireNotNull(AnthropicReplay.Source.fromActualRequest("https://api.anthropic.com/v1/messages", "fixture-model", "fixture-instance")),
        Json.parseToJsonElement("""[{"type":"thinking","thinking":"","signature":"$signature"},{"type":"text","text":"visible"}]""").jsonArray,
    ).also { assertEquals(AnthropicReplay.State.COMPLETE, it.state) }

    private fun skipText(input: DataInputStream) {
        val length = input.readInt()
        if (length >= 0) input.readFully(ByteArray(length))
    }

    private fun withInt(bytes: ByteArray, offset: Int, value: Int): ByteArray =
        bytes.copyOf().also { ByteBuffer.wrap(it).putInt(offset, value) }

    private fun assertReadFails(bytes: ByteArray, label: String = "malformed snapshot") {
        try {
            decode(bytes)
            fail("$label returned a history")
        } catch (expected: Exception) {
            assertTrue("$label: ${expected.javaClass.simpleName}", expected is IOException || expected is IllegalArgumentException || expected is IllegalStateException)
        }
    }
}
