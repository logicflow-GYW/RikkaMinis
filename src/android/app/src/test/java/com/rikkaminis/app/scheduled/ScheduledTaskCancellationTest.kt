package com.rikkaminis.app.scheduled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** User stop is a settled daily run, with neither success credit nor a new failure. */
class ScheduledTaskCancellationTest {

    private val run = ScheduledRunRef("t-1", "s-run")

    private fun runningFile() = ScheduledTasksFile(
        globalEnabled = true,
        running = ScheduledRunMarker("t-1", "s-run", 1_000L),
        tasks = listOf(
            ScheduledTask(
                id = "t-1",
                title = "Daily task",
                prompt = "Do the task",
                windowStart = "07:00",
                windowEnd = "23:00",
                enabled = true,
                lastRunDate = "2026-12-28",
                lastResult = ScheduledTask.RESULT_ERROR,
                failStreak = 2,
            ),
        ),
    )

    @Test
    fun `success after two failures resets the streak and closes the daily gate`() {
        val settled = ScheduledTaskTransitions.completeRun(runningFile(), run, ScheduledTask.RESULT_OK, "2026-12-30")
        val task = settled.task!!

        assertEquals("ok", task.lastResult)
        assertEquals("2026-12-30", task.lastRunDate)
        assertEquals(0, task.failStreak)
        assertTrue(task.enabled)
        assertFalse(task.suspendedByFuse)
        assertFalse(settled.fuseTripped)
    }

    @Test
    fun `user cancel after two failures preserves the streak without tripping the fuse`() {
        val settled = ScheduledTaskTransitions.completeRun(runningFile(), run, ScheduledTask.RESULT_CANCELLED, "2026-12-30")
        val task = settled.task!!

        assertEquals("cancelled", task.lastResult)
        assertEquals("2026-12-30", task.lastRunDate)
        assertEquals(2, task.failStreak)
        assertTrue(task.enabled)
        assertFalse(task.suspendedByFuse)
        assertFalse(settled.fuseTripped)
        assertNull(settled.file.running)
    }

    @Test
    fun `service error after two failures still trips the fuse without advancing the daily gate`() {
        val settled = ScheduledTaskTransitions.completeRun(runningFile(), run, ScheduledTask.RESULT_ERROR, "2026-12-30")
        val task = settled.task!!

        assertEquals("error", task.lastResult)
        assertEquals("2026-12-28", task.lastRunDate)
        assertEquals(3, task.failStreak)
        assertFalse(task.enabled)
        assertTrue(task.suspendedByFuse)
        assertTrue(settled.fuseTripped)
    }

    @Test
    fun `cancelled task is not automatically dispatched again that day but is due tomorrow`() {
        val settled = ScheduledTaskTransitions.completeRun(runningFile(), run, ScheduledTask.RESULT_CANCELLED, "2026-12-30")

        assertEquals(
            ScheduledTaskPolicy.PassVerdict.Skip("t-1", ScheduledTaskPolicy.SkipReason.ALREADY_RAN),
            ScheduledTaskPolicy.evaluate("2026-12-30", 8 * 60, settled.file.tasks, null).single(),
        )
        assertEquals(
            ScheduledTaskPolicy.PassVerdict.Fire("t-1"),
            ScheduledTaskPolicy.evaluate("2026-12-31", 8 * 60, settled.file.tasks, null).single(),
        )
    }

    @Test
    fun `cancel state and same-day suppression survive saving and reloading the task file`() {
        val settled = ScheduledTaskTransitions.completeRun(runningFile(), run, ScheduledTask.RESULT_CANCELLED, "2026-12-30")
        val reloaded = ScheduledTasksCodec.parse(ScheduledTasksCodec.encode(settled.file))

        assertEquals(settled.file, reloaded)
        assertEquals("cancelled", reloaded.tasks.single().lastResult)
        assertEquals(2, reloaded.tasks.single().failStreak)
        assertNull(reloaded.running)
        assertEquals(
            ScheduledTaskPolicy.PassVerdict.Skip("t-1", ScheduledTaskPolicy.SkipReason.ALREADY_RAN),
            ScheduledTaskPolicy.evaluate("2026-12-30", 8 * 60, reloaded.tasks, null).single(),
        )
    }

    @Test
    fun `repeated cancellation settlement does not change state again`() {
        val settled = ScheduledTaskTransitions.completeRun(runningFile(), run, ScheduledTask.RESULT_CANCELLED, "2026-12-30")
        val duplicate = ScheduledTaskTransitions.completeRun(settled.file, run, ScheduledTask.RESULT_CANCELLED, "2026-12-31")

        assertSame(settled.file, duplicate.file)
        assertNull(duplicate.task)
        assertFalse(duplicate.fuseTripped)
    }

    @Test
    fun `late cancellation cannot settle a newer run of the same task`() {
        val newerFile = runningFile().copy(running = ScheduledRunMarker("t-1", "s-new", 2_000L))
        val settled = ScheduledTaskTransitions.completeRun(newerFile, run, ScheduledTask.RESULT_CANCELLED, "2026-12-30")

        assertSame(newerFile, settled.file)
        assertEquals("s-new", settled.file.running?.sessionId)
        assertEquals("2026-12-28", settled.file.tasks.single().lastRunDate)
        assertEquals("error", settled.file.tasks.single().lastResult)
        assertEquals(2, settled.file.tasks.single().failStreak)
        assertNull(settled.task)
    }

    @Test
    fun `cancel preserves an already suspended task without reporting a new fuse trip`() {
        val file = runningFile().let { f ->
            f.copy(tasks = listOf(f.tasks.single().copy(enabled = false, failStreak = 3, suspendedByFuse = true)))
        }
        val settled = ScheduledTaskTransitions.completeRun(file, run, ScheduledTask.RESULT_CANCELLED, "2026-12-30")

        assertEquals(3, settled.task?.failStreak)
        assertEquals(false, settled.task?.enabled)
        assertEquals(true, settled.task?.suspendedByFuse)
        assertFalse(settled.fuseTripped)
    }

    @Test
    fun `cross-midnight cancel credits only its scheduled day and leaves the next day eligible`() {
        val gateDate = ScheduledRunDating.gateDateOnSettle(
            scheduledDate = "2026-12-30",
            settleDate = "2026-12-31",
            outcome = ScheduledTask.RESULT_CANCELLED,
        )
        val settled = ScheduledTaskTransitions.completeRun(runningFile(), run, ScheduledTask.RESULT_CANCELLED, gateDate)

        assertEquals("2026-12-30", settled.task?.lastRunDate)
        assertEquals(2, settled.task?.failStreak)
        assertEquals(
            ScheduledTaskPolicy.PassVerdict.Fire("t-1"),
            ScheduledTaskPolicy.evaluate("2026-12-31", 8 * 60, settled.file.tasks, null).single(),
        )
    }
}
