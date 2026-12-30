package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.LLMMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContextPauseContinuationTest {
    @Test fun lost_projection_uses_current_assistant_text_with_bounded_tail() {
        val current = "The current edited durable answer: " + "x".repeat(100)
        assertEquals(current.takeLast(80), contextContinuationTailAfterProjectionLoss(listOf(
            LLMMessage(LLMMessage.Role.ASSISTANT, current),
        )))
    }

    @Test fun structured_assistant_text_and_thinking_only_keep_continuation_intent() {
        assertEquals("current structured answer", contextContinuationTailAfterProjectionLoss(listOf(
            LLMMessage(LLMMessage.Role.ASSISTANT, "", contentParts = listOf(AgentContentPart.Text("current structured answer"))),
        )))
        assertEquals("", contextContinuationTailAfterProjectionLoss(listOf(
            LLMMessage(LLMMessage.Role.ASSISTANT, "", reasoningContent = "persisted thinking"),
        )))
    }

    @Test fun user_or_completed_tool_result_tail_does_not_create_continuation() {
        assertNull(contextContinuationTailAfterProjectionLoss(emptyList()))
        assertNull(contextContinuationTailAfterProjectionLoss(listOf(LLMMessage(LLMMessage.Role.USER, "pending request"))))
        assertNull(contextContinuationTailAfterProjectionLoss(listOf(
            LLMMessage(LLMMessage.Role.ASSISTANT, "older answer"),
            LLMMessage(LLMMessage.Role.USER, "", contentParts = listOf(AgentContentPart.ToolResult("call-1", "file_read", "saved result"))),
        )))
    }
}
