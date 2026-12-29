package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.MessageEntity
import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory
import java.util.Locale

/**
 * Standalone JVM comparison against the compiled app, outside the APK and CI tests.
 * Run scripts/diag/chat_restore_benchmark.sh. No database, media, networking or Compose.
 * Bytes are cumulative allocations on this thread, not peak or retained memory.
 */
private val memory = ManagementFactory.getThreadMXBean() as ThreadMXBean
private val threadId = Thread.currentThread().id
private val mediaDir = File(".")

private fun measure(rows: List<MessageEntity>, expectedBubbles: Int): LongArray {
    val bytes = memory.getThreadAllocatedBytes(threadId)
    val start = System.nanoTime()
    val parsed = parseRows(rows)
    val decoded = System.nanoTime()
    val ui = buildChatMessagesTranscript(parsed, mediaDir)
    val displayed = System.nanoTime()
    val history = buildLlmMessagesFromParsed(parsed, mediaDir) { _, _ -> null }
    val end = System.nanoTime()
    val allocated = memory.getThreadAllocatedBytes(threadId) - bytes
    check(history.size == rows.size && ui.size == expectedBubbles && parsed.none { it.malformed })
    return longArrayOf(decoded - start, displayed - decoded, end - displayed, end - start, allocated)
}

private fun report(name: String, rows: List<MessageEntity>, expectedBubbles: Int) {
    repeat(6) { measure(rows, expectedBubbles) }
    val samples = List(13) { measure(rows, expectedBubbles) }
    fun median(column: Int) = samples.map { it[column] }.sorted()[samples.size / 2]
    val times = (0..3).joinToString(" ") { String.format(Locale.ROOT, "%.3f", median(it) / 1e6) }
    println("$name ${rows.size} $times ${median(4)}")
}

/** Time only the incremental projection, with two prebuilt snapshots alternating. */
private fun reportStreaming(count: Int, chars: Int) {
    val prefix = List(count - 1) { ChatMessage("u$it", "user", "message") }
    fun snapshot(end: String): List<ChatMessage> {
        val text = "文".repeat(chars - 1) + end
        return prefix + ChatMessage("live", "assistant", text, isStreaming = true,
            toolBlocks = listOf(AssistantBlock("b", "text", text)))
    }
    val a = snapshot("甲")
    val b = snapshot("乙")
    var rows = buildAggregateChatItems(a)
    val first = rows.first()
    val ticks = 40
    fun sample(): Pair<Long, Long> {
        val bytes = memory.getThreadAllocatedBytes(threadId)
        val start = System.nanoTime()
        repeat(ticks / 2) {
            rows = buildAggregateChatItemsIncremental(rows, a, b)
            rows = buildAggregateChatItemsIncremental(rows, b, a)
        }
        val elapsed = System.nanoTime() - start
        val allocated = memory.getThreadAllocatedBytes(threadId) - bytes
        check(rows.size == count && rows.first() === first)
        check((rows.last() as FlatChatItem.AssistantMessageItem).messageMarkdown == a.last().content)
        return elapsed / ticks to allocated / ticks
    }
    repeat(6) { sample() }
    val samples = List(13) { sample() }
    println("stream $count $chars ${samples.map { it.first }.sorted()[6]} ${samples.map { it.second }.sorted()[6]}")
}

fun main() {
    check(memory.isThreadAllocatedMemoryEnabled)
    println("case rows parse_ms ui_ms history_ms total_ms allocated_bytes")
    val text = """[{"type":"text","value":"${"测试".repeat(64)}"}]"""
    for (count in listOf(200, 301, 5000)) {
        val rows = List(count) { i ->
            val role = if (i % 2 == 0) "assistant" else "user"
            MessageEntity("m$i", "s", role, text, 1L, sortOrder = i)
        }
        report("text", rows, count)
    }

    val output = "abc\\n".repeat(16_000)
    val rows = List(100) { i ->
        val id = "call${i / 2}"
        val call = i % 2 == 0
        val parts = if (call) {
            """[{"type":"toolUse","value":{"toolUseId":"$id","input":"{}","name":"shell"}}]"""
        } else {
            """[{"type":"toolResult","value":{"toolUseId":"$id","output":"$output"}}]"""
        }
        MessageEntity("m$i", "s", if (call) "assistant" else "user", parts, 1L, sortOrder = i)
    }
    report("tools", rows, 1)
    println("case rows chars ns_per_tick bytes_per_tick")
    reportStreaming(200, 128)
    reportStreaming(200, 32_000)
    reportStreaming(5000, 128)
}
