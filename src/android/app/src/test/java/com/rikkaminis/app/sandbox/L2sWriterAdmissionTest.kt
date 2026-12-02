package com.rikkaminis.app.sandbox

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class L2sWriterAdmissionTest {
    private val root = L2sRootIdentity("r1", 3L, "backing:17", 2L)

    private fun process(token: String = "launch-1") = L2sProcessIdentity(
        L2sWriterOwner.AGENT_PERSISTENT_SHELL,
        token,
        712,
        9001L,
        "boot-uuid",
        root,
    )

    private fun proof(p: L2sProcessIdentity = process(), descendantsComplete: Boolean = true) =
        L2sProcessExitProof(p, supervisorObservedExited = true, descendantsComplete, evidenceToken = "waitpid+tree")

    @Test fun new_writer_is_rejected_after_close_admission() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        assertTrue(admission.closeAdmission().state == L2sAdmissionState.CLOSED_FOR_DRAIN)
        assertFalse(admission.tryAcquire(L2sWriterOwner.AGENT_PERSISTENT_SHELL, root, "new"))
        assertTrue(admission.tryAcquire(L2sWriterOwner.AGENT_PERSISTENT_SHELL, root, "old") == false)
    }

    @Test fun close_admission_linearizes_before_concurrent_acquire() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val accepted = AtomicInteger(0)
        val activeAtClose = AtomicInteger(-1)
        val closed = AtomicInteger(0)
        val t1 = Thread {
            ready.countDown(); start.await()
            if (admission.tryAcquire(L2sWriterOwner.TERMINAL_PTY, root, "racer")) accepted.incrementAndGet()
        }
        val t2 = Thread {
            ready.countDown(); start.await()
            val snapshot = admission.closeAdmission()
            activeAtClose.set(snapshot.activeLeaseCount)
            closed.incrementAndGet()
        }
        t1.start(); t2.start(); ready.await(); start.countDown(); t1.join(); t2.join()
        assertEquals(1, closed.get())
        assertTrue(accepted.get() == 0 || accepted.get() == 1)
        admission.closeAdmission()
        assertEquals(accepted.get(), activeAtClose.get())
        assertEquals(accepted.get(), admission.snapshot().activeLeaseCount)
        assertFalse(admission.tryAcquire(L2sWriterOwner.TERMINAL_PTY, root, "after-close"))
        if (accepted.get() == 1) assertFalse(admission.tryAcquireGc())
    }

    @Test fun reserved_writer_blocks_gc_until_spawn_failure_is_confirmed() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        assertTrue(admission.tryAcquire(L2sWriterOwner.ROOTFS_MAINTENANCE, root, "reserved"))
        admission.closeAdmission()
        assertFalse(admission.tryAcquireGc())
        assertTrue(admission.confirmSpawnFailedBeforeProcess("reserved"))
        assertTrue(admission.tryAcquireGc())
    }

    @Test fun running_writer_blocks_gc_until_positive_exit_proof() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        val p = process()
        assertTrue(admission.tryAcquire(p.owner, root, p.launchToken))
        assertTrue(admission.bindProcess(p.launchToken, p))
        admission.closeAdmission()
        assertFalse(admission.tryAcquireGc())
        assertTrue(admission.confirmExited(p.launchToken, proof(p)))
        assertTrue(admission.tryAcquireGc())
    }

    @Test fun stop_request_or_incomplete_descendant_walk_does_not_release() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        val p = process()
        admission.tryAcquire(p.owner, root, p.launchToken)
        admission.bindProcess(p.launchToken, p)
        admission.closeAdmission()
        assertFalse(admission.confirmExited(p.launchToken, proof(p, descendantsComplete = false)))
        assertEquals(1, admission.snapshot().unknownLeaseCount)
        assertFalse(admission.tryAcquireGc())
        assertTrue(admission.confirmExited(p.launchToken, proof(p)))
        assertTrue(admission.tryAcquireGc())
    }

    @Test fun pid_starttime_or_boot_mismatch_is_unknown_until_exact_proof() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        val p = process()
        admission.tryAcquire(p.owner, root, p.launchToken)
        admission.bindProcess(p.launchToken, p)
        admission.closeAdmission()
        assertFalse(admission.confirmExited(p.launchToken, proof(p.copy(processStartTimeTicks = 9002L))))
        assertFalse(admission.tryAcquireGc())
        assertTrue(admission.confirmExited(p.launchToken, proof(p)))
        assertTrue(admission.tryAcquireGc())
    }

    @Test fun mismatched_process_identity_at_bind_keeps_unknown_lease() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        admission.tryAcquire(L2sWriterOwner.AGENT_PERSISTENT_SHELL, root, "expected")
        assertFalse(admission.bindProcess("expected", process("different")))
        admission.closeAdmission()
        assertEquals(1, admission.snapshot().unknownLeaseCount)
        assertFalse(admission.tryAcquireGc())
    }

    @Test fun duplicate_reservation_is_refused() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        assertTrue(admission.tryAcquire(L2sWriterOwner.HOST_MUTATION, root, "same"))
        assertFalse(admission.tryAcquire(L2sWriterOwner.HOST_MUTATION, root, "same"))
        assertEquals(1, admission.snapshot().activeLeaseCount)
    }

    @Test fun root_generation_must_be_present() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        assertFalse(admission.tryAcquire(L2sWriterOwner.HOST_MUTATION, root.copy(rootfsId = ""), "bad"))
        assertEquals(0, admission.snapshot().activeLeaseCount)
    }

    @Test fun writer_inventory_incomplete_never_proves_drain() {
        val e = L2sWriterDrainEvidence(root, true, false, 0, 0, true)
        assertFalse(e.isComplete(root))
    }

    @Test fun admission_does_not_grant_gc_when_writer_inventory_is_incomplete() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = false)
        admission.closeAdmission()
        assertFalse(admission.tryAcquireGc())
    }

    @Test fun startup_with_unresolved_prior_processes_stays_closed() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = false, writerInventoryComplete = true)
        assertEquals(L2sAdmissionState.CLOSED_FOR_DRAIN, admission.snapshot().state)
        assertFalse(admission.tryAcquire(L2sWriterOwner.HOST_MUTATION, root, "rebooted"))
        assertFalse(admission.tryAcquireGc())
        assertFalse(admission.snapshot().toDrainEvidence().isComplete(root))
    }

    @Test fun drain_evidence_is_bound_to_the_same_root_generation() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        admission.closeAdmission()
        assertFalse(admission.snapshot().copy(rootIdentity = root.copy(installGeneration = 4L)).toDrainEvidence().isComplete(root))
    }

    @Test fun invalid_admitted_root_never_grants_gc_exclusive_state() {
        val invalid = root.copy(backingDirectoryKey = "")
        val admission = L2sWriterAdmission(admittedRoot = invalid, startupRecoveryComplete = true, writerInventoryComplete = true)
        admission.closeAdmission()
        assertFalse(admission.tryAcquireGc())
    }

    @Test fun release_requires_gc_exclusive_state() {
        val admission = L2sWriterAdmission(admittedRoot = root, startupRecoveryComplete = true, writerInventoryComplete = true)
        assertFalse(admission.finishGcAndReopen())
        admission.closeAdmission()
        assertTrue(admission.tryAcquireGc())
        assertTrue(admission.finishGcAndReopen())
        assertEquals(L2sAdmissionState.OPEN, admission.snapshot().state)
    }
}
