package com.rikkaminis.app.ui.settings

import com.rikkaminis.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class MemoryMaintenancePresentationTest {
    @Test fun `phase and storage codes have readable localized labels`() {
        for (code in listOf("idle", "calling", "publish_pending", "yielded", "blocked", "valid", "missing", "corrupt", "write_failed")) {
            assertNotEquals(code, R.string.maint_diag_unknown, maintenanceDiagnosticTextRes(code))
        }
    }

    @Test fun `all exported reason codes are mapped or safely withheld`() {
        for (code in listOf("outcome_unknown", "version_ledger_unreadable", "local_publish_retry",
            "source_changed", "source_over_budget", "model_unavailable", "credentials_or_permission",
            "provider_rate_limit", "provider_server_failure", "receipt_capacity", "receipt_unreadable",
            "source_unreadable", "output_over_budget", "invalid_output", "consent_changed",
            "consent_or_route_changed", "route_changed", "concurrent_write", "parked_source_unsendable")) {
            assertNotEquals(code, R.string.maint_diag_unknown, maintenanceDiagnosticTextRes(code))
        }
        assertEquals(R.string.maint_diag_unknown, maintenanceDiagnosticTextRes("details_withheld"))
        assertEquals(R.string.maint_diag_unknown, maintenanceDiagnosticTextRes("untrusted remote content"))
    }

    @Test fun `every current release condition has actionable localized text`() {
        for (code in listOf("restore_storage_then_foreground", "foreground_local_retry_no_provider",
            "explicit_review_no_automatic_repurchase", "edit_source_or_local_policy_review",
            "enable_ai_explicitly", "select_available_model", "repair_cause_or_edit_source",
            "next_foreground_due_opportunity")) {
            assertNotEquals(code, R.string.maint_diag_unknown, maintenanceReleaseTextRes(code))
        }
        assertEquals(R.string.maint_diag_unknown, maintenanceReleaseTextRes("unknown-future-code"))
    }
}
