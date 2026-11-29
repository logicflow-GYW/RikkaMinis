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
    ): Boolean {
        while (!budget.expired()) {
            currentCoroutineContext().ensureActive()
            val lease = ModelExecutionHandoff.tryLock(dir.parentFile!!)
            if (lease != null) {
                lease.use {
                    currentCoroutineContext().ensureActive()
                    if (budget.expired() || ModelExecutionHandoff.stopped(dir)) return false
                    if (recovery && ModelExecutionHandoff.accepted(dir)) return false
                    ModelExecutionHandoff.publishLease(dir, budget.deadlineMs)
                    if (!recovery) {
                        context.startService(intent)
                    } else if (!AgentForegroundService.startWorkerIfForeground(intent)) {
                        val state = ActivityManager.RunningAppProcessInfo()
                        ActivityManager.getMyMemoryState(state)
                        if (state.importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) return false
                        context.startService(intent)
                    }
                    return true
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
        ModelServiceNotAcceptedException(
            context.getString(R.string.model_service_not_accepted, budget.timeoutMs / 1000L),
            runId,
        )
}
