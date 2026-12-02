package com.rikkaminis.app.sandbox

/** Every app-side process or host mutation that can change an L2S root set. */
enum class L2sWriterOwner {
    AGENT_PERSISTENT_SHELL,
    TERMINAL_PTY,
    ROOTFS_MAINTENANCE,
    HOST_MUTATION,
    LEGACY_SHELL_EXECUTOR,
}

data class L2sProcessIdentity(
    val owner: L2sWriterOwner,
    val launchToken: String,
    val pid: Int,
    val processStartTimeTicks: Long,
    val bootId: String,
    val rootIdentity: L2sRootIdentity,
) {
    fun isWellFormed(): Boolean =
        launchToken.isNotBlank() && pid > 0 && processStartTimeTicks > 0L &&
            bootId.isNotBlank() && rootIdentity.isWellFormed()
}

/** A signal/STOPPED state is not proof: both supervisor and descendants count. */
data class L2sProcessExitProof(
    val process: L2sProcessIdentity,
    val supervisorObservedExited: Boolean,
    val descendantsComplete: Boolean,
    val evidenceToken: String,
) {
    fun isPositiveFor(expected: L2sProcessIdentity): Boolean =
        process == expected && process.isWellFormed() &&
            supervisorObservedExited && descendantsComplete && evidenceToken.isNotBlank()
}

/**
 * Proof consumed by the pure eligibility model. Production callers must derive
 * this only from the shared admission registry after closing admission and
 * positively draining every registered writer; a caller cannot infer it from
 * UI state, a PID disappearing, or a successful kill request.
 */
data class L2sWriterDrainEvidence(
    val rootIdentity: L2sRootIdentity?,
    val admissionClosed: Boolean,
    val writerInventoryComplete: Boolean,
    val activeLeaseCount: Int,
    val unknownLeaseCount: Int,
    val allReleasedWithPositiveExitProof: Boolean,
) {
    fun isComplete(expectedRoot: L2sRootIdentity): Boolean =
        rootIdentity == expectedRoot && expectedRoot.isWellFormed() &&
            admissionClosed && writerInventoryComplete &&
            activeLeaseCount == 0 && unknownLeaseCount == 0 &&
            allReleasedWithPositiveExitProof
}

enum class L2sAdmissionState { OPEN, CLOSED_FOR_DRAIN, GC_EXCLUSIVE }
enum class L2sLeaseState { RESERVED_BEFORE_SPAWN, RUNNING, UNKNOWN }

data class L2sAdmissionSnapshot(
    val rootIdentity: L2sRootIdentity,
    val state: L2sAdmissionState,
    val writerInventoryComplete: Boolean,
    val startupRecoveryComplete: Boolean,
    val activeLeaseCount: Int,
    val unknownLeaseCount: Int,
    val allReleasedWithPositiveExitProof: Boolean,
) {
    fun toDrainEvidence(): L2sWriterDrainEvidence = L2sWriterDrainEvidence(
        rootIdentity = rootIdentity,
        admissionClosed = state != L2sAdmissionState.OPEN,
        writerInventoryComplete = writerInventoryComplete && startupRecoveryComplete,
        activeLeaseCount = activeLeaseCount,
        unknownLeaseCount = unknownLeaseCount,
        allReleasedWithPositiveExitProof = allReleasedWithPositiveExitProof && startupRecoveryComplete,
    )
}

/**
 * Pure, process-local state machine. It is intentionally not wired to Android
 * launch sites yet; it is not a cross-process barrier or durable crash-recovery
 * registry. A reserved-but-unbound lease blocks GC until spawn failure is
 * affirmatively reported. A running lease is released only by an exact exit
 * proof including descendant completeness.
 */
