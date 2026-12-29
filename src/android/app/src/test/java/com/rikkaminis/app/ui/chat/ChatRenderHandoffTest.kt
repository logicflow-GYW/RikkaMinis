package com.rikkaminis.app.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Real production reader, throttle and aggregate builder; no Compose scheduler imitation.
 * Hold the old collector alive past finalization, exactly the legal race from the device
 * investigation (1073 live chars). Inputs below are canonical source-boundary updates,
 * not a duplicate of the production merge or sampling decision. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatRenderHandoffTest {
    private val text = "x".repeat(1073)
    private val blocks = listOf(
        AssistantBlock("thought", "thinking", "reasoning"),
        AssistantBlock("tool", "tool_use", "result", toolStatus = ToolBlockStatus.SUCCESS),
        AssistantBlock("answer", "text", text),
    )
    private val base = listOf(
        ChatMessage("prompt", "user", "last instruction"),
        ChatMessage("reply", "assistant", "", isStreaming = true),
    )
    private data class Frame(val at: Long, val messages: List<ChatMessage>, val keys: List<String>)
    private inner class Sources {
        var raw = base
        var cap = 200
        var epoch = 7L
        val stream = MutableStateFlow(mapOf("reply" to StreamingDelta(text, blocks, false, 7L)))
        val reader = ChatRenderReader()
        fun read() = reader.read(raw, cap, 300, stream.value, epoch)
    }
    private fun TestScope.attach(s: Sources, frames: MutableList<Frame>): Job = backgroundScope.launch {
        var previousMessages = emptyList<ChatMessage>()
        var previousItems = emptyList<FlatChatItem>()
        s.stream.sampleChatRenderSnapshots(s::read).collect { snapshot ->
            val items = buildAggregateChatItemsIncremental(previousItems, previousMessages, snapshot.messages)
            previousMessages = snapshot.messages
            previousItems = items
            frames += Frame(testScheduler.currentTime, snapshot.messages, items.map { it.key })
        }
    }
    private fun TestScope.tick() { advanceTimeBy(81); runCurrent() }

    private fun TestScope.handoff(finishAt: Long, path: String) {
        val s = Sources()
        val frames = mutableListOf<Frame>()
        val collector = attach(s, frames)
        runCurrent()
        advanceTimeBy(finishAt); runCurrent()
        assertEquals(1073, frames.last().messages.last().content.length)
        // These are the actual three source-boundary outcomes. The separate
        // local replay also executes the exact terminal/drain production bodies.
        val finalText = if (path == "normal") text + " final" else text
        val finalBlocks = if (path == "normal") blocks + AssistantBlock("last", "text", " final") else blocks
        val terminal = base.last().copy(content = finalText, toolBlocks = finalBlocks,
            isStreaming = false, isAwaitingModelResponse = false, error = "terminal marker")
        s.raw = base.dropLast(1) + terminal
        when (path) {
            "normal", "single" -> s.stream.value = s.stream.value - "reply"
            "all" -> s.stream.value = emptyMap()
            else -> error(path)
        }
        runCurrent()
        // Explicitly do NOT replace the collector; canonical UI projection
        // / Compose can still be queued and cannot repair its captured input.
        tick()
        collector.cancel()
        println("handoff $path @$finishAt: " + frames.map { it.at to it.messages.last().content.length })
        assertTrue("old empty placeholder published: $frames", frames.all { it.messages.last().content.length >= 1073 })
        assertSame("the true final row must arrive, not a retained live copy", terminal, frames.last().messages.last())
        assertEquals(finalBlocks, frames.last().messages.last().toolBlocks)
        assertFalse(frames.last().messages.last().isStreaming)
        assertEquals("terminal marker", frames.last().messages.last().error)
        assertTrue(frames.all { it.keys == listOf("user:prompt", "msg:reply") })
    }
    @Test fun normalCompletionBeforeSampleDeliversRealFinalWithoutEmptyPlaceholder() = runTest { handoff(159, "normal") }
    @Test fun normalCompletionAfterSampleDeliversRealFinalWithoutEmptyPlaceholder() = runTest { handoff(161, "normal") }
    @Test fun singleDrainBeforeSampleCannotReExposePlaceholder() = runTest { handoff(159, "single") }
    @Test fun singleDrainAfterSampleCannotReExposePlaceholder() = runTest { handoff(161, "single") }
    @Test fun allDrainBeforeSampleCannotReExposePlaceholder() = runTest { handoff(159, "all") }
    @Test fun allDrainAfterSampleCannotReExposePlaceholder() = runTest { handoff(161, "all") }

    @Test fun queuedWakeupReadsLatestFinalEvenWhenNoNewDeltaIsPublished() = runTest {
        val s = Sources(); val frames = mutableListOf<Frame>()
        val job = attach(s, frames); runCurrent()
        advanceTimeBy(79); runCurrent()
        val final = base.last().copy(content = "new final", toolBlocks = blocks, isStreaming = false)
        s.raw = listOf(base.first(), final)
        s.stream.value = emptyMap()
        runCurrent()
        // The pending wake-up is deliberately older than this final update.
        val newerFinal = final.copy(content = "latest final")
        s.raw = listOf(base.first(), newerFinal)
        advanceTimeBy(2); runCurrent()
        assertSame(newerFinal, frames.single().messages.last())
        job.cancel()
    }

    @Test fun emptyClearDeletionAndNewRoundAreNotMaskedByPreviousLiveContent() = runTest {
        val s = Sources(); val frames = mutableListOf<Frame>()
        val job = attach(s, frames); runCurrent(); tick()
        s.raw = listOf(base.first(), base.last().copy(content = "", isStreaming = false))
        s.stream.value = emptyMap(); runCurrent(); tick()
        assertEquals("", frames.last().messages.last().content)
        assertFalse(frames.last().messages.last().isStreaming)
        s.raw = emptyList()
        // Message-key changes normally restart the effect; holding the old one
        // is stronger: any later wake-up must still not resurrect a deleted row.
        s.stream.value = mapOf("orphan" to StreamingDelta("ignored", emptyList(), false, 7))
        runCurrent(); tick()
        assertTrue(frames.last().messages.isEmpty())
        s.raw = listOf(ChatMessage("new-prompt", "user", "next"), ChatMessage("new-reply", "assistant", "", isStreaming = true))
        s.epoch = 8
        s.stream.value = emptyMap(); runCurrent(); tick()
        assertEquals(listOf("new-prompt", "new-reply"), frames.last().messages.map { it.id })
        assertEquals("", frames.last().messages.last().content)
        assertTrue(frames.last().messages.last().isStreaming)
        job.cancel()
    }

    @Test fun retrySameIdAndNewEpochDropOldDeltaWithoutKeepingOldAnswer() = runTest {
        val s = Sources(); val frames = mutableListOf<Frame>()
        val job = attach(s, frames); runCurrent(); tick()
        s.epoch = 8
        val retry = base.last().copy(content = "", toolBlocks = emptyList(), isStreaming = true)
        s.raw = listOf(base.first(), retry)
        // New map emission still carries the OLD epoch and must be ignored.
        s.stream.value = mapOf("reply" to StreamingDelta("stale", blocks, false, 7))
        runCurrent(); tick()
        assertSame(retry, frames.last().messages.last())
        assertEquals("", frames.last().messages.last().content)
        s.stream.value = mapOf("reply" to StreamingDelta("new", emptyList(), true, 8))
        runCurrent(); tick()
        assertEquals("new", frames.last().messages.last().content)
        assertTrue(frames.last().messages.last().isAwaitingModelResponse)
        job.cancel()
    }

    @Test fun independentSessionReadersCannotLeakLiveRows() {
        val first = Sources(); assertEquals(1073, first.read().messages.last().content.length)
        val next = Sources().apply { raw = emptyList(); stream.value = emptyMap() }
        assertTrue(next.read().messages.isEmpty())
        val history = listOf(ChatMessage("history", "assistant", "saved", isStreaming = false))
        next.raw = history
        assertSame(history, next.read().messages)
        assertEquals(1073, first.read().messages.last().content.length)
    }

    @Test fun pagingBridgeFilterAndProjectionIdentityRemainIntact() {
        val reader = ChatRenderReader()
        val history = (0 until 401).map { ChatMessage("m$it", "user", "history") }
        val small = history.take(3)
        assertSame(small, reader.read(small, 200, 300, emptyMap(), 7).messages)
        val tail = reader.read(history, 200, 300, emptyMap(), 7).messages
        assertEquals(200, tail.size); assertEquals("m201", tail.first().id)
        assertSame(tail, reader.read(history, 200, 300, emptyMap(), 7).messages)
        val expanded = reader.read(history, 300, 300, emptyMap(), 7).messages
        assertEquals(300, expanded.size); assertEquals("m101", expanded.first().id)
        val bridge = ChatMessage("bridge", "assistant", "(Interrupted mid-task to handle your new message. Will return to the prior task after.)")
        val visible = reader.read(listOf(small.first(), bridge, small.last()), 200, 300, emptyMap(), 7).messages
        assertEquals(listOf("m0", "m2"), visible.map { it.id })
        assertTrue(reader.read(emptyList(), 200, 300, emptyMap(), 7).messages.isEmpty())
    }

    @Test fun typingBandIgnoresQueuedPromptsButYieldsToContentAndTools() {
        val waiting = base.last().copy(toolBlocks = listOf(AssistantBlock("notice", "info")))
        val user = base.first()
        assertSame(waiting, typingAssistant(listOf(waiting, user.copy(isQueued = true))))
        assertNull(typingAssistant(listOf(waiting, user)))
        assertNull(typingAssistant(listOf(waiting.copy(content = "answer"))))
        assertNull(typingAssistant(listOf(waiting.copy(toolBlocks = blocks))))
        assertNull(typingAssistant(listOf(waiting.copy(isStreaming = false))))
        assertNull(typingAssistant(emptyList()))
    }

    @Test fun toolListKeepsOnlyAssistantToolsInOrderAcrossMessages() {
        val first = blocks[1]
        val second = first.copy(id = "second")
        val raw = listOf(
            base.first().copy(toolBlocks = listOf(first)),
            base.last().copy(toolBlocks = listOf(first.copy(kind = "thinking"), first, blocks.last())),
            base.last().copy(id = "next", toolBlocks = listOf(first.copy(kind = "info"), second)),
        )
        assertEquals(listOf(first, second), visibleToolBlocks(raw))
    }

    @Test fun largeWindowDoesNotInspectTheHiddenPrefix() {
        val row = ChatMessage("m", "user", "history")
        val raw = object : AbstractList<ChatMessage>(), RandomAccess {
            override val size = 5_000
            override fun get(index: Int): ChatMessage {
                check(index >= size - 301) { "unnecessary history read at $index" }
                return row
            }
        }
        assertEquals(200, chatMessageWindow(raw, 200, 300).messages.size)
    }

    @Test fun hiddenRowsWithinTheTailOnlyExtendTheScanByTheirOwnCount() {
        val bridge = ChatMessage("b", "assistant", "(Interrupted mid-task to handle your new message. Will return to the prior task after.)")
        val raw = object : AbstractList<ChatMessage>(), RandomAccess {
            override val size = 5_000
            override fun get(index: Int): ChatMessage {
                check(index >= size - 303) { "unnecessary history read at $index" }
                return if (index == size - 2 || index == size - 15) bridge else ChatMessage("$index", "user", "x")
            }
        }
        val window = chatMessageWindow(raw, 200, 300)
        assertTrue(window.hasOlderMessages)
        assertEquals(200, window.messages.size)
        assertEquals("4798", window.messages.first().id)
        assertFalse(window.messages.any { it.isInternalBridge })
    }

    @Test fun hiddenRowsDoNotAdvertiseAnEmptyPage() {
        val bridge = ChatMessage("b", "assistant", "(Interrupted mid-task to handle your new message. Will return to the prior task after.)")
        val visible = List(300) { ChatMessage("$it", "user", "x") }
        val raw = visible + List(50) { bridge }
        for (cap in listOf(200, 300)) {
            val window = chatMessageWindow(raw, cap, 300)
            assertEquals(visible, window.messages)
            assertFalse(window.hasOlderMessages)
        }
    }

    @Test fun windowMatchesFullFilterAroundThresholdAndPageBoundaries() {
        val bridge = ChatMessage("b", "assistant", "(Interrupted mid-task to handle your new message. Will return to the prior task after.)")
        for (size in listOf(299, 300, 301, 302, 501, 5000)) {
            for (position in listOf(-1, 0, size - 301, size - 200, size - 1)) {
                val raw = List(size) { if (it == position) bridge else ChatMessage("$it", "user", "x") }
                val full = raw.filterNot { it.isInternalBridge }
                for (cap in listOf(200, 300, 400, 600)) {
                    val expected = if (full.size <= 300) full else full.takeLast(cap)
                    val window = chatMessageWindow(raw, cap, 300)
                    assertEquals(expected, window.messages)
                    assertEquals(full.size > expected.size, window.hasOlderMessages)
                }
            }
        }
    }

    @Test fun currentReaderIsSharedByProcessDetailsAndStablePrefixAggregation() {
        val s = Sources()
        val before = s.read()
        val oldItems = buildAggregateChatItems(before.messages)
        val terminal = base.last().copy(content = text + "!", isStreaming = false, toolBlocks = blocks)
        s.raw = listOf(base.first(), terminal); s.stream.value = emptyMap()
        val process = s.read()
        val rows = buildAggregateChatItemsIncremental(oldItems, before.messages, process.messages)
        assertSame(oldItems.first(), rows.first())
        assertSame(terminal, (rows.last() as FlatChatItem.AssistantMessageItem).message)
        assertSame(terminal, process.messages.last())
    }
}
