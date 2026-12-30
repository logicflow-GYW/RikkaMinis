package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.conversation.ContextEstimator
import com.rikkaminis.app.conversation.PreflightVerdict
import com.rikkaminis.app.conversation.preflightContextBudget
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.LLMMessage
import com.rikkaminis.app.data.model.ThinkingLevel
import com.rikkaminis.app.provider.ImageBudget
import com.rikkaminis.app.provider.LLMProvider

/** Storage failures at the client dispatch boundary must never be retried as
 * provider failures, since their durable state may already have committed. */
internal class ChatDispatchPersistenceException(cause: Throwable) : Exception("Could not save chat dispatch state", cause)

internal sealed interface HistoryActionResult {
    data object Disabled : HistoryActionResult
    data object Unchanged : HistoryActionResult
    data class Changed(val removedMessages: Int) : HistoryActionResult
    data object InFlight : HistoryActionResult
}

internal data class ContextManagementPolicy(
    val offload: Boolean,
    val compact: Boolean,
    val trim: Boolean,
) {
    companion object {
        fun current() = ContextManagementPolicy(
            AgentRuntimeLimitsPrefs.autoContextOffloadEnabled(),
            AgentRuntimeLimitsPrefs.autoCompactEnabled(),
            AgentRuntimeLimitsPrefs.autoContextTrimEnabled(),
        )
    }
}

internal data class ContextPauseDescriptor(
    val reason: String,
    val runId: String,
    val logicalRoundId: String,
    val providerScope: String,
    val modelId: String,
    val inputTokens: Long,
    val windowTokens: Int,
    val outputFloor: Int,
    val continuationTail: String? = null,
    val providerWindowTokens: Int? = null,
) {
    companion object {
        const val CONTEXT_LIMIT = "context_limit"
        const val IMAGE_BUDGET = "image_budget"
        const val COMPACT_IN_FLIGHT = "compact_in_flight"
    }
}

internal sealed interface AgentLoopRunResult {
    data object Completed : AgentLoopRunResult
    data object Failed : AgentLoopRunResult
    data class ContextPaused(val descriptor: ContextPauseDescriptor) : AgentLoopRunResult
}

internal sealed interface PrepareContextResult {
    data class Ready(
        val messages: List<LLMMessage>,
        val baseMessages: List<LLMMessage>,
        val rawEstimate: Long,
        val calibratedEstimate: Long,
        val maxTokens: Int,
        val thinkingLevel: ThinkingLevel,
    ) : PrepareContextResult
    data class Blocked(
        val reason: String,
        val inputTokens: Long,
        val windowTokens: Int,
        val outputFloor: Int,
    ) : PrepareContextResult
}

/** Bytes actually present in the outgoing projection. The two message image
 * carriers may point at the same array; count it once within that message. */
internal fun requestImageBytes(messages: List<LLMMessage>): Long = messages.sumOf { message ->
    val seen = java.util.IdentityHashMap<ByteArray, Boolean>()
    fun size(bytes: ByteArray?): Long =
        if (bytes != null && seen.put(bytes, true) == null) bytes.size.toLong() else 0L
    message.contentParts.sumOf { part ->
        when (part) {
            is AgentContentPart.ImageData -> size(part.data)
            is AgentContentPart.ToolResult -> size(part.imageData)
            else -> 0L
        }
    } + message.imageParts.sumOf { size(it.data) }
}

/** One instance per logical interaction, shared by its retries and fallbacks.
 * Every action is bounded and every decision uses a newly captured projection.
 * A no-op can never turn an oversized request into permission to dispatch. */
internal class ContextRequestPreparer(private val host: AgentLoopHost) {
    private val attempted = mutableSetOf<String>()

