package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FE-5 route C step 2: JVM tests for [AgentLoopState] — the run-scoped
 * mutable state holder lifted from runAgentLoop's local `var` block.
 *
 * These pin the INITIAL VALUES of every field as the loop entry sets them,
 * so a later step that moves construction can't silently drift defaults
 * (e.g. loopExitedNormally must start false, or every normal completion
 * would take the runaway-turn path).
 *
 * Provider typing: [AgentLoopState.currentProvider] is exercised via a
 * minimal fake implementing just the surface AgentLoopState touches
 * (name/model/instanceContext); the full LLMProvider surface is irrelevant
 * to state-holder semantics.
 */
class AgentLoopStateTest {

    private fun state(): AgentLoopState = AgentLoopState(
        currentProvider = FakeProvider("fake"),
        remainingFallbacks = mutableListOf(),
        fallbackReasons = mutableListOf(),
    ).apply {
        assistantId = "assistant_123"
    }

    @Test fun `defaults — bubble fields empty`() {
        val s = state()
        assertEquals("assistant_123", s.assistantId)
        assertTrue(s.allToolBlocks.isEmpty())
        assertEquals(0, s.blockSeq)
        assertTrue(s.toolInputChunkRings.isEmpty())
        assertEquals("", s.accumulatedText)
        assertEquals(0, s.lastContextTokens)
        assertTrue(s.allToolInputs.isEmpty())
    }

    @Test fun `defaults — throttle fields reset`() {
        val s = state()
        assertEquals(0L, s.lastUiUpdateMs)
        assertEquals(0, s.lastFlushedLen)
        assertEquals(0, s.pendingChunkSb.length)
        assertEquals(0L, s.lastFileToolInputMs)
        assertEquals(0L, s.lastOtherToolInputMs)
        // [T-android-thinking-delta-main-thread-throttle] The thinking branch's
        // own throttle clock. Must start at 0 (not a sentinel): the first
        // thinking delta of a turn compares `System.currentTimeMillis() - 0`
        // against the throttle tier, which always passes — so the block is
        // created on the first delta exactly as before the throttle was added.
        // A `Long.MIN_VALUE` sentinel here would overflow that subtraction
        // (the exact trap logged for LogRingBuffer.lastSnapshotAt).
        assertEquals(0L, s.lastThinkingUiUpdateMs)
    }

    @Test fun `defaults — one-shot guards false and counters zero`() {
        val s = state()
        assertFalse(s.loopExitedNormally)
        assertFalse(s.didInjectEmptyToolReminder)
        assertFalse(s.didRetryTruncatedTurn)
        assertEquals(0, s.lengthWallEmptyHits)
        assertFalse(s.lastTurnWasLengthWall)
    }

    @Test fun `fallback lists are independent per state`() {
        val a = state()
        val b = state()
        a.remainingFallbacks.clear()
        a.fallbackReasons.add("boom")
        assertTrue(b.remainingFallbacks.isEmpty())
        assertTrue(b.fallbackReasons.isEmpty())
        assertEquals(1, a.fallbackReasons.size)
    }

    @Test fun `currentProvider is reassignable`() {
        val s = state()
        s.currentProvider = FakeProvider("fake2")
        assertEquals("fake2", s.currentProvider.name)
    }

    @Test fun `blocks can be appended and grown like the loop does`() {
        val s = state()
        s.allToolBlocks.add(AssistantBlock(id = "text_0_0_0", kind = "text", content = "hello"))
        s.blockSeq = 1
        s.accumulatedText += "hello"
        s.allToolInputs["tool_1"] = """{"a":1}"""
        s.toolInputChunkRings["tool_1"] = mutableListOf("""{"a":1}""")
        assertEquals(1, s.allToolBlocks.size)
        assertEquals("hello", s.allToolBlocks[0].content)
        assertTrue(s.allToolBlocks[0].isText)
        assertEquals(1, s.blockSeq)
        assertEquals("hello", s.accumulatedText)
        assertEquals("""{"a":1}""", s.allToolInputs["tool_1"])
        assertEquals(1, s.toolInputChunkRings["tool_1"]!!.size)
    }

