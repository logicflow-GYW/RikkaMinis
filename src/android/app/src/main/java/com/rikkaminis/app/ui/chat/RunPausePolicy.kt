package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.routing.MemberHealth
import kotlinx.coroutines.delay

internal const val RATE_WAIT = "rate_wait_"
internal const val RATE_MANUAL = "rate_manual_"
internal const val RUN_BUDGET = "run_budget_"

internal fun String.isRatePause() = startsWith(RATE_WAIT) || startsWith(RATE_MANUAL)

internal fun String.rateDeadline(): Long? {
    if (!isRatePause()) return null
    val digits = substring(if (startsWith(RATE_WAIT)) RATE_WAIT.length else RATE_MANUAL.length)
    return digits.takeIf { it.all { ch -> ch in '0'..'9' } }?.toLongOrNull()?.takeIf { it > 0L }
}

// One wakeup per paused stream, including a later turn in that stream.
internal fun String.afterRateResume(): String =
    if (startsWith(RATE_WAIT)) RATE_MANUAL + removePrefix(RATE_WAIT) else this

/** A changed projection or budget is not a changed rate-limit route. Missing
 * old route metadata stays conservative until the saved deadline expires. */
internal fun ContextPauseEntity.rateRouteChanged(model: String?, scope: String): Boolean {
    if (model.isNullOrBlank() || scope.isBlank()) return false
    val savedScope = conditionFingerprint.substringBefore(':', missingDelimiterValue = "")
    return (modelId.isNotBlank() && modelId != model) ||
        (savedScope.isNotBlank() && savedScope != scope)
}

/** The old server's deadline only applies to its route; the newly selected
 * route's own hold still applies to a manual request. Null stays fail-closed. */
internal fun String.rateResumeDeadline(
    rateRouteChanged: Boolean,
    cooldown: MemberHealth.Cooling? = null,
): Long? = rateDeadline()?.let { maxOf(if (rateRouteChanged) 0L else it, cooldown?.untilMs ?: 0L) }

internal fun String.canResumePause(
    now: Long,
    rateRouteChanged: Boolean = false,
    unchanged: () -> Boolean,
): Boolean = when {
    startsWith(RUN_BUDGET) -> true
    isRatePause() -> rateResumeDeadline(rateRouteChanged)?.let { now >= it } == true
    else -> !unchanged()
}

internal fun ContextPauseEntity.matchesRateRequest(model: String?, scope: String, fingerprint: String): Boolean =
    reason.startsWith(RATE_WAIT) && reason.rateDeadline() != null &&
        modelId.isNotBlank() && modelId == model && scope.isNotBlank() &&
        conditionFingerprint.startsWith("$scope:") && conditionFingerprint == fingerprint

/** Re-read the shared route after sleeping. Another chat can extend a hold or
 * receive a quota refusal. No session slot is held while this coroutine waits. */
internal suspend fun awaitRateWake(
    deadline: Long,
    health: () -> MemberHealth,
    now: () -> Long = System::currentTimeMillis,
    sleep: suspend (Long) -> Unit = { delay(it) },
): Boolean {
    while (true) {
        val time = now()
        val until = when (val state = health()) {
            MemberHealth.Healthy -> deadline
            is MemberHealth.Cooling -> {
                if (!state.providerDirected || state.quotaExhausted) return false
                maxOf(deadline, state.untilMs)
            }
            else -> return false
        }
        if (time >= until) return true
        if (until - time !in 1L..86_400_000L) return false
        // Wall clock adjustments and Android deep sleep can move the deadline.
        sleep(minOf(until - time, 30_000L))
    }
}
