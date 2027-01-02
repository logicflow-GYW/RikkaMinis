package com.rikkaminis.app.service

import com.rikkaminis.app.ui.chat.BackgroundDispatch
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

/** Serialized 3811 receipts are inputs to the older-runtime recovery build. */
class RecoveryReceiptCompatibilityTest {
    private fun imported(child: Boolean = true, status: String = "Running") = DispatchIndex.restored(
        """[{"dispatch_id":"saved","parent_session_id":null,"session_id":"child","status":"$status","updated_at":10,"user_message_id":"user","run_id":"engine","generation":4,"resume_from_run_id":"preparing","child_profile":$child}]"""
    ).single()

    private fun restart(rows: List<DispatchTask>) =
        DispatchIndex.restored(JSONArray(rows.map { it.storageJson() }).toString())

    @Test fun importedChildKeepsItsProfileAndBothRecoveryKeysAcrossHistoryRotation() {
        val saved = imported()
        val history = List(DispatchIndex.HISTORY + 10) {
            DispatchTask("done-$it", null, "done-$it", "Completed", 20)
        }
        val restored = restart(restart(history + saved)).single { it.id == "saved" }
        assertEquals("Unknown", restored.status)
        assertTrue(restored.childProfile)
        assertEquals(4L, restored.generation)
        assertEquals("engine", restored.runId)
        assertEquals("preparing", restored.storageJson().getString("resume_from_run_id"))
        assertTrue(restored.matchesPause("child", "preparing"))
        assertTrue(restored.matchesPause("child", "engine"))
        assertFalse(restored.matchesPause("other", "engine"))
    }

    @Test fun importedChildCannotResumeOrBeBypassedByOrdinaryOrNestedDispatch() {
        for (status in listOf("Running", "Timeout", "Paused", "Unknown")) {
            val saved = imported(status = status)
            assertTrue(saved.requiresRecoveryUpdate)
            assertNull(saved.resumed("child", "engine", 20))
            assertNull(saved.resumed("child", "preparing", 20))
            assertTrue(DispatchIndex.requiresRecoveryUpdate(listOf(saved), "child"))
            val ordinary = DispatchTask("new", null, "child", "Running", 20)
            assertEquals("session_awaiting_update", DispatchIndex.refusal(listOf(saved), ordinary, 8))
            val nested = ordinary.copy(sessionId = "grandchild", parentId = "child")
            assertEquals("session_awaiting_update", DispatchIndex.refusal(listOf(saved), nested, 8))
            assertNull(DispatchIndex.refusal(listOf(saved), ordinary.copy(sessionId = "unrelated"), 8))
        }
    }

    @Test fun completedImportedChildKeepsProfileWithoutBlockingConversation() {
        for (status in listOf("Completed", "Error", "Cancelled")) {
            val saved = imported(status = status)
            assertTrue(saved.childProfile)
            assertFalse(saved.requiresRecoveryUpdate)
            assertFalse(DispatchIndex.requiresRecoveryUpdate(listOf(saved), "child"))
        }
    }

    @Test fun ordinaryImportedDualKeyReceiptResumesOnlyItsExactSessionAndPause() {
        val saved = imported(child = false)
        val history = List(DispatchIndex.HISTORY + 1) {
            DispatchTask("done-$it", null, "done-$it", "Error", 20)
        }
        val restored = restart(restart(history + saved)).single { it.id == "saved" }
        for (pause in listOf("preparing", "engine")) {
            val resumed = checkNotNull(restored.resumed("child", pause, 30))
            assertEquals("saved", resumed.id)
            assertEquals("user", resumed.userMessageId)
            assertEquals(5L, resumed.generation)
            assertEquals(pause, restart(listOf(resumed)).single().runId)
        }
        assertNull(restored.resumed("child", "unrelated", 30))
        assertNull(restored.resumed("other", "engine", 30))
    }

    @Test fun unknownSettlementKeepsRecoveryKeysAcrossAnotherResumeAndRestart() {
        val resumed = checkNotNull(imported(child = false).resumed("child", "preparing", 30))
        val unknown = resumed.settle("Unknown", 40, "user", "new-engine", expectedGeneration = 5)
        val saved = restart(listOf(unknown)).single()
        assertEquals("new-engine", saved.runId)
        assertEquals("preparing", saved.storageJson().getString("resume_from_run_id"))
        assertNotNull(saved.resumed("child", "preparing", 50))
        assertNotNull(saved.resumed("child", "new-engine", 50))
        assertEquals(resumed, resumed.settle("Unknown", 40, "user", "wrong", expectedGeneration = 4))
    }

    @Test fun resumedEngineBindsBothKeysBeforePublishingItsRuntimeIdentity() {
        for (firstRoomKey in listOf("preparing", "engine")) {
            var receipt = checkNotNull(imported(child = false).resumed("child", firstRoomKey, 30))
            lateinit var dispatch: BackgroundDispatch
            dispatch = BackgroundDispatch(receipt.id, onEnterRun = { run ->
                assertNull(dispatch.runId)
                receipt = checkNotNull(receipt.withEnteredRun(id, "child", "user", run, 5))
            }) {}
            dispatch.persistedUser("user")
            dispatch.enterRun("new-engine")
            assertEquals("new-engine", dispatch.runId)
            val saved = restart(listOf(receipt)).single()
            assertNotNull(saved.resumed("child", firstRoomKey, 40))
            assertNotNull(saved.resumed("child", "new-engine", 40))
            val discardedKey = if (firstRoomKey == "preparing") "engine" else "preparing"
            assertNull(saved.resumed("child", discardedKey, 40))
        }
    }

    @Test fun enteredRunBindingRejectsWrongGenerationAndProtectedChild() {
        val resumed = checkNotNull(imported(child = false).resumed("child", "preparing", 30))
        assertNull(resumed.withEnteredRun("saved", "child", "user", "new", 4))
        assertNull(resumed.withEnteredRun("saved", "other", "user", "new", 5))
        assertNull(resumed.withEnteredRun("saved", "child", "wrong", "new", 5))
        assertNull(resumed.copy(childProfile = true).withEnteredRun("saved", "child", "user", "new", 5))
    }

    @Test fun oldReceiptsWithoutProfileStillDecodeAndResumeAsBefore() {
        val saved = DispatchIndex.restored("""[{"dispatch_id":"old","session_id":"chat","status":"Paused","user_message_id":"u","run_id":"run"}]""").single()
        assertFalse(saved.childProfile)
        assertNotNull(saved.resumed("chat", "run", 20))
    }
}
