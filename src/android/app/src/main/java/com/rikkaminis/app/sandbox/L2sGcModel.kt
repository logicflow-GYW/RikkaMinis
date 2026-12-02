package com.rikkaminis.app.sandbox

/** Stable identity of the complete L2S reference-root topology for one snapshot. */
data class L2sRootIdentity(
    val rootfsId: String,
    val installGeneration: Long,
    val backingDirectoryKey: String,
    val mountSetGeneration: Long,
) {
    fun isWellFormed(): Boolean =
        rootfsId.isNotBlank() && installGeneration >= 0L &&
            backingDirectoryKey.isNotBlank() && mountSetGeneration >= 0L
}

/** Exact backing leaf identity. A name/count alone is deliberately insufficient. */
data class L2sCarrierIdentity(
    val rootfsId: String,
    val installGeneration: Long,
    val backingDirectoryKey: String,
    val leafName: String,
    val fileKey: String,
) {
    fun isWellFormed(): Boolean =
        rootfsId.isNotBlank() && installGeneration >= 0L &&
            backingDirectoryKey.isNotBlank() && leafName.isNotBlank() && fileKey.isNotBlank()
}

/** A read-only reference index; incomplete walks never mean an empty index. */
data class L2sReferenceIndex(
    val rootIdentity: L2sRootIdentity,
    val complete: Boolean,
    val referencedCarriers: Set<L2sCarrierIdentity> = emptySet(),
    val failureReasons: Set<String> = emptySet(),
)

/**
 * Evidence only. This model can authorize a shadow candidate, never deletion.
 * UNKNOWN, a moving root, an unproved writer drain, or an identity change keeps
 * the carrier. External-root completeness is explicit because a lost historical
 * mount cannot be reconstructed from today's mount list.
 */
data class L2sGcEvidence(
    val expectedRoot: L2sRootIdentity,
    val index: L2sReferenceIndex,
    val rootIdentityAfterWalk: L2sRootIdentity?,
    val candidate: L2sCarrierIdentity,
    val carrierIdentityAfterRecheck: L2sCarrierIdentity?,
    val carrierIsRegularFileNoFollow: Boolean,
    val externalRootsComplete: Boolean,
    val writerDrain: L2sWriterDrainEvidence,
)

enum class L2sGcDecision {
    KEEP_INVALID_IDENTITY,
    KEEP_ROOT_CHANGED,
    KEEP_INDEX_INCOMPLETE,
    KEEP_EXTERNAL_ROOTS_UNKNOWN,
    KEEP_WRITERS_NOT_DRAINED,
    KEEP_NOT_REGULAR_FILE,
    KEEP_CARRIER_CHANGED,
    KEEP_REFERENCED,
    ELIGIBLE_SHADOW_ONLY,
}

/** Pure fail-closed qualification; no filesystem operation or deletion occurs. */
fun decideL2sGcEligibility(evidence: L2sGcEvidence): L2sGcDecision {
    val root = evidence.expectedRoot
    val candidate = evidence.candidate
    if (!root.isWellFormed() || !candidate.isWellFormed() ||
        candidate.rootfsId != root.rootfsId ||
        candidate.installGeneration != root.installGeneration ||
        candidate.backingDirectoryKey != root.backingDirectoryKey
    ) return L2sGcDecision.KEEP_INVALID_IDENTITY

    if (evidence.index.rootIdentity != root || evidence.rootIdentityAfterWalk != root) {
        return L2sGcDecision.KEEP_ROOT_CHANGED
    }
    if (!evidence.index.complete || evidence.index.failureReasons.isNotEmpty()) {
        return L2sGcDecision.KEEP_INDEX_INCOMPLETE
    }
    if (!evidence.externalRootsComplete) return L2sGcDecision.KEEP_EXTERNAL_ROOTS_UNKNOWN
    if (!evidence.writerDrain.isComplete(root)) return L2sGcDecision.KEEP_WRITERS_NOT_DRAINED
    if (!evidence.carrierIsRegularFileNoFollow) return L2sGcDecision.KEEP_NOT_REGULAR_FILE
    if (evidence.carrierIdentityAfterRecheck != candidate) return L2sGcDecision.KEEP_CARRIER_CHANGED
    if (candidate in evidence.index.referencedCarriers) return L2sGcDecision.KEEP_REFERENCED
    return L2sGcDecision.ELIGIBLE_SHADOW_ONLY
}
