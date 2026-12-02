package com.rikkaminis.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class L2sGcModelTest {
    private val root = L2sRootIdentity("root-A", 4L, "dev1:ino9", 7L)
    private val carrier = L2sCarrierIdentity("root-A", 4L, "dev1:ino9", "abc_2", "dev1:ino42")
    private val drained = L2sWriterDrainEvidence(root, true, true, 0, 0, true)

    private fun evidence(
        index: L2sReferenceIndex = L2sReferenceIndex(root, true),
        rootAfter: L2sRootIdentity? = root,
        candidate: L2sCarrierIdentity = carrier,
        carrierAfter: L2sCarrierIdentity? = carrier,
        regular: Boolean = true,
        externalComplete: Boolean = true,
        drain: L2sWriterDrainEvidence = drained,
    ) = L2sGcEvidence(root, index, rootAfter, candidate, carrierAfter, regular, externalComplete, drain)

    @Test fun unknown_root_keeps_carrier() {
        assertEquals(
            L2sGcDecision.KEEP_INDEX_INCOMPLETE,
            decideL2sGcEligibility(evidence(index = L2sReferenceIndex(root, false))),
        )
    }

    @Test fun incomplete_walk_never_means_empty_index() {
        assertEquals(
            L2sGcDecision.KEEP_INDEX_INCOMPLETE,
            decideL2sGcEligibility(evidence(index = L2sReferenceIndex(root, true, failureReasons = setOf("EACCES")))),
        )
    }

    @Test fun complete_evidence_yields_only_a_shadow_candidate() {
        assertEquals(L2sGcDecision.ELIGIBLE_SHADOW_ONLY, decideL2sGcEligibility(evidence()))
    }

    @Test fun counted_name_without_complete_reference_index_keeps_carrier() {
        assertEquals(
            L2sGcDecision.KEEP_INDEX_INCOMPLETE,
            decideL2sGcEligibility(evidence(index = L2sReferenceIndex(root, complete = false))),
        )
    }

    @Test fun exact_carrier_identity_mismatch_keeps() {
        val replacement = carrier.copy(fileKey = "dev1:ino99")
        assertEquals(L2sGcDecision.KEEP_CARRIER_CHANGED, decideL2sGcEligibility(evidence(carrierAfter = replacement)))
    }

    @Test fun generation_mismatch_keeps() {
        assertEquals(
            L2sGcDecision.KEEP_INVALID_IDENTITY,
            decideL2sGcEligibility(evidence(candidate = carrier.copy(installGeneration = 5L))),
        )
    }

    @Test fun root_change_during_walk_keeps() {
        assertEquals(
            L2sGcDecision.KEEP_ROOT_CHANGED,
            decideL2sGcEligibility(evidence(rootAfter = root.copy(mountSetGeneration = 8L))),
        )
    }

    @Test fun unresolved_historical_mount_keeps() {
        assertEquals(L2sGcDecision.KEEP_EXTERNAL_ROOTS_UNKNOWN, decideL2sGcEligibility(evidence(externalComplete = false)))
    }

    @Test fun active_writer_keeps() {
        assertEquals(
            L2sGcDecision.KEEP_WRITERS_NOT_DRAINED,
            decideL2sGcEligibility(evidence(drain = drained.copy(activeLeaseCount = 1))),
        )
    }

    @Test fun unknown_writer_keeps() {
        assertEquals(
            L2sGcDecision.KEEP_WRITERS_NOT_DRAINED,
            decideL2sGcEligibility(evidence(drain = drained.copy(unknownLeaseCount = 1))),
        )
    }

    @Test fun a_real_alias_in_any_index_root_keeps() {
        assertEquals(
            L2sGcDecision.KEEP_REFERENCED,
            decideL2sGcEligibility(evidence(index = L2sReferenceIndex(root, true, setOf(carrier)))),
        )
    }

    @Test fun missing_post_walk_identity_keeps() {
        assertEquals(L2sGcDecision.KEEP_ROOT_CHANGED, decideL2sGcEligibility(evidence(rootAfter = null)))
    }

    @Test fun symlink_or_non_regular_carrier_keeps() {
        assertEquals(L2sGcDecision.KEEP_NOT_REGULAR_FILE, decideL2sGcEligibility(evidence(regular = false)))
    }

    @Test fun an_unbound_carrier_name_is_not_eligible() {
        assertEquals(
            L2sGcDecision.KEEP_INVALID_IDENTITY,
            decideL2sGcEligibility(evidence(candidate = carrier.copy(fileKey = ""))),
        )
    }

    @Test fun eligible_means_shadow_only_and_never_delete() {
        val decision = decideL2sGcEligibility(evidence())
        assertEquals(L2sGcDecision.ELIGIBLE_SHADOW_ONLY, decision)
        assertTrue(decision.name.endsWith("SHADOW_ONLY"))
    }
}