    @Test fun `throttled reasoning tail preserves the first completion stamp and does not republish`() {
        val s = state()
        val buffer = StringBuilder()
        s.lastUiUpdateMs = 10_000L
        assertTrue(s.appendThinkingDelta(1, buffer, "one", 10_000L))
        assertFalse(s.appendThinkingDelta(1, buffer, " two", 10_001L))
        assertEquals("one", s.allToolBlocks.single().content)
        assertEquals("one two", buffer.toString())
        s.finishThinkingBlock(1, 10_030L)
        assertTrue(s.flushThinkingTail(1, buffer, 10_031L))
        s.finishThinkingBlock(1, 11_000L)
        assertFalse(s.flushThinkingTail(1, buffer, 11_001L))
        val block = s.allToolBlocks.single()
        assertEquals("thinking_1", block.id)
        assertEquals("one two", block.content)
        assertEquals(10_000L, block.startTimeMs)
        assertEquals(30L, block.durationMs)
        assertEquals(ToolBlockStatus.SUCCESS, block.toolStatus)
        assertEquals(10_031L, s.lastThinkingUiUpdateMs)
        assertEquals(10_000L, s.lastUiUpdateMs)
    }

    @Test fun `tail alone can create a block and never overwrites another turn`() {
        val s = state()
        val buffer = StringBuilder()
        assertFalse(s.flushThinkingTail(1, buffer, 5_000L))
        assertTrue(s.appendThinkingDelta(1, buffer, "first", 5_000L))
        buffer.clear()
        assertFalse(s.appendThinkingDelta(2, buffer, "next", 5_001L))
        assertTrue(s.flushThinkingTail(2, buffer, 5_002L))
        s.finishThinkingBlock(2, 4_999L)
        assertEquals(listOf("first", "next"), s.allToolBlocks.map { it.content })
        assertEquals(5_002L, s.allToolBlocks.last().startTimeMs)
        assertEquals(0L, s.allToolBlocks.last().durationMs)
        assertEquals(ToolBlockStatus.SUCCESS, s.allToolBlocks.last().toolStatus)
    }

    @Test fun `retry reopens all throttle gates without erasing buffers or blocks`() {
        val s = state()
        s.lastUiUpdateMs = 8_000L
        s.lastFlushedLen = 10
        s.lastFileToolInputMs = 7_990L
        s.lastOtherToolInputMs = 7_999L
        s.pendingChunkSb.append("pending")
        assertTrue(s.appendThinkingDelta(1, StringBuilder(), "a", 8_000L))
        s.resetStreamThrottle()
        assertEquals(0L, s.lastUiUpdateMs)
        assertEquals(0, s.lastFlushedLen)
        assertEquals(0L, s.lastThinkingUiUpdateMs)
        assertEquals(0L, s.lastFileToolInputMs)
        assertEquals(0L, s.lastOtherToolInputMs)
        assertEquals("pending", s.pendingChunkSb.toString())
        assertTrue(s.appendThinkingDelta(2, StringBuilder(), "b", 8_001L))
        assertEquals(listOf("a", "b"), s.allToolBlocks.map { it.content })
    }

    /** Minimal LLMProvider surface for state-holder semantics (JVM only). */
    private class FakeProvider(
        override val name: String,
    ) : com.rikkaminis.app.provider.LLMProvider {
        override var model: com.rikkaminis.app.data.model.LLMModel =
            com.rikkaminis.app.data.model.LLMModel(
                id = "m", displayName = "m", provider = "p",
            )
        override var instanceContext: com.rikkaminis.app.data.model.ProviderInstance? = null

        override suspend fun sendMessageClamped(
            messages: List<com.rikkaminis.app.data.model.LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<com.rikkaminis.app.data.model.LLMMessage.ImagePart>,
            tools: List<com.rikkaminis.app.data.model.AgentToolDefinition>,
            thinkingLevel: com.rikkaminis.app.data.model.ThinkingLevel,
        ): com.rikkaminis.app.data.model.LLMResponse =
            throw UnsupportedOperationException("state-holder test fake")

        override fun streamMessageClamped(
            messages: List<com.rikkaminis.app.data.model.LLMMessage>,
            systemPrompt: String?,
            maxTokens: Int,
            temperature: Double?,
            imageParts: List<com.rikkaminis.app.data.model.LLMMessage.ImagePart>,
            tools: List<com.rikkaminis.app.data.model.AgentToolDefinition>,
            thinkingLevel: com.rikkaminis.app.data.model.ThinkingLevel,
        ): kotlinx.coroutines.flow.Flow<com.rikkaminis.app.data.model.LLMStreamChunk> =
            throw UnsupportedOperationException("state-holder test fake")
    }
}