class L2sWriterAdmission(
    private val admittedRoot: L2sRootIdentity,
    private val startupRecoveryComplete: Boolean,
    /**
     * Must remain false until every process launcher and every host mutation
     * writer is routed through this registry and verified by the launch gate.
     * This is an assertion about architecture, not a runtime autodetection.
     */
    private val writerInventoryComplete: Boolean,
) {
    private data class LeaseRecord(
        val owner: L2sWriterOwner,
        val root: L2sRootIdentity,
        var state: L2sLeaseState,
        var process: L2sProcessIdentity? = null,
    )

    private val lock = Any()
    private val leases = linkedMapOf<String, LeaseRecord>()
    private var state = if (startupRecoveryComplete) {
        L2sAdmissionState.OPEN
    } else {
        L2sAdmissionState.CLOSED_FOR_DRAIN
    }
    private var lastCloseHadCompleteProof = true

    fun tryAcquire(owner: L2sWriterOwner, root: L2sRootIdentity, token: String): Boolean = synchronized(lock) {
        if (state != L2sAdmissionState.OPEN || !root.isWellFormed() || root != admittedRoot || token.isBlank() || token in leases) {
            return@synchronized false
        }
        leases[token] = LeaseRecord(owner, root, L2sLeaseState.RESERVED_BEFORE_SPAWN)
        true
    }

    /** Call only after start() returned a process and its identity was read. */
    fun bindProcess(token: String, process: L2sProcessIdentity): Boolean = synchronized(lock) {
        val lease = leases[token] ?: return@synchronized false
        if (lease.state != L2sLeaseState.RESERVED_BEFORE_SPAWN ||
            lease.owner != process.owner || lease.root != process.rootIdentity ||
            token != process.launchToken || !process.isWellFormed()
        ) {
            lease.state = L2sLeaseState.UNKNOWN
            lastCloseHadCompleteProof = false
            return@synchronized false
        }
        lease.process = process
        lease.state = L2sLeaseState.RUNNING
        true
    }

    /** A failed spawn may release only an as-yet-unbound reservation. */
    fun confirmSpawnFailedBeforeProcess(token: String): Boolean = synchronized(lock) {
        val lease = leases[token] ?: return@synchronized false
        if (lease.state != L2sLeaseState.RESERVED_BEFORE_SPAWN || lease.process != null) {
            lease.state = L2sLeaseState.UNKNOWN
            lastCloseHadCompleteProof = false
            return@synchronized false
        }
        leases.remove(token)
        true
    }

    /** Stop requests, PID absence, or partial /proc walks cannot release a lease. */
    fun confirmExited(token: String, proof: L2sProcessExitProof): Boolean = synchronized(lock) {
        val lease = leases[token] ?: return@synchronized false
        val expected = lease.process
        if (expected == null || !proof.isPositiveFor(expected)) {
            lease.state = L2sLeaseState.UNKNOWN
            lastCloseHadCompleteProof = false
            return@synchronized false
        }
        // An earlier partial or mismatched observation is recoverable only by
        // a later exact proof for the same PID + start time + boot + root.
        leases.remove(token)
        lastCloseHadCompleteProof = leases.values.none { it.state == L2sLeaseState.UNKNOWN }
        true
    }

    /** Linearization point: all subsequent writer admissions are refused. */
    fun closeAdmission(): L2sAdmissionSnapshot = synchronized(lock) {
        if (state == L2sAdmissionState.OPEN) state = L2sAdmissionState.CLOSED_FOR_DRAIN
        snapshotLocked()
    }

    /** Grants GC exclusivity only after the closed gate has no live/unknown lease. */
    fun tryAcquireGc(): Boolean = synchronized(lock) {
        if (!admittedRoot.isWellFormed() || !startupRecoveryComplete || state != L2sAdmissionState.CLOSED_FOR_DRAIN || !writerInventoryComplete || leases.isNotEmpty() || !lastCloseHadCompleteProof) {
            return@synchronized false
        }
        state = L2sAdmissionState.GC_EXCLUSIVE
        true
    }

    /** Reopening is explicit and permitted only while holding the GC-exclusive state. */
    fun finishGcAndReopen(): Boolean = synchronized(lock) {
        if (!startupRecoveryComplete || state != L2sAdmissionState.GC_EXCLUSIVE || leases.isNotEmpty()) return@synchronized false
        state = L2sAdmissionState.OPEN
        lastCloseHadCompleteProof = true
        true
    }

    fun snapshot(): L2sAdmissionSnapshot = synchronized(lock) { snapshotLocked() }

    private fun snapshotLocked(): L2sAdmissionSnapshot {
        val unknown = leases.values.count { it.state == L2sLeaseState.UNKNOWN }
        return L2sAdmissionSnapshot(
            rootIdentity = admittedRoot,
            state = state,
            writerInventoryComplete = writerInventoryComplete,
            startupRecoveryComplete = startupRecoveryComplete,
            activeLeaseCount = leases.size,
            unknownLeaseCount = unknown,
            allReleasedWithPositiveExitProof = lastCloseHadCompleteProof &&
                leases.isEmpty() && unknown == 0,
        )
    }
}
