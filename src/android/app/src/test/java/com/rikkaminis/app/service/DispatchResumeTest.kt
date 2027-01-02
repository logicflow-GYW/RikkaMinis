package com.rikkaminis.app.service

import com.rikkaminis.app.ui.chat.BackgroundDispatch
import com.rikkaminis.app.ui.chat.resumedBackgroundDispatch
import com.rikkaminis.app.agent.runtime.ChildDispatchPolicy
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DispatchResumeTest {
    private val initial = DispatchTask("id", "parent", "child", "Running", 10)
    private val paused = initial.settle("Paused", 20, "user", "old")

    private fun restart(rows: List<DispatchTask>) =
        DispatchIndex.restored(JSONArray(rows.map { it.storageJson() }).toString())

    @Test fun legacyLinkedPauseReceiptsKeepTheChildCeilingThroughTheProductionResumeFactory() {
        for (status in listOf("Paused", "Unknown")) {
            // Persisted before child_profile existed: parent linkage is still child identity.
            val json = JSONObject().put("dispatch_id", "legacy-$status")
                .put("parent_session_id", "parent").put("session_id", "child")
                .put("status", status).put("updated_at", 1L).put("generation", 2L)
                .put("user_message_id", "user").put("run_id", "paused-run")
            assertFalse(json.has("child_profile"))
            val restored = DispatchIndex.restored(JSONArray().put(json).toString()).single()
            assertFalse(restored.childProfile)
            assertNull(restored.resumed("foreign", "paused-run", 2))
            assertNull(restored.resumed("child", "foreign-run", 2))
            val resumed = checkNotNull(restored.resumed("child", "paused-run", 2))
            val entered = mutableListOf<String>()
            val background = resumed.resumedBackgroundDispatch(onEnterRun = { entered += it }) {}
            assertEquals(resumed.id, background.id)
            assertEquals(3L, background.generation)
            assertEquals("user", background.userMessageId)
            assertTrue(background.isChild)
            assertTrue(background.hasChildCeiling)
            assertNull(background.ceilingFor("paused-run"))
            background.enterRun("actual-run")
            assertEquals(listOf("actual-run"), entered)
            assertEquals(ChildDispatchPolicy.ceiling, background.ceilingFor("actual-run"))
            assertNull(background.ceilingFor("unrelated-run"))
        }
    }

    @Test fun explicitChildProfileRetainsResumeLimitsWithoutAParentWhileOrdinaryReceiptsStayOrdinary() {
        for (status in listOf("Paused", "Unknown")) {
            for (profiledChild in listOf(false, true)) {
                val detached = paused.copy(parentId = null, childProfile = profiledChild, status = status)
                val restored = restart(listOf(detached)).single()
                val resumed = checkNotNull(restored.resumed("child", "old", 30))
                val background = resumed.resumedBackgroundDispatch(onEnterRun = {}) {}
                assertEquals(profiledChild, background.isChild)
                assertEquals(profiledChild, background.hasChildCeiling)
                background.enterRun("actual-run")
                assertEquals(if (profiledChild) ChildDispatchPolicy.ceiling else null,
                    background.ceilingFor("actual-run"))
            }
        }
    }

    @Test fun firstSendSurvivesRestartWithoutExecutionOccupancyButRetainsMetadataCapacity() {
        val queued = initial.withPendingSend("id", "child", "user", "pending")
        assertTrue(queued.outstanding)
        assertTrue(queued.json().isNull("run_id"))
        assertFalse(queued.json().has("resume_from_run_id"))
        val other = initial.copy(id = "other", sessionId = "other")
        assertEquals("dispatch_capacity", DispatchIndex.refusal(listOf(queued), other, 1))
        val recovered = restart(listOf(queued)).single()
        assertEquals("Unknown", recovered.status)
        assertFalse(recovered.outstanding)
        assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(listOf(recovered), other, 1))
        assertNull(DispatchIndex.refusal(listOf(recovered), other, 2))
        val finished = List(DispatchIndex.HISTORY + 1) { DispatchTask("done-$it", null, "s-$it", "Error", 20) }
        assertEquals(finished.take(DispatchIndex.HISTORY) + recovered, restart(finished + recovered))
        assertNull(recovered.resumed("other", "pending", 21))
        assertNull(recovered.resumed("child", "other", 21))
        val resumed = checkNotNull(recovered.resumed("child", "pending", 22))
        assertEquals("id", resumed.id)
        assertEquals("parent", resumed.parentId)
        assertEquals("user", resumed.userMessageId)
        assertEquals(1L, resumed.generation)
        assertEquals(resumed, resumed.settle("Timeout", 23, "user", "stale"))
        assertEquals(resumed, resumed.withPendingSend("id", "child", "user", "stale"))
        assertEquals("pending", restart(listOf(resumed)).single().runId)
    }

    @Test fun failedPreparingStopKeepsExactChildIdentityInProcessAndAcrossTwoRestarts() {
        val queued = initial.copy(childProfile = true).withPendingSend("id", "child", "user", "pending")
        val unknown = queued.settle("Unknown", 20)
        assertEquals("pending", unknown.runId)
        assertTrue(unknown.holdsPause)
        val twiceRestarted = restart(restart(listOf(unknown))).single()
        for (receipt in listOf(unknown, twiceRestarted)) {
            assertFalse(receipt.outstanding)
            assertTrue(receipt.blocksChildAdmission)
            assertTrue(receipt.protectsMetadata)
            assertNull(receipt.resumed("other", "pending", 21))
            assertNull(receipt.resumed("child", "wrong", 21))
            val resumed = checkNotNull(receipt.resumed("child", "pending", 22))
            assertEquals("id", resumed.id)
            assertEquals("parent", resumed.parentId)
            assertEquals("user", resumed.userMessageId)
            assertEquals(1L, resumed.generation)
            assertTrue(resumed.childProfile)
            val background = resumed.resumedBackgroundDispatch(onEnterRun = {}) {}
            assertNull(background.ceilingFor("pending"))
            background.enterRun("actual-engine-run")
            assertEquals(32, background.ceilingFor("actual-engine-run")?.maxProviderAttempts)
        }
    }

    @Test fun enteredChildPreservesEitherRoomCommitOrderAcrossTwoRestartsAndAnotherGeneration() {
        val pending = initial.copy(childProfile = true).withPendingSend("id", "child", "user", "preparing")
        val entered = checkNotNull(pending.withEnteredRun("id", "child", "user", "engine", 0))
        assertEquals("engine", entered.runId)
        assertEquals("preparing", entered.storageJson().getString("resume_from_run_id"))

        // Preferences commit first. Room can still own the preparing pause or
        // already own the actual engine pause when the process dies.
        for (roomKey in listOf("preparing", "engine")) {
            val recovered = restart(restart(listOf(entered))).single()
            assertEquals("Unknown", recovered.status)
            assertTrue(recovered.matchesPause("child", roomKey))
            assertFalse(recovered.matchesPause("other", roomKey))
            assertFalse(recovered.matchesPause("child", "unrelated"))
            assertNull(recovered.resumed("other", roomKey, 30))
            assertNull(recovered.resumed("child", "unrelated", 30))
            assertRecoveredChildCeiling(recovered, roomKey, 1)

            val resumed = checkNotNull(recovered.resumed("child", roomKey, 30))
            assertNull(resumed.withEnteredRun("id", "child", "user", "engine-new", 0))
            val nextEntered = checkNotNull(resumed.withEnteredRun(
                "id", "child", "user", "engine-new", resumed.generation,
            ))
            // Repeat the two crash orders after a user-resumed child starts a
            // new engine. Only this generation's old/new keys remain valid.
            val discardedKey = if (roomKey == "preparing") "engine" else "preparing"
            for (nextRoomKey in listOf(roomKey, "engine-new")) {
                val nextRecovered = restart(restart(listOf(nextEntered))).single()
                assertFalse(nextRecovered.matchesPause("child", discardedKey))
                assertTrue(nextRecovered.matchesPause("child", nextRoomKey))
                assertRecoveredChildCeiling(nextRecovered, nextRoomKey, 2)
            }
        }
    }

    @Test fun enteredRunBindingRejectsForeignStaleAndAlreadyEnteredReceipts() {
        val pending = initial.copy(childProfile = true).withPendingSend("id", "child", "user", "preparing")
        assertNull(pending.withEnteredRun("other", "child", "user", "engine", 0))
        assertNull(pending.withEnteredRun("id", "other", "user", "engine", 0))
        assertNull(pending.withEnteredRun("id", "child", "other-user", "engine", 0))
        assertNull(pending.withEnteredRun("id", "child", "user", "engine", 1))
        assertNull(pending.withEnteredRun("id", "child", "user", " ", 0))
        assertNull(initial.withEnteredRun("id", "child", "user", "engine", 0))
        val entered = checkNotNull(pending.withEnteredRun("id", "child", "user", "engine", 0))
        assertNull(entered.withEnteredRun("id", "child", "user", "replacement", 0))
        val pausedActual = entered.settle("Paused", 30, "user", "engine")
        assertNull(pausedActual.withEnteredRun("id", "child", "user", "replacement", 0))
        assertFalse(pausedActual.matchesPause("child", "preparing"))
        assertTrue(pausedActual.matchesPause("child", "engine"))
        val restored = restart(restart(listOf(pausedActual))).single()
        assertNull(restored.resumed("child", "preparing", 40))
        assertRecoveredChildCeiling(restored, "engine", 1)
    }

    @Test fun unknownEnteredRunRetainsBothKeysInProcessAndDetachedMetadataAcrossHistoryRotation() {
        // Ordinary parentless dispatches need their recovery evidence retained
        // too; childProfile alone must not conceal a broken holdsPause rule.
        val pending = initial.copy(parentId = null).withPendingSend("id", "child", "user", "preparing")
        val entered = checkNotNull(pending.withEnteredRun("id", "child", "user", "engine", 0))
        val unknown = entered.settle("Unknown", 30, "user", "engine")
        assertEquals("engine", unknown.runId)
        assertTrue(unknown.holdsPause)
        assertTrue(unknown.protectsMetadata)
        val history = List(DispatchIndex.HISTORY + 1) {
            DispatchTask("done-$it", null, "s-$it", "Completed", 40)
        }
        val restored = restart(restart(history + unknown)).single { it.id == "id" }
        val other = initial.copy(id = "other", sessionId = "other")
        assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(listOf(restored), other, 1))
        assertNull(DispatchIndex.refusal(listOf(restored), other, 2))
        for (receipt in listOf(unknown, restored)) {
            for (roomKey in listOf("preparing", "engine")) {
                assertTrue(receipt.matchesPause("child", roomKey))
                assertEquals("id", receipt.resumed("child", roomKey, 50)?.id)
            }
            assertNull(receipt.resumed("child", "unrelated", 50))
            assertNull(receipt.resumed("other", "engine", 50))
        }
    }

    private fun assertRecoveredChildCeiling(receipt: DispatchTask, roomKey: String, nextGeneration: Long) {
        assertTrue(receipt.childProfile)
        assertTrue(receipt.protectsMetadata)
        assertTrue(DispatchIndex.isActiveChild(listOf(receipt), "child"))
        val nested = DispatchTask("nested", "child", "grandchild", "Running", 40, childProfile = true)
        assertEquals("dispatch_nested", DispatchIndex.refusal(listOf(receipt), nested, 8, childDispatch = true))
        val resumed = checkNotNull(receipt.resumed("child", roomKey, 50))
        assertEquals(nextGeneration, resumed.generation)
        assertEquals("id", resumed.id)
        assertEquals("user", resumed.userMessageId)
        val background = resumed.resumedBackgroundDispatch(onEnterRun = {}) {}
        assertNull(background.ceilingFor(roomKey))
        background.enterRun("resumed-engine")
        assertEquals(com.rikkaminis.app.agent.runtime.ChildDispatchPolicy.ceiling,
            background.ceilingFor("resumed-engine"))
        assertEquals(32, background.ceilingFor("resumed-engine")?.maxProviderAttempts)
        assertTrue(DispatchIndex.isActiveChild(listOf(resumed), "child"))
    }

    @Test fun detachedPreparingUnknownRetainsRecoveryEvidenceAndPrefersActualEngineIdentity() {
        val queued = initial.copy(parentId = null).withPendingSend("id", "child", "user", "pending")
        val unknown = queued.settle("Unknown", 20)
        val history = List(DispatchIndex.HISTORY + 1) { DispatchTask("done-$it", null, "s-$it", "Error", 20) }
        val restored = restart(restart(history + unknown)).single { it.id == "id" }
        assertTrue(restored.holdsPause)
        assertTrue(restored.protectsMetadata)
        assertEquals("id", restored.resumed("child", "pending", 21)?.id)
        val other = initial.copy(id = "other", sessionId = "other")
        assertEquals("dispatch_metadata_capacity", DispatchIndex.refusal(listOf(restored), other, 1))
        assertNull(DispatchIndex.refusal(listOf(restored), other, 2))
        val actual = queued.settle("unrecognized-status", 20, "user", "engine")
        assertEquals("Unknown", actual.status)
        assertEquals("engine", actual.runId)
        // Unknown cannot prove which cross-store pause committed; keep both
        // exact keys until a durable Paused settlement selects the actual run.
        assertEquals("id", actual.resumed("child", "pending", 21)?.id)
        assertEquals("engine", restart(restart(listOf(actual))).single().runId)
        assertEquals(queued, queued.settle("Unknown", 20, "wrong-user"))
        assertEquals(queued, queued.settle("Unknown", 20, expectedGeneration = 1))
    }

    @Test fun pendingKeyCannotBecomeAnEngineRunOrOverwriteAnAnswerAfterTimeout() {
        val queued = initial.withPendingSend("id", "child", "user", "pending")
        val timeouts = listOf(
            initial.settle("Timeout", 11).withPendingSend("id", "child", "user", "pending"),
            initial.settle("Timeout", 11, "user").withPendingSend("id", "child", "user", "pending"),
            queued.settle("Timeout", 11),
        )
        for (late in timeouts) {
            assertEquals("Timeout", late.status)
            assertNull(late.runId)
            assertEquals("pending", restart(listOf(late)).single().runId)
            assertEquals(late, late.settle("Completed", 12, "other-user", "other-run", "wrong"))
            val done = late.settle("Completed", 12, "user", "real", "answer")
            assertEquals("real", done.runId)
            assertEquals("answer", done.assistantMessageId)
            assertFalse(done.storageJson().has("resume_from_run_id"))
            assertEquals(done, restart(listOf(done)).single())
        }
        val timedOutInEngine = queued.settle("Timeout", 11, "user", "real")
        assertEquals(timedOutInEngine, timedOutInEngine.settle("Paused", 12, "user", "stale"))
        val again = timedOutInEngine.settle("Paused", 12, "user", "real")
        assertEquals("real", restart(listOf(again)).single().runId)
        assertNull(again.resumed("child", "pending", 13))
    }

    @Test fun pendingSendRejectsUnrelatedOrStaleCallbacksAndNeverGuessesALegacyLink() {
        assertEquals(initial, initial.withPendingSend("other", "child", "user", "pending"))
        assertEquals(initial, initial.withPendingSend("id", "other", "user", "pending"))
        assertEquals(initial, initial.withPendingSend("id", "child", " ", "pending"))
        assertEquals(initial, initial.withPendingSend("id", "child", "user", " "))
        val queued = initial.withPendingSend("id", "child", "user", "pending")
        val cancelled = queued.settle("Cancelled", 11)
        assertFalse(cancelled.storageJson().has("resume_from_run_id"))
        val legacy = restart(listOf(initial)).single()
        assertNull(legacy.resumed("child", "pending", 12))
        val ineligible = listOf(
            queued, cancelled, legacy, paused, initial.settle("Timeout", 11, "other"),
            initial.settle("Timeout", 11, "user", "real"),
        )
        for (row in ineligible) {
            assertEquals(row, row.withPendingSend("id", "child", "user", "different"))
        }
    }

    @Test fun onlyMatchingPauseCanResume() {
        assertNull(paused.resumed("other", "old", 30))
        assertNull(paused.resumed("child", "different", 30))
        assertNull(initial.resumed("child", "old", 30))
        assertNull(paused.copy(userMessageId = null).resumed("child", "old", 30))
        assertNull(paused.copy(status = "Cancelled").resumed("child", "old", 30))
        val resumed = checkNotNull(paused.resumed("child", "old", 30))
        assertTrue(resumed.outstanding)
        assertTrue(DispatchIndex.isActiveChild(listOf(resumed), "child"))
        assertNull(resumed.runId)
        assertNull(resumed.resumed("child", "old", 40))
        assertEquals(resumed, resumed.settle("Timeout", 42, "user", "old"))
        val done = resumed.settle("Completed", 50, "user", "new", "answer", resumed.generation)
        assertEquals("new", done.runId)
        assertEquals("answer", done.assistantMessageId)
        assertEquals("user", done.userMessageId)
        assertEquals("id", done.id)
        assertEquals(done, DispatchIndex.restored(JSONArray().put(done.json()).toString()).single())
    }

    @Test fun secondPauseRejectsLateCallbacksAndReopensAfterReload() {
        val running = checkNotNull(paused.resumed("child", "old", 30))
        val again = running.settle("Paused", 40, "user", "new", null, running.generation)
        val restored = DispatchIndex.restored(JSONArray().put(again.json()).toString()).single()
        val resumed = checkNotNull(restored.resumed("child", "new", 50))
        assertEquals(2L, resumed.generation)
        assertEquals(resumed, resumed.settle("Error", 60, expectedGeneration = running.generation))
        assertEquals("Cancelled", resumed.settle("Cancelled", 70, expectedGeneration = resumed.generation).status)
    }

    @Test fun restartWhileWaitingForASlotKeepsOnlyTheExactRoomPauseReopenable() {
        val queued = checkNotNull(paused.resumed("child", "old", 30))
        assertTrue(queued.json().isNull("run_id"))
        assertFalse(queued.json().has("resume_from_run_id"))
        val restored = DispatchIndex.restored(JSONArray().put(queued.storageJson()).toString()).single()
        assertEquals("Unknown", restored.status)
        assertFalse(restored.outstanding)
        assertNull(restored.resumed("child", "unrelated", 40))
        val retry = checkNotNull(restored.resumed("child", "old", 40))
        assertEquals(queued.id, retry.id)
        assertEquals(2L, retry.generation)
        assertTrue(DispatchIndex.isActiveChild(listOf(retry), "child"))
        val done = retry.settle("Completed", 50, "user", "new", "answer", retry.generation)
        assertEquals("new", done.runId)
        assertFalse(done.storageJson().has("resume_from_run_id"))
    }

    @Test fun interruptedResumeKeepsItsParentAcrossHistoryRotationAndTwoRestarts() {
        val queued = checkNotNull(paused.resumed("child", "old", 30))
        val recovered = restart(listOf(queued)).single()
        val finished = List(DispatchIndex.HISTORY + 1) {
            DispatchTask("done-$it", null, "s-$it", "Completed", 40)
        }
        val unrelated = initial.copy(id = "other", status = "Unknown", sessionId = "other",
            userMessageId = "user", runId = "r")
        val after = restart(DispatchIndex.trim(finished + recovered + unrelated))
        assertEquals(DispatchIndex.HISTORY + 2, after.size)
        val receipt = after.single { it.id == recovered.id }
        assertFalse(receipt.outstanding)
        assertEquals("Unknown", receipt.status)
        assertEquals("parent", receipt.parentId)
        assertNull(receipt.resumed("wrong", "old", 50))
        assertNull(receipt.resumed("child", "wrong", 50))
        assertEquals(queued.id, receipt.resumed("child", "old", 50)?.id)
        assertFalse(receipt.json().has("resume_from_run_id"))
        assertFalse(receipt.copy(status = "Cancelled").holdsPause)
    }

    @Test fun queueDrainCannotReceiveCancellationOrOverwriteAnAnswer() = runBlocking {
        val job = Job()
        val updates = mutableListOf<String>()
        val dispatch = BackgroundDispatch("id") { updates.add(it) }
        dispatch.attach(job)
        dispatch.persistedUser("user")
        dispatch.enterRun("current")
        dispatch.answered("current", "answer")
        dispatch.finishTurn(null)
        assertFalse(dispatch.owns(dispatch, true))
        dispatch.enterRun("next")
        dispatch.answered("next", "wrong")
        job.cancel()
        assertEquals("Completed", dispatch.await())
        assertEquals(listOf("Completed"), updates)
        assertEquals("answer", dispatch.assistantMessageId)
    }
}
