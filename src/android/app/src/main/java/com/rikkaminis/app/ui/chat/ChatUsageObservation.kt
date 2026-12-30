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

/** Counts of rows with known values. A damaged row still counts towards coverage. */
data class TokenReports(
    val rows: Int = 0,
    val inputs: Int = 0,
    val outputs: Int = 0,
    val reads: Int = 0,
    val writes: Int = 0,
)

/** Raw totals stay independent of reporting coverage and of the dispatch ledger. */
data class SessionTokenStats(
    val input: Long,
    val output: Long,
    val cacheRead: Long,
    val cacheWrite: Long,
    val context: Int,
    val modelInteractionRounds: Long?,
    val interactionCoverageComplete: Boolean = true,
    val interactionCoverageReason: String? = null,
    val reports: TokenReports = TokenReports(),
) {
    private val empty get() = reports.rows == 0 && interactionCoverageComplete && modelInteractionRounds == 0L
    val reportedInput get() = (input + cacheRead + cacheWrite).takeIf { empty || reports.inputs > 0 || it > 0 }
    val reportedOutput get() = output.takeIf { empty || reports.outputs > 0 }
    val reportedRead get() = cacheRead.takeIf { reports.reads > 0 }
    val reportedWrite get() = cacheWrite.takeIf { reports.writes > 0 }
    val lastContext get() = context.takeIf { it > 0 }

    // A provider may report reads but no cache writes. Only a complete read
    // numerator and a known, non-empty input denominator support a rate.
    val cacheHitPercent: Double?
        get() = reportedInput?.takeIf {
            it > 0 && reports.inputs == reports.rows && reports.reads == reports.rows
        }?.let { 100.0 * cacheRead / it }
}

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
    var inputs = 0
    var outputs = 0
    var reads = 0
    var writes = 0
    for (json in rows) {
        val obj = try {
            JSONObject(json)
        } catch (_: Exception) {
            continue
        }
        val fresh = obj.optLong("inputTokens", -1L)
        val generated = obj.optLong("outputTokens", -1L)
        // Match the usage statistics page for transcripts written with the old names.
        val read = obj.optLong("cacheReadTokens", obj.optLong("cacheReadInputTokens", -1L))
        val write = obj.optLong("cacheCreationTokens", obj.optLong("cacheCreationInputTokens", -1L))
        if (fresh >= 0) {
            input += fresh
            inputs++
        }
        if (generated >= 0) {
            output += generated
            outputs++
        }
        // Older writers stored 0 for both null and zero. Positive values
        // remain useful even when the explicit presence flags are absent.
        if (read > 0 || (read == 0L && obj.optBoolean("hasCacheRead"))) {
            cacheRead += read
            reads++
        }
        if (write > 0 || (write == 0L && obj.optBoolean("hasCacheCreation"))) {
            cacheWrite += write
            writes++
        }
        val ctx = obj.optInt("latestContextTokens", 0)
        if (ctx > 0) context = ctx
    }
    return SessionTokenStats(
        input, output, cacheRead, cacheWrite, context, null,
        reports = TokenReports(rows.size, inputs, outputs, reads, writes),
    )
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
