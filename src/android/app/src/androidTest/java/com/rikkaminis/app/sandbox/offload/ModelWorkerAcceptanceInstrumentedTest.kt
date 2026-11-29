package com.rikkaminis.app.sandbox.offload

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.rikkaminis.app.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Real ActivityManager + :modelservice. Malformed requests cannot reach a provider. Run on a test install. */
@RunWith(AndroidJUnit4::class)
class ModelWorkerAcceptanceInstrumentedTest {
    private val clock = SystemClock::elapsedRealtime
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 240_000L)
    fun consecutiveTurnsUseRealServiceAndDoNotLoseStarts() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking {
                // Measure from the actual terminal write, not from a guessed sleep after startService.
                for ((pause, permitted) in listOf(8L to 0L..50L, 75L to 50L..200L)) {
                    var finishedAt: Long? = null
                    var measured = 0
                    repeat(51) {
                        val run = stagedRun()
                        try {
                            val end = finishedAt
                            if (end != null) delay(pause)
                            val observed = end?.let { clock() - it }
                            val startedAt = clock()
                            assertTrue("Android refused the start", publish(run))
                            if (observed != null && observed in permitted) measured++
                            finishedAt = awaitCompletion(run)
                            android.util.Log.i("ModelAcceptTest", "turn=$it gapMs=$observed submitMs=${startedAt - (end ?: startedAt)} completed=1")
                        } finally {
                            cleanup(run)
                        }
                    }
                    assertEquals("all 50 measured dispatches must be inside $permitted ms", 50, measured)
                }
            }
        }
    }

    @Test(timeout = 45_000L)
    fun duplicateAndExpiredStartsDoNotExecuteAgain() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking {
                val first = stagedRun()
                val late = stagedRun()
                val sentinel = stagedRun()
                try {
                    assertTrue(publish(first))
                    // Duplicate real Binder delivery while the first call can still be in flight.
                    assertNotNull(context.startService(intent(first)))
                    awaitCompletion(first)
                    ModelExecutionHandoff.tryLock(late.parentFile!!)!!.use {
                        ModelExecutionHandoff.publishLease(late, clock() - 1L)
                    }
                    // Bypass the *client* check only in the test to simulate an already queued intent.
                    assertNotNull(context.startService(intent(late)))
                    assertNotNull(context.startService(intent(first)))
                    assertTrue(publish(sentinel))
                    awaitCompletion(sentinel)
                    assertFalse("expired delivery created an owner", File(late, ModelExecutionHandoff.CLAIM).exists())
                    assertEquals(1, startCount(first))
                    assertEquals(1, startCount(sentinel))
                } finally {
                    for (run in listOf(first, late, sentinel)) cleanup(run)
                }
            }
        }
    }

    @Test(timeout = 145_000L)
    fun lostStartsReturnTypedFailureThroughBothClientLoops() {
        ActivityScenario.launch(MainActivity::class.java).use {
            runBlocking {
                val expected = ModelServiceAcceptance.snapshot().timeoutMs
                val normal = DroppedStartContext(context)
                val started = clock()
                val raw = withTimeout(expected + 2_000L) {
                    ModelExecutionDispatcher.dispatch(normal, "{")
                }
                assertNotNull(raw)
                assertEquals(ModelServiceAcceptance.ERROR, JSONObject(raw!!).getString("error"))
                assertTrue(clock() - started >= expected)
                assertTrue("at most an initial start plus one retry", normal.starts in 1..2)

                val streaming = DroppedStartContext(context, leavePartialFrame = true)
                val streamStarted = clock()
                val failure = try {
                    withTimeout(expected + 2_000L) {
                        ChatStreamOffloadHandler.stream(streaming, "{").collect { }
                    }
                    null
                } catch (e: ModelServiceNotAcceptedException) {
                    e
                }
                assertNotNull("a half-written frame must not extend the local deadline", failure)
                assertTrue(clock() - streamStarted >= expected)
                assertTrue("at most an initial start plus one retry", streaming.starts in 1..2)
                assertEquals(1, normal.runPaths.size)
                assertEquals(1, streaming.runPaths.size)
            }
        }
    }

    private fun stagedRun(): File {
        val root = File(context.cacheDir, StreamOwnership.STAGING_ROOT)
        val run = File(root, "run-${UUID.randomUUID()}")
        check(run.mkdirs())
        File(run, ModelExecutionMailbox.FILE_REQUEST).writeText("{")
        return run
    }

    private fun intent(run: File) = Intent(context, ModelExecutionService::class.java)
        .putExtra(ModelExecutionService.EXTRA_REQUEST_DIR, run.absolutePath)

    private suspend fun publish(run: File): Boolean = ModelServiceAcceptance.publish(
        context, run, intent(run), ModelServiceAcceptBudget(5_000L, clock), recovery = false,
    )

    private suspend fun awaitCompletion(run: File): Long = withTimeout(5_000L) {
        val result = File(run, ModelExecutionMailbox.FILE_RESULT)
        while (!result.isFile) delay(4)
        assertEquals("model_use_failed", JSONObject(result.readText()).getString("error"))
        ModelExecutionMailbox.writeClientAck(run)
        while (!ModelExecutionRunDir.terminalPresent(run)) delay(4)
        val observedAt = clock()
        assertEquals("executed exactly once", 1, startCount(run))
        observedAt
    }

    private fun startCount(run: File): Int = ModelExecutionRunLog.file(run).useLines { lines ->
        lines.count { line ->
            runCatching { JSONObject(line).optString("phase") == ModelExecutionRunLog.Phase.REQUEST_THREAD_START }
                .getOrDefault(false)
        }
    }

    private fun cleanup(run: File) {
        if (!ModelExecutionRunDir.terminalPresent(run)) ModelExecutionMailbox.writeCancel(run)
        if (ModelExecutionRunDir.safeToDelete(run, run.name.removePrefix("run-"))) run.deleteRecursively()
    }

    private class DroppedStartContext(base: Context, private val leavePartialFrame: Boolean = false) :
        android.content.ContextWrapper(base) {
        var starts = 0
            private set
        val runPaths = mutableSetOf<String>()

        override fun startService(service: Intent): android.content.ComponentName? {
            starts++
            val path = checkNotNull(service.getStringExtra(ModelExecutionService.EXTRA_REQUEST_DIR))
            if (runPaths.add(path) && leavePartialFrame) {
                File(path, ModelExecutionService.STREAM_FILE).writeText("{\"t\":")
            }
            return service.component // Android submission apparently succeeds, but there is no worker delivery.
        }
    }
}
