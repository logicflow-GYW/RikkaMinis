package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.routing.MemberHealth

/** The last report belongs to the transcript. Only the effective window follows model changes. */
internal data class UsageWindow(
    val effective: Int?,
    val modelSource: LLMModel.ContextWindowSource?,
    val groupLimit: Int?,
    val modelLimit: Int? = null,
) {
    val estimated get() = modelSource == LLMModel.ContextWindowSource.HEURISTIC
    val groupApplied get() = groupLimit != null && groupLimit == effective &&
        (estimated || modelLimit == null || groupLimit < modelLimit)
    fun exceededBy(report: Int?) = effective != null && report != null && report > effective
}

internal enum class UsageLimit { TURNS, ATTEMPTS, TOOLS, TIME }

internal val RunBudgetDisplay.lowLimits: List<UsageLimit>
    get() = buildList {
        if (lowTurns) add(UsageLimit.TURNS)
        if (lowAttempts) add(UsageLimit.ATTEMPTS)
        if (lowTools) add(UsageLimit.TOOLS)
        if (lowTime) add(UsageLimit.TIME)
    }

internal enum class RateAction { AUTO, MANUAL, RETRY }

internal sealed interface UsageStatus {
    data object Queued : UsageStatus
    data class Running(val budget: RunBudgetDisplay?) : UsageStatus
    data class BudgetPause(val limit: String) : UsageStatus
    data class RateLimit(val wait: String?, val action: RateAction) : UsageStatus
    enum class Pause : UsageStatus { QUOTA, IMAGE, COMPACT, PENDING_SEND, CONTEXT, INTERRUPTED }
}

internal fun ChatMessage.hasProviderLimit(route: String?) =
    !error.isNullOrBlank() && limitedRoute != null && limitedRoute == route

/** Match ChatScreen's pause precedence. Shared provider health alone is not a session pause. */
internal fun usageStatus(
    streaming: Boolean,
    budget: RunBudgetDisplay?,
    reason: String?,
    cooldown: MemberHealth.Cooling?,
    nowMs: Long,
    failedRequest: Boolean = false,
    resumable: Boolean = false,
    providerLimited: Boolean = false,
    queued: Boolean = false,
): UsageStatus? {
    // Streaming is claimed before acquiring a slot. The queue is per session,
    // so a sibling waiter must not hide this run's live budget.
    if (streaming && queued && budget == null) return UsageStatus.Queued
    if (streaming) return UsageStatus.Running(budget)
    if (reason == null && budget != null) return UsageStatus.Running(budget)
    val ratePause = reason?.isRatePause() == true
    if (ratePause || (reason == null && providerLimited && cooldown != null)) {
        if (cooldown?.quotaExhausted == true) return UsageStatus.Pause.QUOTA
        // Local backoff is not a provider deadline. Another chat can extend
        // the hold, and an expired wait must not display a perpetual 0:00:00.
        val deadline = reason?.rateDeadline()
        val serverUntil = cooldown?.takeIf { it.providerDirected }?.untilMs
        val until = maxOf(deadline ?: 0L, serverUntil ?: 0L)
        val action = when {
            deadline == null -> RateAction.RETRY
            reason.startsWith(RATE_WAIT) && cooldown?.providerDirected != false -> RateAction.AUTO
            else -> RateAction.MANUAL
        }
        return UsageStatus.RateLimit(until.takeIf { it > nowMs }?.let { usageClock(it - nowMs) }, action)
    }
    return when {
        reason == null -> UsageStatus.Pause.INTERRUPTED.takeIf { resumable && !failedRequest }
        reason.startsWith(RUN_BUDGET) -> UsageStatus.BudgetPause(reason.removePrefix(RUN_BUDGET))
        reason == ContextPauseDescriptor.IMAGE_BUDGET -> UsageStatus.Pause.IMAGE
        reason == ContextPauseDescriptor.COMPACT_IN_FLIGHT -> UsageStatus.Pause.COMPACT
        reason == "preparing_request" -> UsageStatus.Pause.PENDING_SEND
        else -> UsageStatus.Pause.CONTEXT
    }
}
