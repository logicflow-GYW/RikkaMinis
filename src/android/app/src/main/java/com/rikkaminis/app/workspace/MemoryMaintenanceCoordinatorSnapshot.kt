package com.rikkaminis.app.workspace

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Same immutable projection is collected by Settings and serialized by minis-config. No raw answers/quotes. */
data class MemoryMaintenanceCoordinatorSnapshot(
    val maintenance: MemoryMaintenanceSnapshot,
    val status: String,
    val enabled: Boolean?,
    val primaryAvailable: Boolean?,
    val observedAtMs: Long?,
    val foreground: Boolean,
    val nextWakeAtMs: Long?,
    val budgetResetAtMs: Long?,
    val effectiveCallsRemaining: Int?,
    val hot: Hot?,
    val semanticIndexHealth: String = "unknown",
) {
    data class Hot(val count: Int, val total: Int, val bytes: Int, val omitted: Int,
                   val legacyBlocks: Int, val provenanceUnknown: Int,
                   /**
                    * [maint-coverage-1205] Ledger dates whose section carries no
                    * rule at all. They are reported as "distilled" and are
                    * therefore never revisited, so the number has to be visible:
                    * a coverage claim nobody can check is how 120 logs stayed
                    * undistilled while the screen said everything was handled.
                    */
                   val emptyLedgerDates: Int = 0)

    companion object {
        fun unknown() = MemoryMaintenanceCoordinatorSnapshot(
            MemoryMaintenanceSnapshot("unknown", "unknown", emptyList(), null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, "unknown"),
            "unknown", null, null, null, false, null, null, null, null,
        )

        fun capture(raw: MemoryMaintenanceSnapshot, state: MemoryMaintenanceModel.State?,
                    available: Set<String>, view: MemoryRuleProjection.View?, now: Long,
                    foreground: Boolean, emptyLedgerDates: Int = 0): MemoryMaintenanceCoordinatorSnapshot {
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
            val remaining = raw.callsToday?.let {
                if (raw.callsDay == day) (MemoryMaintenancePolicy.MAX_CALLS_PER_DAY - it).coerceAtLeast(0)
                else MemoryMaintenancePolicy.MAX_CALLS_PER_DAY
            }
            // Reasons in state/receipts can contain untrusted strings from an old app.
            // Export reason CODES, never arbitrary raw detail (not even after regex redaction).
            val safe = raw.copy(lastError = raw.lastError?.takeIf { it.isNotBlank() }?.let(::reasonCode),
                sources = raw.sources.map { it.copy(reasons = it.reasons.map(::reasonCode).distinct()) })
            return MemoryMaintenanceCoordinatorSnapshot(safe, state?.lastStatus ?: "unknown",
                state?.aiEnabled, state?.primaryEntryId?.let { it in available }, now, foreground, null,
                MemoryMaintenanceCoordinator.nextMidnight(now), remaining,
                view?.let { Hot(it.entries.size, it.totalCount, it.utf8Bytes, it.omittedCount,
                    it.legacyBlockCount, it.unknownSourceCount, emptyLedgerDates) })
        }

        fun reasonCode(reason: String): String = when {
            reason.startsWith("outcome_unknown") -> "outcome_unknown"
            reason.startsWith("rollup version ledger") -> "version_ledger_unreadable"
            reason.startsWith("could not publish MEMORY-ROLLUP") -> "local_publish_retry"
            reason.startsWith("source edited") || reason.startsWith("source changed") -> "source_changed"
            reason.startsWith("source exceeds") || reason.startsWith("batch prompt exceeds") -> "source_over_budget"
            // [maint-visibility-1205] A cut answer is its own, actionable outcome:
            // the batch was too big for MAX_OUTPUT_TOKENS, not unparseable. This
            // prefix used to fall through to "details_withheld", so the screen
            // showed "no details available" for the one failure the user can fix.
            reason.startsWith(MemoryMaintenanceModel.REASON_OUTPUT_CEILING) -> "output_truncated"
            // [maint-visibility-1205] Same table hole: publishFence has a
            // "persisted ..." arm whose text does not start with the mapped
            // "configuration/consent revision changed" prefix.
            reason.startsWith("persisted configuration/consent revision changed") -> "consent_or_route_changed"
            // [maint-visibility-1205] RejectReason values that validate() does
            // not emit today must still have a code: an enum that grows a new
            // value must not silently downgrade to "details withheld".
            reason.startsWith("SOURCE_STALE:") -> "source_changed"
            reason.startsWith("SUPERSEDED:") -> "concurrent_write"
            reason.startsWith("no maintenance model") -> "model_unavailable"
            reason.startsWith("401:") || reason.startsWith("403:") -> "credentials_or_permission"
            reason.startsWith("429:") || reason.startsWith("rate_limit:") -> "provider_rate_limit"
            reason.startsWith("5") -> "provider_server_failure"
            reason.startsWith("private receipt capacity") -> "receipt_capacity"
            reason.startsWith("private receipt") -> "receipt_unreadable"
            reason.startsWith("daily logs unreadable") -> "source_unreadable"
            reason.startsWith("OVER_BUDGET:") -> "output_over_budget"
            reason.startsWith("NOT_JSON:") || reason.startsWith("NO_VALID_RULES:") ||
                reason.startsWith("NO_RULES_FIELD:") -> "invalid_output"
            reason.startsWith("consent") || reason.startsWith("AI maintenance") -> "consent_changed"
            reason.startsWith("configuration/consent revision changed") -> "consent_or_route_changed"
            reason.startsWith("the model configuration changed") ||
                reason.startsWith("the model selection changed") -> "route_changed"
            reason.startsWith("the model this batch used was removed") -> "model_unavailable"
            reason.startsWith("generation moved") -> "concurrent_write"
            // [parked-reason-1204] Legacy park texts written by builds that did
            // not yet carry the whitelist. Without these the very reasons the
            // new display now surfaces would still be masked as withheld.
            reason.startsWith("not sent:") || reason.startsWith("batch prompt is") -> "source_over_budget"
            reason.startsWith("a batch is parked") -> "parked_source_unsendable"
            reason.startsWith("model configuration") || reason.startsWith("route") -> "route_changed"
            else -> "details_withheld"
        }
    }

    val releaseCondition: String get() = when {
        maintenance.storageHealth !in setOf("valid", "missing", "write_failed") -> "restore_storage_then_foreground"
        maintenance.lastError == "local_publish_retry" -> "foreground_local_retry_no_provider"
        maintenance.sources.any { it.disposition == "outcome_unknown" } -> "explicit_review_no_automatic_repurchase"
        maintenance.sources.any { it.disposition == "invalid_output" || it.disposition == "partial" } -> "edit_source_or_local_policy_review"
        enabled == false -> "enable_ai_explicitly"
        primaryAvailable == false -> "select_available_model"
        maintenance.blockedCount?.let { it > 0 } == true -> "repair_cause_or_edit_source"
        else -> "next_foreground_due_opportunity"
    }

    fun toJson(): JSONObject = JSONObject().apply {
        fun nullable(key: String, value: Any?) { put(key, value ?: JSONObject.NULL) }
        nullable("observedAtMs", observedAtMs); put("foreground", foreground)
        put("phase", maintenance.phase); put("status", status); put("storageHealth", maintenance.storageHealth)
        nullable("aiEnabled", enabled); nullable("primaryAvailable", primaryAvailable)
        nullable("pendingCount", maintenance.pendingCount); nullable("partialCount", maintenance.partialCount)
        nullable("blockedCount", maintenance.blockedCount)
        nullable("lastCheckedAtMs", maintenance.lastCheckedAtMs); nullable("lastPublishedAtMs", maintenance.lastPublishAtMs)
        nullable("nextDueAtMs", maintenance.nextDueAtMs); nullable("nextWakeAtMs", nextWakeAtMs)
        nullable("retryAtMs", maintenance.retryAtMs); nullable("budgetResetAtMs", budgetResetAtMs)
        nullable("callsToday", maintenance.callsToday); nullable("callsDay", maintenance.callsDay)
        nullable("effectiveCallsRemaining", effectiveCallsRemaining)
        nullable("primaryEntryId", maintenance.primaryEntryId); nullable("fallbackCount", maintenance.fallbackCount)
        nullable("actualEntryId", maintenance.actualEntryId); nullable("reasonCode", maintenance.lastError)
        put("releaseCondition", releaseCondition); put("usageLedger", maintenance.usageLedger)
        put("sources", JSONArray().apply { maintenance.sources.forEach { s -> put(JSONObject().apply {
            put("name", s.name); put("hash", s.hash); put("disposition", s.disposition)
            put("acceptedCount", s.acceptedCount ?: JSONObject.NULL)
            put("rejectedCount", s.rejectedCount ?: JSONObject.NULL)
            put("reasons", JSONArray(s.reasons))
        }) } })
        nullable("hot", hot?.let { JSONObject().put("count", it.count).put("total", it.total)
            .put("bytes", it.bytes).put("omitted", it.omitted).put("legacyBlocks", it.legacyBlocks)
            .put("provenanceUnknown", it.provenanceUnknown)
            .put("emptyLedgerDates", it.emptyLedgerDates) })
        // Python index freshness is not observable in this process. Never unpickle/build/upload.
        put("semanticIndexHealth", semanticIndexHealth)
    }
}
