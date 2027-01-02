package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.db.ContextPauseEntity
import com.rikkaminis.app.data.model.LLMModel
import com.rikkaminis.app.data.model.ModelEntry
import com.rikkaminis.app.data.model.ProviderConfig
import com.rikkaminis.app.data.model.ProviderCredential
import com.rikkaminis.app.data.model.ProviderInstance
import com.rikkaminis.app.data.model.ProviderType
import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.FakeChatExecutionDao
import com.rikkaminis.app.data.routing.MemberHealth
import com.rikkaminis.app.service.DispatchTask
import com.rikkaminis.app.service.DispatchIndex
import org.json.JSONArray
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RunPausePolicyTest {
    private val pause = ContextPauseEntity(
        "chat", "rate_wait_120000", "run", "round", "last", "scope:projection", "model",
        512, 8192, 128, createdAt = 0, continuationTail = "continue here", providerWindowTokens = 8192,
    )

    @Test fun unchangedBudgetAndElapsedWaitCanResumeButContextStillRequiresChanges() {
        assertTrue("run_budget_deadline_reached".canResumePause(0) { error("budget should not rehash") })
        assertFalse("context".canResumePause(120000) { true })
        assertTrue("context".canResumePause(120000) { false })
        for (reason in listOf(pause.reason, pause.reason.afterRateResume())) {
            assertFalse(reason.canResumePause(119999) { false })
            assertTrue(reason.canResumePause(120000) { true })
        }
    }

    @Test fun malformedDeadlinesNeverAllowEarlyRequests() {
        for (reason in listOf("rate_wait_0", "rate_wait_-1", "rate_wait_", "rate_manual_5_1",
                "rate_wait_rate_manual_1", "rate_wait_9223372036854775808")) {
            assertNull(reason.rateDeadline())
            assertFalse(reason.canResumePause(1000) { false })
            assertFalse(reason.canResumePause(1000, rateRouteChanged = true) { false })
        }
    }

    @Test fun manualResumeOnAnotherProviderOrModelDoesNotWaitForOldRoute() {
        for (reason in listOf(pause.reason, pause.reason.afterRateResume())) {
            val saved = pause.copy(reason = reason)
            for ((model, scope) in listOf("model" to "new-scope", "new-model" to "scope")) {
                assertTrue(saved.rateRouteChanged(model, scope))
                assertTrue(reason.canResumePause(119999, saved.rateRouteChanged(model, scope)) {
                    error("rate eligibility must not rehash the context projection")
                })
                // An explicit manual choice must not also grant an automatic
                // wake, even though its old provider deadline is bypassed.
                assertFalse(saved.matchesRateRequest(model, scope, "$scope:projection"))
            }
        }
    }

    @Test fun sameRouteStillWaitsAfterProjectionOrBudgetChanges() {
        for (projection in listOf("projection", "different-budget-and-history")) {
            val saved = pause.copy(conditionFingerprint = "scope:$projection")
            assertFalse(saved.rateRouteChanged("model", "scope"))
            assertFalse(saved.reason.canResumePause(119999, saved.rateRouteChanged("model", "scope")) { false })
            assertTrue(saved.reason.canResumePause(120000, saved.rateRouteChanged("model", "scope")) { true })
        }
    }

    @Test fun selectedRoutesOwnCooldownStillControlsTheResumeCard() {
        assertEquals(0L, pause.reason.rateResumeDeadline(rateRouteChanged = true))
        assertEquals(120000L, pause.reason.rateResumeDeadline(rateRouteChanged = false))
        val selectedHold = MemberHealth.Cooling(180000L)
        for (changed in listOf(false, true)) {
            assertEquals(180000L, pause.reason.rateResumeDeadline(changed, selectedHold))
        }
        // A shorter new-route hold is not extended by the departed provider.
        assertEquals(60000L, pause.reason.rateResumeDeadline(true, MemberHealth.Cooling(60000L)))
        assertNull("rate_manual_".rateResumeDeadline(true, selectedHold))
    }

    @Test fun absentRouteMetadataCannotInventAProviderChange() {
        for (fingerprint in listOf("", "unscoped-legacy-fingerprint", ":projection")) {
            val saved = pause.copy(conditionFingerprint = fingerprint)
            assertFalse(saved.rateRouteChanged("model", "scope"))
            assertFalse(saved.reason.canResumePause(119999, saved.rateRouteChanged("model", "scope")) { false })
            // A saved, different model remains conclusive without a scope.
            assertTrue(saved.rateRouteChanged("new-model", "new-scope"))
        }
        assertFalse(pause.rateRouteChanged(null, "scope"))
        assertFalse(pause.rateRouteChanged("new-model", ""))
        assertFalse(pause.copy(modelId = "", conditionFingerprint = "").rateRouteChanged("model", "scope"))
    }

    @Test fun autoRequiresSameProviderModelAndIntactProjection() {
        assertTrue(pause.matchesRateRequest("model", "scope", "scope:projection"))
        assertFalse(pause.matchesRateRequest("other", "scope", "scope:projection"))
        assertFalse(pause.matchesRateRequest("model", "other", "scope:projection"))
        assertFalse(pause.matchesRateRequest("model", "scope", "scope:changed"))
        assertFalse(pause.copy(conditionFingerprint = "").matchesRateRequest("model", "scope", ""))
    }

    @Test fun disabledOrReplacedRouteWhileQueuedLeavesManualPauseAndOriginalReceipt() {
        val instance = ProviderInstance("i", "Test", ProviderType.openAI, ProviderCredential.apiKey)
        val entry = ModelEntry(instance.id, LLMModel("model", "Test", "Test"), uuid = "entry")
        val config = ProviderConfig(mutableListOf(instance), mutableListOf(entry))
        val manual = pause.copy(reason = pause.reason.afterRateResume())
        val wake = AutomaticRateWake(manual, entry, instance)
        assertTrue(wake.matchesRoute(entry.id, config))
        assertFalse(wake.matchesRoute("another", config))
        assertFalse(wake.matchesRoute(entry.id, config.copy(instances = mutableListOf(instance.copy(customBaseURL = "other")))))
        assertFalse(wake.matchesRoute(entry.id, config.copy(modelEntries = mutableListOf(entry.copy(isHidden = true)))))
        assertTrue(wake.admitAfterSlot(manual, null, 120000) { wake.matchesRoute(entry.id, config) })
        instance.isEnabled = false
        val settled = mutableListOf<Pair<String, String?>>()
        val dispatch = BackgroundDispatch("task") { settled.add(it to runId) }
        dispatch.persistedUser("question")
        assertFalse(wake.admitAfterSlot(manual, dispatch, 120000) { wake.matchesRoute(entry.id, config) })
        dispatch.finish("Error")
        assertEquals(listOf("Paused" to "run"), settled)
        assertEquals("rate_manual_120000", dispatch.pauseReason)
        assertNull(dispatch.assistantMessageId)
    }

    @Test fun importedChildRateTimerIsGuardedBeforeRoomMutationAndAfterSuspension() {
        val consume = ChatSourceSlices.source("ChatRateWait.kt")
            .substringAfter("internal fun ChatViewModel.consumeRateWake(")
            .substringBefore("/** An automatic claim")
        val silentGuard = "DispatchTasks.requiresRecoveryUpdate(context, pause.sessionId)"
        assertTrue(consume.indexOf("if ($silentGuard) return") in 0 until consume.indexOf("viewModelScope.launch"))
        val ownsPause = consume.substringAfter("fun ownsPause() =").substringBefore("viewModelScope.launch")
        assertTrue(ownsPause.contains("!$silentGuard"))
        val beforeWrite = consume.substringBefore("execution.replacePauseIfCurrent(pause, manual)")
        assertTrue(beforeWrite.substringAfter("withContext(Dispatchers.IO)").contains("!ownsPause()"))
        assertFalse("timer checks must not show a user-facing error", consume.contains("refuseImportedChildRecovery()"))
    }

    @Test fun invalidatedRateWakeReturnsTheDurablePauseWithoutBindingANewEngine() {
        val manual = pause.copy(reason = pause.reason.afterRateResume())
        var receipt = checkNotNull(DispatchTask("task", null, "chat", "Paused", 0,
            userMessageId = "question", runId = manual.runId).resumed("chat", manual.runId, 1))
        var binds = 0
        val dispatch = BackgroundDispatch(receipt.id, restoredPauseRunId = manual.runId,
            onEnterRun = { actualRun ->
                binds++
                receipt = checkNotNull(receipt.withEnteredRun(id, "chat", "question", actualRun, 1))
            }) { status ->
            receipt = receipt.settle(status, 2, userMessageId, runId, assistantMessageId, 1)
        }
        dispatch.persistedUser("question")
        assertFalse(AutomaticRateWake(manual, null, null).admitAfterSlot(manual, dispatch, 120000) { false })
        assertEquals("no new engine started", 0, binds)
        assertEquals("Paused", receipt.status)
        assertEquals(manual.runId, receipt.runId)
        assertEquals(manual.reason, dispatch.pauseReason)
        val restored = DispatchIndex.restored(JSONArray().put(receipt.storageJson()).toString()).single()
        assertNotNull(restored.resumed("chat", manual.runId, 3))
    }

    @Test fun resumedNewEngineStillBindsBeforePublishingItsIdentity() {
        val manual = pause.copy(reason = pause.reason.afterRateResume())
        var receipt = checkNotNull(DispatchTask("task", null, "chat", "Paused", 0,
            userMessageId = "question", runId = manual.runId).resumed("chat", manual.runId, 1))
        var binds = 0
        lateinit var dispatch: BackgroundDispatch
        dispatch = BackgroundDispatch(receipt.id, restoredPauseRunId = manual.runId,
            onEnterRun = { actualRun ->
                assertNull(dispatch.runId)
                binds++
                receipt = checkNotNull(receipt.withEnteredRun(id, "chat", "question", actualRun, 1))
            }) {}
        dispatch.persistedUser("question")
        assertTrue(AutomaticRateWake(manual, null, null).admitAfterSlot(manual, dispatch, 120000) { true })
        dispatch.enterRun("new-engine")
        assertEquals(1, binds)
        assertEquals("new-engine", dispatch.runId)
        val restored = DispatchIndex.restored(JSONArray().put(receipt.storageJson()).toString()).single()
        assertNotNull(restored.resumed("chat", manual.runId, 3))
        assertNotNull(restored.resumed("chat", "new-engine", 3))
    }

    @Test fun resumedNewEngineBindingFailureStillSettlesUnknownWithoutPublishingIdentity() = runBlocking {
        val failure = IllegalStateException("durable bind failed")
        val statuses = mutableListOf<String>()
        val dispatch = BackgroundDispatch("task", restoredPauseRunId = pause.runId,
            onEnterRun = { throw failure }) { statuses += it }
        try {
            dispatch.enterRun("new-engine")
            fail("a failed durable binding must stop the engine")
        } catch (caught: IllegalStateException) {
            assertSame(failure, caught)
        }
        assertNull(dispatch.runId)
        assertEquals("Unknown", dispatch.await())
        dispatch.finish("Cancelled")
        assertEquals(listOf("Unknown"), statuses)
    }

    @Test fun staleAutomaticClaimDoesNotReviveStoppedPauseAfterSlotWait() {
        val manual = pause.copy(reason = pause.reason.afterRateResume())
        val wake = AutomaticRateWake(manual, null, null)
        val settled = mutableListOf<String>()
        val dispatch = BackgroundDispatch("task") { settled += it }
        assertFalse(wake.admitAfterSlot(null, dispatch, 120000) { error("stopped") })
        assertEquals(listOf("Cancelled"), settled)
        assertFalse(wake.admitAfterSlot(manual, null, 119999) { error("clock rolled back") })
        assertFalse(wake.admitAfterSlot(manual, null, 120000) { false })
    }

    @Test fun clockRollbackAndOtherSessionExtensionWaitForTheLatestDeadline() = runBlocking {
        var time = 0L
        var deadline = 120000L
        var sleeps = 0
        val ready = awaitRateWake(120000, { MemberHealth.Cooling(deadline) }, { time }) { millis ->
            time += millis
            when (++sleeps) {
                1 -> time -= 5000
                3 -> deadline = 180000
            }
        }
        assertTrue(ready)
        assertEquals(180000L, time)
    }

    @Test fun noWakeForQuotaLocalBackoffRefusalOrExcessiveDelay() = runBlocking {
        for (state in listOf(MemberHealth.Cooling(120000, quotaExhausted = true),
                MemberHealth.Cooling(120000, providerDirected = false), MemberHealth.Dead,
                MemberHealth.OpenCircuit(999, 3), MemberHealth.Cooling(86_400_001))) {
            assertFalse(awaitRateWake(120000, { state }, { 0L }) { error("unexpected timer") })
        }
    }

    @Test fun stoppingCancelsSleepBeforeAnyWakeup() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var woke = false
        val timer = launch {
            woke = awaitRateWake(120000, { MemberHealth.Healthy }, { 0L }) {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        timer.cancelAndJoin()
        assertFalse(woke)
    }

    @Test fun oneDurableClaimSurvivesRestartAndPreservesLogicalRoundAndTail() = runBlocking {
        val dao = FakeChatExecutionDao()
        val first = ChatExecutionRepository(dao)
        first.savePause(pause)
        val manual = pause.copy(reason = pause.reason.afterRateResume())
        val restored = ChatExecutionRepository(dao)
        assertTrue(restored.replacePauseIfCurrent(requireNotNull(restored.pause("chat")), manual))
        assertFalse(first.replacePauseIfCurrent(pause, manual))
        val consumed = requireNotNull(ChatExecutionRepository(dao).pause("chat"))
        assertEquals(pause.copy(reason = "rate_manual_120000"), consumed)
        assertFalse(consumed.matchesRateRequest("model", "scope", "scope:projection"))
        assertEquals("rate_manual_240000", "rate_wait_240000".afterRateResume())
        assertEquals("context", "context".afterRateResume())
    }

    @Test fun staleTimersCannotResurrectAStoppedOrReplacedPause() = runBlocking {
        val repo = ChatExecutionRepository(FakeChatExecutionDao())
        repo.savePause(pause)
        assertTrue(repo.clearPauseIfOwned("chat", "run", "round"))
        assertFalse(repo.replacePauseIfCurrent(pause, pause.copy(reason = pause.reason.afterRateResume())))
        assertFalse(repo.replacePauseIfCurrent(pause, pause.copy(conditionFingerprint = "")))
        assertNull(repo.pause("chat"))
        val other = pause.copy(createdAt = 2000, reason = "rate_wait_122000")
        repo.savePause(other)
        assertFalse(repo.replacePauseIfCurrent(pause, pause.copy(reason = pause.reason.afterRateResume())))
        assertEquals(other, repo.pause("chat"))
    }
}
