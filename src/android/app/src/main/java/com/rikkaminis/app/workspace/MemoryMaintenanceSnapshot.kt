package com.rikkaminis.app.workspace

/** Read-only, no model calls, no repair, no preference/config mutation. */
data class MemoryMaintenanceSnapshot(
    val phase: String,
    val storageHealth: String,
    val sources: List<Source>,
    val pendingCount: Int?,
    val partialCount: Int?,
    val blockedCount: Int?,
    val nextDueAtMs: Long?,
    val retryAtMs: Long?,
    val callsToday: Int?,
    val callsDay: String?,
    val callsRemaining: Int?,
    val primaryEntryId: String?,
    val fallbackCount: Int?,
    val actualEntryId: String?,
    val lastError: String?,
    val lastCheckedAtMs: Long?,
    val lastPublishAtMs: Long?,
    val usageLedger: String,
) {
    data class Source(val name: String, val hash: String, val disposition: String,
                      val acceptedCount: Int?, val rejectedCount: Int?, val reasons: List<String>)
}
