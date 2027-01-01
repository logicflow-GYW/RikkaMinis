package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.LLMMessage
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import org.json.JSONObject

/** Local private resume state. The readable transcript remains in Room unchanged. */
internal data class ContextWorkingHistory(
    val runId: String,
    val logicalRoundId: String,
    val transcriptFingerprint: String,
    val history: List<LLMMessage>,
)

/** Streaming binary format avoids creating a second base64 copy of image history. */
internal object ContextWorkingHistoryCodec {
    private const val VERSION = 1
    private const val MAX_ITEMS = 1_000_000
    private const val MAX_TEXT_BYTES = 128 * 1024 * 1024
    private const val BUFFER_BYTES = 64 * 1024

    fun write(output: OutputStream, snapshot: ContextWorkingHistory, imageReference: (ByteArray) -> String) {
        // Flush on success, but leave the raw stream open for AtomicFile.finishWrite/failWrite.
        val out = DataOutputStream(output.buffered(BUFFER_BYTES))
        fun text(value: String?) {
            if (value == null) out.writeInt(-1)
            else {
                val bytes = value.toByteArray(Charsets.UTF_8)
                require(bytes.size <= MAX_TEXT_BYTES)
                out.writeInt(bytes.size); out.write(bytes)
            }
        }
        fun image(bytes: ByteArray?) { text(bytes?.let(imageReference)) }
        out.writeInt(VERSION)
        text(snapshot.runId); text(snapshot.logicalRoundId); text(snapshot.transcriptFingerprint)
        out.writeInt(snapshot.history.size)
        snapshot.history.forEach { message ->
            text(message.role.value); text(message.dbMessageId); text(message.content); text(message.reasoningContent)
            // Native replay stays in its existing private Room carrier. Only
            // remember whether this working message still permits that carrier.
            out.writeBoolean(message.anthropicReplay != null)
            out.writeInt(message.imageParts.size)
            message.imageParts.forEach { image(it.data); text(it.mimeType); text(it.linuxPath) }
            out.writeInt(message.audioParts.size)
            message.audioParts.forEach { text(it.format); text(it.base64Data) }
            out.writeInt(message.contentParts.size)
            message.contentParts.forEach { part ->
                when (part) {
                    is AgentContentPart.Text -> { out.writeInt(0); text(part.text) }
                    is AgentContentPart.ToolUse -> { out.writeInt(1); text(part.id); text(part.name); text(part.input.toString()) }
                    is AgentContentPart.ToolResult -> {
                        out.writeInt(2); text(part.id); text(part.name); text(part.content); out.writeBoolean(part.isError)
                        image(part.imageData); text(part.imageMimeType); text(part.imageLinuxPath)
                    }
                    is AgentContentPart.ImageData -> { out.writeInt(3); image(part.data); text(part.mimeType); text(part.linuxPath) }
                }
            }
        }
        out.flush()
    }

    fun read(input: InputStream, originals: List<LLMMessage>, imageBytes: (String) -> ByteArray): ContextWorkingHistory {
        val source = DataInputStream(input.buffered(BUFFER_BYTES))
        fun count(): Int = source.readInt().also { require(it in 0..MAX_ITEMS) { "Invalid saved history count" } }
        fun text(): String? {
            val length = source.readInt()
            if (length == -1) return null
            require(length in 0..MAX_TEXT_BYTES) { "Invalid saved history text length" }
            return ByteArray(length).also(source::readFully).toString(Charsets.UTF_8)
        }
        fun required(): String = requireNotNull(text()) { "Missing saved history value" }
        fun image(): ByteArray? = text()?.let(imageBytes)
        require(source.readInt() == VERSION) { "Unsupported saved history format" }
        val runId = required(); val roundId = required(); val fingerprint = required()
        val originalById = originals.mapNotNull { message -> message.dbMessageId?.let { it to message } }.toMap()
        val history = List(count()) {
            val role = when (required()) {
                "user" -> LLMMessage.Role.USER
                "assistant" -> LLMMessage.Role.ASSISTANT
                else -> error("Invalid saved history role")
            }
            val dbId = text(); val content = required(); val reasoning = text()
            val replayAllowed = source.readBoolean()
            val images = List(count()) { LLMMessage.ImagePart(requireNotNull(image()), required(), text()) }
            val audios = List(count()) { LLMMessage.AudioPart(required(), required()) }
            val parts = List(count()) {
                when (source.readInt()) {
                    0 -> AgentContentPart.Text(required())
                    1 -> AgentContentPart.ToolUse(required(), required(), JSONObject(required()))
                    2 -> AgentContentPart.ToolResult(required(), required(), required(), source.readBoolean(), image(), text(), text())
                    3 -> AgentContentPart.ImageData(requireNotNull(image()), required(), text())
                    else -> error("Invalid saved history part")
                }
            }
            LLMMessage(role, content, images, audios, parts, dbId, reasoning,
                anthropicReplay = if (replayAllowed) originalById[dbId]?.anthropicReplay else null)
        }
        require(source.read() == -1) { "Unexpected saved history data" }
        return ContextWorkingHistory(runId, roundId, fingerprint, history)
    }
}
