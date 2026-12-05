package com.rikkaminis.app.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * [maint-visibility-1205] Every reason the maintenance code can WRITE must map
 * to a reason CODE the screen can translate.
 *
 * Device defect this pins: the retry-after-truncation reason started with
 * "output_ceiling" and no arm of
 * [MemoryMaintenanceCoordinatorSnapshot.reasonCode] matched it. The snapshot
 * therefore exported `details_withheld` and the screen said "details
 * unavailable" for the one failure the user can actually act on. A table that
 * silently degrades to "withheld" is worse than no table: it looks like the app
 * knows the cause and refuses to say it.
 *
 * The test drives the REAL producers (validation, the publish fence, the
 * snapshot export) and asserts on their REAL output strings — not on a copy of
 * the wording, which would stay green after the producer changes.
 */
class MemoryMaintenanceReasonVisibilityTest {
    private fun code(reason: String) = MemoryMaintenanceCoordinatorSnapshot.reasonCode(reason)

    private val claim = MemoryMaintenanceModel.Claim(
        generation = 7,
        sources = listOf("2026-09-01.md"),
        sourceHashes = mapOf("2026-09-01.md" to "h"),
        startedAtMs = 0, leaseUntilMs = 0, attempt = 1,
        modelEntryId = "p", primaryEntryId = "p", fallbackEntryIds = listOf("f"),
        consentRevision = 3, routeRevision = 4,
    )

    private fun state() = MemoryMaintenanceModel.State(
        aiEnabled = true, primaryEntryId = "p", fallbackEntryIds = listOf("f"),
        generation = 7, consentRevision = 3, routeRevision = 4,
    )

    @Test
    fun everyRejectReasonHasAVisibleCode() {
        for (reason in MemoryMaintenanceModel.RejectReason.values()) {
            assertNotEquals(
                "$reason would be exported as details_withheld",
                "details_withheld",
                code("${reason.name}: detail"),
            )
        }
        assertEquals("invalid_output", code("NO_VALID_RULES: 0 of 3 survived"))
    }

    @Test
    fun outputCeilingIsItsOwnVisibleCode() {
        val raw = "${MemoryMaintenanceModel.REASON_OUTPUT_CEILING}: the model stopped at the " +
            "${MemoryMaintenancePolicy.MAX_OUTPUT_TOKENS}-token ceiling before finishing its answer"
        assertEquals("output_truncated", code(raw))
    }

    @Test
    fun everyPublishFenceReasonHasAVisibleCode() {
        val configuration = MemoryMaintenanceModel.Configuration(
            enabled = true, primaryEntryId = "p", fallbackEntryIds = listOf("f"),
            consentRevision = 3, routeRevision = 4,
        )
        val raws = listOfNotNull(
            // live configuration differs (same arm as a route/consent change)
            MemoryMaintenanceModel.publishFence(
                claim, state(),
                liveConfiguration = configuration.copy(consentRevision = 99),
            ),
            // persisted revision differs — the "persisted ..." arm
            MemoryMaintenanceModel.publishFence(claim, state().copy(consentRevision = 99)),
            // consent withdrawn, both from the live source and from the file
            MemoryMaintenanceModel.publishFence(claim, state(), liveConsentEnabled = false),
            MemoryMaintenanceModel.publishFence(claim, state().copy(aiEnabled = false)),
            // generation moved
            MemoryMaintenanceModel.publishFence(claim, state().copy(generation = 8)),
            // model configuration changed (primary same, fallbacks differ)
            MemoryMaintenanceModel.publishFence(
                claim, state().copy(fallbackEntryIds = emptyList()),
            ),
            // model selection changed (claim predates the primary snapshot)
            MemoryMaintenanceModel.publishFence(
                claim.copy(primaryEntryId = ""),
                state().copy(primaryEntryId = "q", fallbackEntryIds = emptyList()),
            ),
            // model removed while the batch ran
            MemoryMaintenanceModel.publishFence(
                claim, state(), availableEntryIds = setOf("z"),
            ),
        )
        assertEquals("every fence arm must be reachable here", 8, raws.size)
        for (raw in raws) {
            assertNotEquals(raw, "details_withheld", code(raw))
        }
    }

    @Test
    fun runnerParkReasonsAreVisible() {
        assertEquals("source_over_budget", code("source exceeds batch cap; no data sent"))
        assertEquals("source_changed", code("source edited after the paid answer; that answer was not published"))
        assertEquals("source_changed", code("source changed while the batch ran: 2026-09-01.md"))
        assertEquals("parked_source_unsendable", code("a batch is parked until its bytes change"))
    }

    /** The export path, not just the table: snapshot -> JSON reasons array. */
    @Test
    fun snapshotExportsTheCeilingReasonInsteadOfWithholdingIt() {
        val raw = MemoryMaintenanceModel.REASON_OUTPUT_CEILING +
            ": the model stopped at the ${MemoryMaintenancePolicy.MAX_OUTPUT_TOKENS}-token ceiling"
        val snapshot = MemoryMaintenanceSnapshot(
            phase = "idle", storageHealth = "valid",
            sources = listOf(
                MemoryMaintenanceSnapshot.Source(
                    "2026-09-01.md", "h", "invalid_output", 0, 0, listOf(raw),
                ),
            ),
            pendingCount = 0, partialCount = 0, blockedCount = 1,
            nextDueAtMs = null, retryAtMs = null, callsToday = 1, callsDay = "2026-09-03",
            callsRemaining = 23, primaryEntryId = "p", fallbackCount = 1,
            actualEntryId = "p", lastError = raw, lastCheckedAtMs = 1L,
            lastPublishAtMs = null, usageLedger = "attempted_or_unknown",
        )
        val captured = MemoryMaintenanceCoordinatorSnapshot.capture(
            snapshot, state(), setOf("p"), null, 1_788_393_600_000L, foreground = false,
        )
        val json = captured.toJson()
        assertEquals("output_truncated", json.getString("reasonCode"))
        val exported = json.getJSONArray("sources").getJSONObject(0)
            .getJSONArray("reasons").getString(0)
        assertEquals("output_truncated", exported)
    }

    /** A parked batch is waiting work, not a failed run. */
    @Test
    fun parkedIsADistinctStatusFromFailed() {
        assertEquals("parked", MemoryMaintenanceModel.STATUS_PARKED)
        assertNotEquals(MemoryMaintenanceModel.STATUS_FAILED, MemoryMaintenanceModel.STATUS_PARKED)
    }

    /**
     * The other bracket: the table must still withhold text it does not
     * recognise. Mapping everything to a code would hide provider details
     * (and any future free-form text) behind a friendly label.
     */
    @Test
    fun unknownReasonIsStillWithheld() {
        assertEquals("details_withheld", code("a reason this table has never seen"))
        assertEquals("details_withheld", code(""))
    }
}
