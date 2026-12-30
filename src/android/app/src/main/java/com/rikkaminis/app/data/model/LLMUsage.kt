package com.rikkaminis.app.data.model

import kotlinx.serialization.Serializable

@Serializable
data class LLMUsage(
    val inputTokens: Int,
    val outputTokens: Int,
    val cacheCreationInputTokens: Int? = null,
    val cacheReadInputTokens: Int? = null,
    /**
     * The total input token count reported by the API for this call.
     * Represents how much of the context window has been consumed.
     * Used by dynamicMaxTokens() to compute remaining space.
     * Mirrors iOS's latestContextTokens.
     */
    val latestContextTokens: Int = 0,
) {
    /** A stream can end with output alone or a repeated prompt total without
     * its cache breakdown. Keep fresh and cached input from the same frame.
     * A complete report can legitimately have zero fresh tokens. */
    internal fun withPreviousInput(previous: LLMUsage?): LLMUsage {
        if (previous == null) return this
        val outputOnly = latestContextTokens == 0 && inputTokens == 0 &&
            (cacheReadInputTokens ?: 0) == 0 && (cacheCreationInputTokens ?: 0) == 0
        val repeatedTotal = latestContextTokens > 0 && latestContextTokens == previous.latestContextTokens &&
            cacheReadInputTokens == null && cacheCreationInputTokens == null
        return if (outputOnly || repeatedTotal) previous.copy(outputTokens = outputTokens) else this
    }
}
