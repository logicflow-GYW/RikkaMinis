package com.rikkaminis.app.ui.settings

import com.rikkaminis.app.R

/** Presentation only: whitelist codes stay codes in snapshots/IPC, never change runner policy. */
fun maintenanceDiagnosticTextRes(code: String?): Int = when (code) {
    "idle" -> R.string.maint_diag_idle
    "calling" -> R.string.maint_diag_calling
    "publish_pending", "local_publish_retry" -> R.string.maint_diag_publish_pending
    "yielded" -> R.string.maint_diag_yielded
    "blocked", "parked_source_unsendable" -> R.string.maint_diag_blocked
    "valid" -> R.string.maint_diag_valid
    "missing" -> R.string.maint_diag_missing
    "corrupt", "version_ledger_unreadable" -> R.string.maint_diag_storage
    "write_failed" -> R.string.maint_diag_write_failed
    "outcome_unknown" -> R.string.maint_diag_outcome
    "source_changed" -> R.string.maint_diag_source_changed
    "source_over_budget", "output_over_budget" -> R.string.maint_diag_size
    "output_truncated" -> R.string.maint_diag_output_truncated
    "model_unavailable" -> R.string.model_group_model_unavailable
    "credentials_or_permission" -> R.string.maint_diag_credentials
    "provider_rate_limit" -> R.string.maint_diag_rate_limit
    "provider_server_failure" -> R.string.maint_diag_server
    "receipt_capacity", "receipt_unreadable" -> R.string.maint_diag_receipt
    "source_unreadable" -> R.string.maint_diag_source_unreadable
    "invalid_output" -> R.string.maint_diag_invalid_output
    "consent_changed", "consent_or_route_changed", "route_changed" -> R.string.maint_diag_config_changed
    "concurrent_write" -> R.string.maint_diag_concurrent
    else -> R.string.maint_diag_unknown
}

fun maintenanceReleaseTextRes(code: String): Int = when (code) {
    "restore_storage_then_foreground" -> R.string.maint_release_storage
    "foreground_local_retry_no_provider" -> R.string.maint_release_local
    "explicit_review_no_automatic_repurchase" -> R.string.maint_release_review
    "edit_source_or_local_policy_review" -> R.string.maint_release_edit
    "enable_ai_explicitly" -> R.string.maint_release_enable
    "select_available_model" -> R.string.maint_release_select
    "repair_cause_or_edit_source" -> R.string.maint_release_repair
    "next_foreground_due_opportunity" -> R.string.maint_release_foreground
    else -> R.string.maint_diag_unknown
}