    suspend fun prepare(
        provider: LLMProvider,
        systemPrompt: String?,
        requestedMaxTokens: Int,
        outputFloor: Int,
        calibrationPercent: Long,
        reminder: LLMMessage? = null,
        windowOverride: Int? = null,
    ): PrepareContextResult {
        // A provider correction is a ceiling, not a replacement for a newer
        // user/group limit. Re-read the live capacity at every projection.
        fun window() = ContextOvershootRetry.effectiveWindow(
            host.effectiveContextWindowTokens() ?: 0, windowOverride,
        )
        fun capture(): PrepareContextResult.Ready {
            val thinkingLevel = host.thinkingLevel
            val history = guardAnthropicReplayHistory(host.effectiveAgentHistory(), host.agentHistory)
            val base = if (host.contextManagementPolicy.offload) host.applyRequestImageBudget(history) else history
            var max = requestedMaxTokens
            var messages = base
            var raw = 0L
            var calibrated = 0L
            // Shrinking output can change prefill support. Re-project the real
            // reminder at the resulting cap, then validate that exact request.
            repeat(3) {
                val withReminder = if (reminder != null && !provider.supportsPrefillForRequest(max, thinkingLevel)) {
                    base + reminder
                } else base
                messages = host.projectMessagesForModel(withReminder)
                raw = ContextEstimator.estimateRequestTokens(messages, systemPrompt, host.agentTools)
                calibrated = raw * calibrationPercent / 100
                val verdict = preflightContextBudget(window(), calibrated, max, outputFloor)
                val shrunk = verdict.suggestedMaxTokens
                if (shrunk == null) return PrepareContextResult.Ready(messages, base, raw, calibrated, max, thinkingLevel)
                max = minOf(max, shrunk)
            }
            return PrepareContextResult.Ready(messages, base, raw, calibrated, max, thinkingLevel)
        }
        fun fits(reading: PrepareContextResult.Ready) =
            requestImageBytes(reading.messages) <= ImageBudget.requestMaxBytes() &&
                preflightContextBudget(window(), reading.calibratedEstimate, reading.maxTokens, outputFloor)
                    .decision == PreflightVerdict.Decision.PASS

        var reading = capture()
        // Never trim or launch another summary across an in-flight marker's
        // anchor. An independently fitting original projection may still run.
        if (host.isContextCompacting) {
            host.awaitContextCompaction()
            reading = capture()
            if (host.isContextCompacting) {
                return if (fits(reading)) reading else PrepareContextResult.Blocked(
                    ContextPauseDescriptor.COMPACT_IN_FLIGHT, reading.calibratedEstimate, window(), outputFloor,
                )
            }
        }
        val actionKey = "${window()}:${host.contextManagementPolicy}"
        fun pressure() = reading.calibratedEstimate.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        if (host.contextManagementPolicy.offload && attempted.add("offload:$actionKey")) {
            host.offloadContextIfNeeded(window(), pressure(), force = !fits(reading))
            reading = capture()
        }
        if (host.contextManagementPolicy.compact && attempted.add("compact:$actionKey")) {
            val imagePressure = requestImageBytes(reading.messages) > ImageBudget.requestMaxBytes()
            host.maybeAutoCompactInLoop(window(), if (imagePressure) maxOf(pressure(), window()) else pressure())
            reading = capture()
        }
        if (host.isContextCompacting) {
            return if (fits(reading)) reading else PrepareContextResult.Blocked(
                ContextPauseDescriptor.COMPACT_IN_FLIGHT, reading.calibratedEstimate, window(), outputFloor,
            )
        }
        if (fits(reading)) return reading
        if (host.contextManagementPolicy.trim && attempted.add("trim:$actionKey")) {
            // Image pressure also needs to let the trimmer consider removing
            // image-bearing old turns even when their text estimate is small.
            host.trimContextHistoryResult(window(), maxOf(pressure(), window()))
            reading = capture()
        }
        if (fits(reading)) return reading
        return PrepareContextResult.Blocked(
            if (requestImageBytes(reading.messages) > ImageBudget.requestMaxBytes()) {
                ContextPauseDescriptor.IMAGE_BUDGET
            } else ContextPauseDescriptor.CONTEXT_LIMIT,
            reading.calibratedEstimate, window(), outputFloor,
        )
    }
}
