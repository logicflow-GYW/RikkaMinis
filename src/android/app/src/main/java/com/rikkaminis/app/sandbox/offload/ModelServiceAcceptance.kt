package com.rikkaminis.app.sandbox.offload

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.rikkaminis.app.R
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.service.AgentForegroundService
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File

/** Client only: no prefs IPC to the worker, no implicit system restart or new foreground service. */
object ModelServiceAcceptance {
    const val ERROR = "model_service_not_accepted"
    const val POLL_MS = 25L

    fun snapshot(): ModelServiceAcceptBudget = ModelServiceAcceptBudget(
        AgentRuntimeLimitsPrefs.modelServiceAcceptTimeoutSec() * 1000L,
        SystemClock::elapsedRealtime,
    )

    /** Same intent/run and lease for both deliveries. Hold the shared lock across startService. */
    suspend fun publish(
        context: Context,
        dir: File,
        intent: Intent,
        budget: ModelServiceAcceptBudget,
        recovery: Boolean,
        isCancelled: () -> Boolean = { false },
    ): Boolean {
        while (!budget.expired()) {
            currentCoroutineContext().ensureActive()
            if (isCancelled()) throw kotlinx.coroutines.CancellationException("model call cancelled")
            val lease = ModelExecutionHandoff.tryLock(dir.parentFile!!)
            if (lease != null) {
                lease.use {
                    currentCoroutineContext().ensureActive()
                    if (isCancelled()) throw kotlinx.coroutines.CancellationException("model call cancelled")
                    if (budget.expired() || ModelExecutionHandoff.stopped(dir)) return false
                    if (recovery && ModelExecutionHandoff.accepted(dir)) return false
                    ModelExecutionHandoff.publishLease(dir, budget.deadlineMs)
                    if (!recovery) return context.startService(intent) != null
                    val state = ActivityManager.RunningAppProcessInfo()
                    ActivityManager.getMyMemoryState(state)
                    if (state.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
                        return context.startService(intent) != null
                    }
                    return AgentForegroundService.startWorkerIfForeground(intent) ?: false
                }
            }
            delay(POLL_MS)
        }
        return false
    }

    /** Typed local failure envelope; built here so the request carrier has no result keys. */
    fun expiredResultJson(message: String): String = JSONObject()
        .put("error", ERROR)
        .put("message", message)
        .put("exit_code", 1)
        .toString()

    fun failure(context: Context, budget: ModelServiceAcceptBudget, runId: String): ModelServiceNotAcceptedException =
        failure(context, budget.timeoutMs, runId)

    fun failure(context: Context, waitedMs: Long, runId: String): ModelServiceNotAcceptedException =
        ModelServiceNotAcceptedException(
            context.getString(R.string.model_service_not_accepted, ((waitedMs + 999L) / 1000L).coerceAtLeast(1L)),
            runId,
        )

    internal fun isNotAcceptedResult(result: String): Boolean =
        ERROR in result && ModelExecutionRetryPolicy.errorCodeOf(result) == ERROR
}
