package com.rikkaminis.app.sandbox.offload

import com.rikkaminis.app.sandbox.NativeOffloadRequest
import com.rikkaminis.app.sandbox.NativeOffloadResult
import com.rikkaminis.app.speech.TextToSpeechManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private const val FIRST_SPEAK_THREAD = "speak-offload-first"
private const val NEXT_SPEAK_THREAD = "speak-offload-next"

/**
 * A first `speak` waits up to 2s for the asynchronous TTS init. A `stop` /
 * `--stop` arriving during that wait used to return "stopped" while the older
 * speak request later completed init and still enqueued its utterance.
 *
 * The fake manager below lets the test hold init open deterministically, so
 * these cases exercise the handler's real ordering rather than a sleep race.
 */
class SpeakOffloadStopRaceTest {

    private fun SpeakOffloadHandler.runCommand(vararg args: String): NativeOffloadResult =
        handle(NativeOffloadRequest(1, listOf("android-speak", *args), emptyMap(), "/"))

    private class ControlledManager : TextToSpeechManager() {
        val firstWaitStarted = CountDownLatch(1)
        val nextWaitStarted = CountDownLatch(1)
        val speakCalls = AtomicInteger(0)
        val stopCalls = AtomicInteger(0)
        @Volatile var lastSpokenText: String? = null
        @Volatile private var initialized = false

        override var isInitialized: Boolean
            get() {
                when (Thread.currentThread().name) {
                    FIRST_SPEAK_THREAD -> firstWaitStarted.countDown()
                    NEXT_SPEAK_THREAD -> nextWaitStarted.countDown()
                }
                return initialized
            }
            protected set(value) {
                initialized = value
            }

        fun finishInit() {
            isInitialized = true
        }

        override fun speak(text: String, explicitLanguage: String?): Boolean {
            lastSpokenText = text
            speakCalls.incrementAndGet()
            return true
        }

        override fun stop() {
            stopCalls.incrementAndGet()
        }
    }

    @Test
    fun `stop during cold init wait cancels earlier speak without blocking stop or later speak`() {
        for (stopCommand in listOf("stop", "--stop")) {
            val manager = ControlledManager()
            var created = 0
            val handler = SpeakOffloadHandler {
                created++
                manager
            }

            val firstResult = AtomicReference<NativeOffloadResult>()
            val first = Thread(
                { firstResult.set(handler.runCommand("speak", "first")) },
                FIRST_SPEAK_THREAD,
            ).apply { start() }
            assertTrue(
                "first speak never entered the init wait",
                manager.firstWaitStarted.await(2, TimeUnit.SECONDS),
            )

            val stopStart = System.nanoTime()
            val stopResult = handler.runCommand(stopCommand)
            val stopMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart)
            assertEquals(0, stopResult.exitCode)
            assertEquals("stopped", JSONObject(stopResult.output).getString("status"))
            assertTrue(
                "$stopCommand blocked on the pending 2s init wait (${stopMs}ms)",
                stopMs < 1_500,
            )
            assertEquals(0, manager.speakCalls.get())

            // A request issued after stop, while init is still pending, must
            // still speak once init completes.
            val nextResult = AtomicReference<NativeOffloadResult>()
            val next = Thread(
                { nextResult.set(handler.runCommand("speak", "second")) },
                NEXT_SPEAK_THREAD,
            ).apply { start() }
            assertTrue(
                "later speak never entered the init wait",
                manager.nextWaitStarted.await(2, TimeUnit.SECONDS),
            )
            manager.finishInit()
            first.join(3_000)
            next.join(3_000)
            assertFalse("earlier speak did not finish", first.isAlive)
            assertFalse("later speak did not finish", next.isAlive)

            assertEquals(1, created)
            assertEquals(1, manager.speakCalls.get())
            assertEquals("second", manager.lastSpokenText)
            assertEquals("stopped", JSONObject(firstResult.get().output).getString("status"))
            assertEquals("speaking", JSONObject(nextResult.get().output).getString("status"))
        }
    }

    @Test
    fun `started speech can still be stopped`() {
        for (stopCommand in listOf("stop", "--stop")) {
            val manager = ControlledManager()
            manager.finishInit()
            val handler = SpeakOffloadHandler { manager }

            val spoke = handler.runCommand("speak", "hello")
            assertEquals(0, spoke.exitCode)
            assertEquals("speaking", JSONObject(spoke.output).getString("status"))
            assertEquals(1, manager.speakCalls.get())

            val stopped = handler.runCommand(stopCommand)
            assertEquals(0, stopped.exitCode)
            assertEquals("stopped", JSONObject(stopped.output).getString("status"))
            assertEquals(1, manager.stopCalls.get())
        }
    }

}
