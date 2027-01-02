package com.rikkaminis.app.crash

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Next-launch diagnostics only. Call on an IO dispatcher after the worker-process startup branches. */
internal object NativeExitTraceCollector {
    private val started = AtomicBoolean(false)

    fun collect(context: Context) {
        // Native tombstone protobuf streams are supported from Android 12. Never initialize
        // this collector in :modelservice/:toolservice or gather another process's evidence.
        if (Build.VERSION.SDK_INT < 31 || Application.getProcessName() != context.packageName) return
        if (!started.compareAndSet(false, true)) return
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
        val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 16).map { exit ->
            NativeExitTrace(
                processName = exit.processName,
                pid = exit.pid,
                timestampMs = exit.timestamp,
                isNativeCrash = exit.reason == ApplicationExitInfo.REASON_CRASH_NATIVE,
                openTrace = { exit.traceInputStream },
            )
        }
        NativeTombstoneStore(File(context.filesDir, "logs"), context.packageName)
            .collect(exits, System.currentTimeMillis())
    }
}
