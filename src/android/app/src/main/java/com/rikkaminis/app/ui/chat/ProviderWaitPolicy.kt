package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.R
import com.rikkaminis.app.data.model.LLMError
import com.rikkaminis.app.data.routing.MemberHealth
import com.rikkaminis.app.sandbox.offload.ModelStreamErrorException

internal fun Throwable.providerLimit(): LLMError.RateLimited? = when (this) {
    is LLMError.RateLimited -> this
    is ModelStreamErrorException -> rateLimit
    else -> null
}

internal fun LLMError.RateLimited.summary(string: (Int, Array<out Any>) -> String): String {
    val waitMs = retryAfterMs
    return when {
        quotaExhausted -> string(R.string.provider_quota_exhausted, emptyArray())
        waitMs != null && waitMs > 0L ->
            string(R.string.provider_wait_seconds, arrayOf(1L + (waitMs - 1L) / 1000L))
        else -> string(R.string.provider_rate_limited, emptyArray())
    }
}

/** Resume only a server-timed, unstarted request. Refusals with no deadline
 * receive local backoff but no scheduled wakeup. Longer holds remain in force. */
internal fun MemberHealth.Cooling.autoResumeDeadline(nowMs: Long, emptyAttempt: Boolean): Long? {
    if (!emptyAttempt || quotaExhausted || !providerDirected) return null
    return untilMs.takeIf { it - nowMs in 1L..86_400_000L }
}

internal fun MemberHealth.Cooling.asRateLimit(nowMs: Long): LLMError.RateLimited =
    LLMError.RateLimited((untilMs - nowMs).coerceAtLeast(0), quotaExhausted)
