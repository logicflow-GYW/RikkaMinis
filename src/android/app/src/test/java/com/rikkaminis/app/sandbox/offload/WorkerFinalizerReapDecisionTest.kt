package com.rikkaminis.app.sandbox.offload

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the service decision point, not just the pure lifecycle predicate.
 * The companion JVM probe compiles the service's verbatim finalizer/reap/drain
 * methods and exercises both completion orders with selfReap as a counted leaf.
 * Source lookup fails closed in both module and repository working directories.
 */
class WorkerFinalizerReapDecisionTest {
    private fun source(): String {
        val relative = "src/android/app/src/main/java/com/rikkaminis/app/sandbox/offload/ModelExecutionService.kt"
        var directory: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (directory != null) {
            val file = File(directory, relative)
            if (file.isFile) return file.readText()
            directory = directory.parentFile
        }
        error("Cannot locate ModelExecutionService source")
    }

    private fun body(name: String, next: String): String {
        val text = source()
        val start = text.indexOf("private fun $name(")
        assertTrue("Missing service method $name", start >= 0)
        val end = text.indexOf(next, start + 1)
        assertTrue("Missing end of service method $name", end > start)
        // These methods have no nested block comments or comment-like strings.
        return text.substring(start, end)
            .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
            .replace(Regex("//[^\\n]*"), "")
    }

    @Test fun completion_samples_current_generation_for_both_reap_paths() {
        val finish = body("finishRequestLocked", "private fun maybeSelfReapLocked(")
        val sample = Regex("val\\s+(\\w+)\\s*=\\s*requestGeneration\\.get\\(\\)")
            .findAll(finish).toList()
        assertEquals("One current locked completion generation sample", 1, sample.size)
        val name = sample.single().groupValues[1]
        val calls = Regex("maybeSelfReapLocked\\(dir,\\s*next,\\s*quiescence,\\s*runId,\\s*(\\w+)\\)")
            .findAll(finish).toList()
        assertEquals("Missing-directory and normal-terminal branches", 2, calls.size)
        calls.forEach { assertEquals("Never pass the run's historical admission generation", name, it.groupValues[1]) }
        assertTrue(finish.indexOf(sample.single().value) < calls.first().range.first)
    }

    @Test fun admission_and_completion_keep_the_same_lifecycle_lock() {
        val text = source()
        assertTrue(Regex("synchronized\\(lifecycleLock\\)\\s*\\{\\s*activeRequests\\.incrementAndGet\\(\\)[\\s\\S]*?requestGeneration\\.incrementAndGet\\(\\)").containsMatchIn(text))
        assertTrue(Regex("synchronized\\(lifecycleLock\\)\\s*\\{\\s*lifecycleState\\s*=\\s*finishRequestLocked\\(dir,\\s*generation\\)\\s*\\}").containsMatchIn(text))
    }

    @Test fun finalizer_keeps_per_run_terminal_and_counter_order() {
        val finish = body("finishRequestLocked", "private fun maybeSelfReapLocked(")
        val decrement = finish.indexOf("activeRequests.decrementAndGet()")
        val missing = finish.indexOf("val dirMissing = !dir.isDirectory")
        val state = finish.indexOf("ModelExecutionMailbox.writeState(")
        val terminal = finish.indexOf("ModelExecutionRunDir.writeTerminal(dir)")
        val reap = finish.lastIndexOf("maybeSelfReapLocked(")
        assertTrue(decrement >= 0 && decrement < missing)
        assertTrue(state > missing && terminal > state && reap > terminal)
    }

    @Test fun reap_still_checks_snapshot_current_work_and_terminal() {
        val reap = body("maybeSelfReapLocked", "private fun generationMatches(")
        assertTrue(reap.contains("capturedGeneration != requestGeneration.get()"))
        assertTrue(reap.contains("ModelExecutionLifecycle.shouldKill(state, quiescence)"))
        assertTrue(reap.contains("activeRequests.get() == 0"))
        assertTrue(reap.contains("queuedRequests.get() == 0"))
        assertTrue(reap.contains("pendingAckTokens.isEmpty()"))
        assertTrue(reap.contains("!generationStale"))
        val terminal = reap.indexOf("if (!ModelExecutionRunDir.terminalPresent(dir))")
        val abort = reap.indexOf("return", terminal)
        val schedule = reap.indexOf("scheduleDeferredReap()")
        assertTrue(terminal >= 0 && abort > terminal && schedule > abort)
    }

    @Test fun deferred_reap_rechecks_counts_and_generation_under_the_lifecycle_lock() {
        val timer = body("scheduleDeferredReap", "private val POISON_REAP_WAIT_MS")
        val locked = timer.indexOf("synchronized(lifecycleLock)", timer.indexOf("return@Thread"))
        val gen = timer.indexOf("expected == requestGeneration.get()", locked)
        val idle = timer.indexOf("activeRequests.get() == 0", gen)
        val queue = timer.indexOf("queuedRequests.get() == 0", idle)
        val ack = timer.indexOf("pendingAckTokens.isEmpty()", queue)
        val reap = timer.indexOf("selfReap()", ack)
        assertTrue(locked >= 0 && gen > locked && idle > gen && queue > idle && ack > queue && reap > ack)
    }

    @Test fun final_reap_requires_a_real_process_and_cache_before_staging() {
        val reap = body("selfReap", "private fun scheduleDeferredReap(")
        val pid = reap.indexOf("val pid = android.os.Process.myPid()")
        val guard = reap.indexOf("if (pid <= 0) return")
        val cache = reap.indexOf("val cache = cacheDir ?: return")
        val root = reap.indexOf("File(cache, StreamOwnership.STAGING_ROOT)")
        assertTrue(pid >= 0 && guard > pid && cache > guard && root > cache)
        assertTrue(reap.contains("android.os.Process.killProcess(pid)"))
    }

    @Test fun final_reap_does_not_unlock_between_a_clear_scan_and_exit() {
        val reap = body("selfReap", "private fun scheduleDeferredReap(")
        val lock = reap.indexOf("ModelExecutionHandoff.tryLock(root)")
        val scan = reap.indexOf("ModelExecutionHandoff.hasUnacceptedRun(root")
        val commit = reap.indexOf("android.os.Process.killProcess(")
        val exit = reap.indexOf("kotlin.system.exitProcess(0)")
        assertTrue(lock >= 0 && scan > lock && commit > scan && exit > commit)
        assertEquals(1, Regex("killProcess\\(").findAll(reap).count())
        assertTrue(reap.substring(reap.lastIndexOf("return", commit), exit).count { it == '}' } > 0)
        assertTrue("no explicit release on committed exit", !reap.substring(commit, exit).contains("lease.close()"))
    }

    @Test fun delayed_drain_keeps_its_scheduled_generation_veto() {
        val drain = body("scheduleControlledDrain", "private class ModelExecutionCancelledException")
        val sample = drain.indexOf("val genAtSchedule = requestGeneration.get()")
        val lock = drain.indexOf("synchronized(lifecycleLock)")
        val release = drain.indexOf("runId?.let { releaseAckToken(it) }", lock)
        val veto = drain.indexOf("if (requestGeneration.get() != genAtSchedule)", lock)
        val abort = drain.indexOf("return@synchronized", veto)
        val kill = drain.indexOf("selfReap()")
        assertTrue(sample >= 0 && lock > sample && release > lock)
        assertTrue(veto > release && abort > veto && kill > abort)
    }
}
