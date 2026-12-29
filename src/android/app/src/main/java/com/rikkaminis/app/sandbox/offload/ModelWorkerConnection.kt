package com.rikkaminis.app.sandbox.offload

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import android.util.Log
import java.io.Closeable
import java.io.File

/** One request's process binding. It neither starts nor resends model work. */
internal class ModelWorkerConnection(context: Context, private val dir: File) : ServiceConnection, Closeable {
    internal enum class Liveness { UNKNOWN, ALIVE, DEAD }

    private val app = context.applicationContext
    private var bindingAttempted = false
    private var closed = false
    private var binder: IBinder? = null
    private var disconnected = false

    @Synchronized
    fun bind() {
        if (closed || bindingAttempted) return
        bindingAttempted = true
        try {
            // The request was already published with startService. Inherit the
            // client's importance while it is in flight, including its FGS in
            // the background. No AUTO_CREATE: binding must not restart a worker.
            val bound = app.bindService(
                Intent(app, ModelExecutionService::class.java).apply {
                    action = "com.rikkaminis.app.MODEL_RUN.${dir.name}"
                    putExtra(ModelExecutionService.EXTRA_REQUEST_DIR, dir.absolutePath)
                }, this, Context.BIND_IMPORTANT,
            )
            if (!bound) Log.w(TAG, "Worker binding rejected dir=${dir.name}")
        } catch (e: Exception) {
            Log.w(TAG, "Worker binding unavailable: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
        // A reconnect cannot certify an older run's process. Retain the first
        // binder, whose death remains authoritative for this request.
        if (!closed && binder == null) binder = service
    }

    @Synchronized
    override fun onServiceDisconnected(name: ComponentName?) {
        if (!closed && binder != null) disconnected = true
    }

    override fun onBindingDied(name: ComponentName?) = onServiceDisconnected(name)

    val liveness: Liveness
        @Synchronized get() {
            if (closed) return Liveness.UNKNOWN
            val first = binder ?: return Liveness.UNKNOWN
            return if (disconnected || !first.isBinderAlive) Liveness.DEAD else Liveness.ALIVE
        }

    fun confirmsDeath(staleBeat: Boolean, terminalPresent: Boolean): Boolean =
        staleBeat && !terminalPresent && liveness == Liveness.DEAD

    fun exitSummary(): String = runCatching {
        if (Build.VERSION.SDK_INT < 30) return "unavailable"
        val ref = ModelExecutionRunDir.readWorkerRef(dir, ModelExecutionDispatcher.runIdOf(dir))
            ?: return "identity_unavailable"
        val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return "unavailable"
        val exit = manager.getHistoricalProcessExitReasons(app.packageName, ref.pid, 3)
            .firstOrNull { it.timestamp >= ref.startedAtMs } ?: return "not_recorded"
        "reason=${exit.reason},status=${exit.status},importance=${exit.importance},rssKb=${exit.rss},pssKb=${exit.pss}"
    }.getOrDefault("unavailable")

    override fun close() {
        val unbind = synchronized(this) {
            if (closed) return
            closed = true
            binder = null
            // Context registers the connection before returning its Boolean;
            // even a rejected binding must be unregistered.
            bindingAttempted.also { bindingAttempted = false }
        }
        if (unbind) runCatching { app.unbindService(this) }
    }

    private companion object { const val TAG = "ModelWorkerConnection" }
}
