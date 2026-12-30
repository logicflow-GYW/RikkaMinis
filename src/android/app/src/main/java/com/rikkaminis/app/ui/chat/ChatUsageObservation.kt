package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.agent.runtime.RemainingBudget
import com.rikkaminis.app.data.repository.ModelInteractionStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.json.JSONObject

/**
 * Room invalidates the table even when another conversation changed. Compare ordered JSON
 * before parsing and combine the independent round counter only after parsing.
 */
internal fun observeUsageTotals(
    orderedRows: Flow<List<String>>,
    interactions: Flow<ModelInteractionStats?>,
): Flow<SessionTokenStats> = orderedRows.distinctUntilChanged()
    .map { rows -> sumTokenUsage(rows) }
    .combine(interactions) { totals, rounds ->
        val complete = rounds?.complete == true
        totals.copy(
            modelInteractionRounds = recordedModelInteractionRounds(rounds?.recordedRounds ?: 0L, complete),
            interactionCoverageComplete = complete,
            interactionCoverageReason = rounds?.reason ?: if (!complete) "unrecorded_history" else null,
        )
    }
    .distinctUntilChanged()
    .flowOn(Dispatchers.Default)

private fun sumTokenUsage(rows: List<String>): SessionTokenStats {
    var input = 0L
    var output = 0L
    var cacheRead = 0L
    var cacheWrite = 0L
    var context = 0
    for (json in rows) {
        val obj = try {
            JSONObject(json)
        } catch (_: Exception) {
            continue
        }
        input += obj.optLong("inputTokens", 0L)
        output += obj.optLong("outputTokens", 0L)
        cacheRead += obj.optLong("cacheReadTokens", 0L)
        cacheWrite += obj.optLong("cacheCreationTokens", 0L)
        val ctx = obj.optInt("latestContextTokens", 0)
        if (ctx > 0) context = ctx
    }
    return SessionTokenStats(input, output, cacheRead, cacheWrite, context, null)
}

/** The run can have stricter limits than the preferences, e.g. for a scheduled task. */
internal data class RunBudgetDisplay(
    val remaining: RemainingBudget,
    val maxTurns: Int,
    val maxAttempts: Int,
    val maxTools: Int,
    val durationMs: Long,
) {
    val lowTurns get() = remaining.turnsRemaining * 10L <= maxTurns
    val lowAttempts get() = remaining.providerAttemptsRemaining * 10L <= maxAttempts
    val lowTools get() = remaining.toolCallsRemaining * 10L <= maxTools
    val lowTime get() = remaining.millisRemaining <= durationMs / 10
    val warning get() = lowTurns || lowAttempts || lowTools || lowTime
}

internal fun AgentExecutionBudget.displayBudget() = RunBudgetDisplay(
    remaining(), maxTurns, maxProviderAttempts, maxToolCalls, deadlineMonotonicMs - startedAtMonotonicMs,
)

internal fun usageClock(millis: Long): String {
    // Round a live fraction of a second up. Only an elapsed deadline should read zero.
    val seconds = if (millis <= 0L) 0L else 1L + (millis - 1L) / 1000L
    return "%d:%02d:%02d".format(java.util.Locale.ROOT, seconds / 3600, (seconds / 60) % 60, seconds % 60)
}
