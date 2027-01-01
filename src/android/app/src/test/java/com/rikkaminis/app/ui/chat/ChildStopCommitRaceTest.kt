package com.rikkaminis.app.ui.chat

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercise the real Stop helper with writers that can commit after cancellation. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ChildStopCommitRaceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun stopWaitsForLateCommitAndWriterCleanupBeforeClearingOrAcknowledging() = runTest {
        val recovery = temporary.newFile("late-commit-history").apply { writeText("saved progress") }
        val allowCommit = CompletableDeferred<Unit>()
        val allowCleanup = CompletableDeferred<Unit>()
        val operations = mutableListOf<String>()
        val updates = mutableListOf<String>()
        var durablePause = false
        val request = BackgroundDispatch("late", isChild = true) { updates += it }
        request.requireStopAcknowledgement()
        val writer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                // Room may commit despite cancellation of its caller.
                withContext(NonCancellable) {
                    allowCommit.await()
                    durablePause = true
                    operations += "commit"
                }
            } finally {
                withContext(NonCancellable) {
                    operations += "cleanup-start"
                    allowCleanup.await()
                    operations += "cleanup-finished"
                }
            }
        }
        request.attach(writer)
        val siblingWriter = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { operations += "sibling-cancelled" }
        }
        try {
            val stopping = async(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) {
                    val cleared = clearStoppedContexts(listOf("owned"),
                        clearOwned = {
                            operations += "stop-clear"
                            assertTrue("Stop must see the late durable commit", durablePause)
                            durablePause = false
                            true
                        },
                        discardHistory = {
                            operations += "discard"
                            assertTrue(recovery.delete())
                        },
                        writers = listOf(writer, siblingWriter),
                    )
                    if (cleared) request.acknowledgeStop() else request.failStopAcknowledgement()
                    cleared
                }
            }
            runCurrent()
            assertTrue(writer.isCancelled)
            assertTrue("cancel every writer before joining the first blocked writer", siblingWriter.isCancelled)
            assertFalse(stopping.isCompleted)
            assertTrue(recovery.exists())
            assertTrue(updates.isEmpty())
            assertFalse(operations.contains("stop-clear"))

            allowCommit.complete(Unit)
            runCurrent()
            assertTrue(durablePause)
            assertTrue(operations.contains("cleanup-start"))
            assertFalse("a commit is not writer completion", stopping.isCompleted)
            assertFalse(operations.contains("stop-clear"))
            assertTrue(updates.isEmpty())

            allowCleanup.complete(Unit)
            assertTrue(stopping.await())
            assertEquals("Cancelled", request.await())
            assertEquals(listOf("Cancelled"), updates)
            assertTrue(operations.indexOf("cleanup-finished") < operations.indexOf("stop-clear"))
            assertTrue(operations.indexOf("stop-clear") < operations.indexOf("discard"))
            assertFalse(durablePause)
            assertFalse(recovery.exists())
        } finally {
            allowCommit.complete(Unit)
            allowCleanup.complete(Unit)
            writer.cancel()
            siblingWriter.cancel()
        }
    }

    @Test fun failingWriterCleanupKeepsTheReceiptUnknownAndRecoveryHistoryIntact() = runTest {
        val recovery = temporary.newFile("failed-cleanup-history").apply { writeText("recover me") }
        val allowCommit = CompletableDeferred<Unit>()
        val updates = mutableListOf<String>()
        var committed = false
        var cleanupAttempted = false
        val request = BackgroundDispatch("failed", generation = 8, isChild = true) { updates += it }
        request.requireStopAcknowledgement()
        val writer = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(NonCancellable) {
                    allowCommit.await()
                    committed = true
                }
            } finally {
                withContext(NonCancellable) {
                    val cleared = clearStoppedContexts(listOf("owned"),
                        clearOwned = {
                            cleanupAttempted = true
                            throw IllegalStateException("durable clear unavailable")
                        },
                        discardHistory = { recovery.delete(); Unit },
                    )
                    if (!cleared) request.failStopAcknowledgement()
                }
            }
        }
        request.attach(writer)
        try {
            val stopping = async(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) {
                    val cleared = clearStoppedContexts(listOf("owned"),
                        clearOwned = { assertTrue(cleanupAttempted); false },
                        discardHistory = { recovery.delete(); Unit },
                        writers = listOf(writer),
                    )
                    if (cleared) request.acknowledgeStop() else request.failStopAcknowledgement()
                    cleared
                }
            }
            runCurrent()
            assertFalse(stopping.isCompleted)
            assertTrue(updates.isEmpty())
            allowCommit.complete(Unit)
            assertFalse(stopping.await())
            assertTrue(committed)
            assertEquals("Unknown", request.await())
            assertEquals("recover me", recovery.readText())
            // A later clear or job callback cannot rewrite the unproved stop.
            request.acknowledgeStop()
            request.finish("Cancelled")
            assertEquals(listOf("Unknown"), updates)
            assertEquals(8L, request.generation)
        } finally {
            allowCommit.complete(Unit)
            writer.cancel()
        }
    }

    @Test fun replacementCommittedBeforeStopInspectionCannotBeClearedOrDiscardItsHistory() = runTest {
        val recovery = temporary.newFile("replacement-history").apply { writeText("replacement progress") }
        val allowCommit = CompletableDeferred<Unit>()
        var durableRun: String? = "original"
        val request = BackgroundDispatch("original") {}
        request.requireStopAcknowledgement()
        val writer = launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                allowCommit.await()
                durableRun = "replacement"
            }
        }
        request.attach(writer)
        try {
            val stopping = async(start = CoroutineStart.UNDISPATCHED) {
                withContext(NonCancellable) {
                    val cleared = clearStoppedContexts(listOf("original"),
                        clearOwned = { expected ->
                            if (durableRun == expected) { durableRun = null; true } else false
                        },
                        discardHistory = { recovery.delete(); Unit },
                        writers = listOf(writer),
                    )
                    if (cleared) request.acknowledgeStop() else request.failStopAcknowledgement()
                    cleared
                }
            }
            runCurrent()
            assertFalse(stopping.isCompleted)
            allowCommit.complete(Unit)
            assertFalse(stopping.await())
            assertEquals("replacement", durableRun)
            assertEquals("replacement progress", recovery.readText())
            assertEquals("Unknown", request.await())
        } finally {
            allowCommit.complete(Unit)
            writer.cancel()
        }
    }

    @Test fun productionPublishesPendingOwnershipBeforeWritesAndPassesAllCapturedWritersToStop() {
        val context = chatSource("ChatContextPause.kt")
        val stage = context.substringAfter("internal suspend fun ChatViewModel.stageContextPendingSend()")
        assertTrue("the real staging entry must be present", stage != context)
        assertTrue("publish only under Main and the claim monitor, before either write", orderedPublication(stage))
        assertFalse("removing pending publication must fail this wiring check",
            orderedPublication(stage.replace("pendingContextSend = pause", "")))
        assertFalse("removing the pre-write receipt binding must fail this wiring check",
            orderedPublication(stage.replace("DispatchTasks.bindPendingSend(", "removedBinding(")))
        assertFalse("binding after the durable pause cannot cover a failed stage",
            orderedPublication(stage.replace("DispatchTasks.bindPendingSend(context, background.id, pause.sessionId, userId, pause.runId)", "") +
                "\nDispatchTasks.bindPendingSend(context, background.id, pause.sessionId, userId, pause.runId)"))
        assertTrue(stage.contains("userId != pause.historyAnchor || background.runId != null"))
        val send = chatSource("ChatViewModel.kt")
        assertFalse("sendMessage must not defer binding until staging has returned", send.contains("DispatchTasks.bindPendingSend("))
        val resume = send.substringAfter("    fun resume() {")
        assertTrue(resume.contains("DispatchTasks.resume(context, pause.sessionId, pause.runId)"))
        assertTrue("resume must use the factory exercised by receipt/engine regression tests",
            resume.contains("receipt.resumedBackgroundDispatch("))
        val factory = send.substringAfter("internal fun DispatchTask.resumedBackgroundDispatch(")
            .substringBefore("class ChatViewModel(")
        assertTrue(factory.contains("val isChildDispatch = parentId != null || childProfile"))
        assertTrue(factory.contains("isChild = isChildDispatch"))
        assertTrue(factory.contains("ChildDispatchPolicy.ceiling.takeIf { isChildDispatch }"))
        assertTrue(stage.contains("if (!cleared) (ownerToken as? BackgroundDispatch)?.failStopAcknowledgement()"))
        val pause = context.substringAfter("internal suspend fun ChatViewModel.pauseForContext(")
            .substringBefore("internal suspend fun ChatViewModel.onContextRequestReady()")
        assertTrue(pause.contains("if (!cleared) (ownerToken as? BackgroundDispatch)?.failStopAcknowledgement()"))

        val stop = chatSource("ChatViewModel.kt").substringAfter("fun cancelStream() {")
            .substringBefore("\n    fun resume()")
        val withoutLineComments = stop.replace(Regex("(?m)//.*$"), "").trimStart()
        assertTrue("claim publication and Stop snapshot share the outer monitor",
            withoutLineComments.startsWith("synchronized(_isStreaming) {"))
        assertTrue(stop.contains("val writersAtStop = listOfNotNull(streamJob, sendShellJob, compactJob).distinct()"))
        assertTrue(stop.contains("writers = writersAtStop"))
        assertTrue(stop.indexOf("val writersAtStop") < stop.indexOf("clearStoppedContexts(stoppedContexts"))
        assertTrue(stop.contains("execution.clearPauseIfOwned(owned.sessionId, owned.runId, owned.logicalRoundId)"))
    }

    private fun orderedPublication(body: String): Boolean {
        val main = body.indexOf("withContext(Dispatchers.Main.immediate)")
        val lock = body.indexOf("synchronized(_isStreaming)", main.coerceAtLeast(0))
        val claim = body.indexOf("streamingClaimToken !== ownerToken", lock.coerceAtLeast(0))
        val publish = body.indexOf("pendingContextSend = pause")
        val bind = body.indexOf("DispatchTasks.bindPendingSend(")
        val beforeWrites = body.indexOf("currentCoroutineContext().ensureActive()", publish.coerceAtLeast(0))
        val history = body.indexOf("saveContextWorkingHistory(pause)")
        val durable = body.indexOf("execution.savePause(pause)")
        return main >= 0 && lock > main && claim > lock && publish > claim && bind > publish &&
            beforeWrites > bind && history > beforeWrites && durable > history
    }

    private fun chatSource(name: String): String {
        var directory: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(8) {
            val here = directory ?: error("repository source not found for $name")
            for (prefix in listOf("src/main/java", "src/android/app/src/main/java")) {
                val candidate = File(here, "$prefix/com/rikkaminis/app/ui/chat/$name")
                if (candidate.isFile) return candidate.readText()
            }
            directory = here.parentFile
        }
        error("repository source not found for $name")
    }
}
