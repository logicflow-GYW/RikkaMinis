package com.rikkaminis.app.config

import android.content.SharedPreferences
import com.rikkaminis.app.config.fields.PrefsBoolField
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs as Limits

/** The same fields feed CLI writes and registry-based configuration backups. */
internal fun runtimeContextManagementFields(prefs: SharedPreferences): List<ConfigField> = listOf(
    PrefsBoolField(
        path = "runtime.autoContextOffloadEnabled",
        displayName = "Automatically offload large results",
        description = "Replace older tool results and images with saved-file references, including request image-budget recovery. Applies to new operations; existing file references remain. Default true.",
        prefs = prefs, key = Limits.KEY_AUTO_CONTEXT_OFFLOAD_ENABLED,
        defaultValue = Limits.DEFAULT_AUTO_CONTEXT_OFFLOAD_ENABLED,
    ),
    PrefsBoolField(
        path = "runtime.autoCompactEnabled",
        displayName = "Automatically summarize context",
        description = "Allow new automatic summaries before sending, within loops, and during context recovery. Manual compaction remains available. Default true.",
        prefs = prefs, key = Limits.KEY_AUTO_COMPACT_ENABLED,
        defaultValue = Limits.DEFAULT_AUTO_COMPACT_ENABLED,
    ),
    PrefsBoolField(
        path = "runtime.autoContextTrimEnabled",
        displayName = "Automatically trim old context",
        description = "Allow removing old turns from subsequent model requests, including provider context-limit recovery. Default true. If allowed measures cannot fit the request, preserve progress and pause.",
        prefs = prefs, key = Limits.KEY_AUTO_CONTEXT_TRIM_ENABLED,
        defaultValue = Limits.DEFAULT_AUTO_CONTEXT_TRIM_ENABLED,
    ),
)
