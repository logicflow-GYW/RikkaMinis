package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.data.model.AgentToolDefinition
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.sandbox.offload.ModelStreamErrorException
import com.rikkaminis.app.sandbox.offload.ProviderExecutionGateway
import com.rikkaminis.app.provider.LLMProvider
import kotlinx.coroutines.flow.Flow

// [FE-5 batch 8] Offloaded stream turn (streamChatTurnOffloaded) extracted
// verbatim from ChatViewModel as an extension function.


/**
 * Direction A: stream a chat turn through the [ProviderExecutionGateway]
 * (:modelservice process) so native heap from the LLM call is reclaimed
 * when the worker self-reaps.
 *
 * TF-D: the app process NEVER falls back to an in-process provider call.
 * A cold Flow is returned; failure surfaces when collected as a typed
 * [ModelExecutionStreamException] (0-chunk → caller MAY retry, has-chunk →
 * caller MUST NOT re-send). There is no silent in-process fallback.
 */
internal fun ChatViewModel.streamChatTurnOffloaded(
    provider: LLMProvider,
    messages: List<LLMMessage>,
    systemPrompt: String?,
    maxTokens: Int,
    temperature: Double?,
    imageParts: List<LLMMessage.ImagePart>,
    tools: List<AgentToolDefinition>,
    thinkingLevel: ThinkingLevel,
    // [surgery-1120 A-01] Stable per-attempt transcript identity + commit hook.
    turnId: String? = null,
    transcriptCommit: com.rikkaminis.app.sandbox.offload.TranscriptCommitHandle? = null,
): Flow<LLMStreamChunk> {
    val instance = provider.instanceContext
        ?: throw ModelStreamErrorException(
            "no provider instance context for remote execution",
            hadChunks = false,
        )
    AppLogger.info(
        ChatViewModel.TAG_STREAM,
        "chat stream offload -> :modelservice provider=${provider.name} model=${provider.model.id}",
    )
    // Single gateway path — no in-process fallback exists by design.
    return ProviderExecutionGateway.stream(
        context = context,
        instance = instance,
        model = provider.model,
        // ContextRequestPreparer already applied the final privacy projection
        // and measured it, including any longer redaction placeholders. Pass
        // that exact snapshot through instead of projecting again after Ready.
        messages = messages,
        systemPrompt = systemPrompt,
        maxTokens = maxTokens,
        temperature = temperature,
        imageParts = imageParts,
        tools = tools,
        thinkingLevel = thinkingLevel,
        // [FIX-1 / F-191] The Enhanced Cache toggle used to be stamped onto the
        // provider object in AgentLoopEngine, but this path rebuilds its
        // provider inside :modelservice — the stamped object never sent a
        // request. Read the toggle from the ViewModel (this extension runs on
        // it) and carry it across the boundary instead, so the worker can stamp
        // the provider that actually talks to the API.
        enhancedCache = enhancedCacheEnabled.value,
        // [fix/partial-stream-recovery] Stamp the owning session so a killed
        // run's partial stream.jsonl is recoverable at cold start. Same
        // draft-vs-real resolution the preview update path uses.
        sessionId = realSessionId.ifEmpty { sessionId },
        turnId = turnId,
        transcriptCommit = transcriptCommit,
    )
}
