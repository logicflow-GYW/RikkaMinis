package com.rikkaminis.app.workspace

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Actual B runner/store/document + actual coordinator; only time/provider and I/O failure are fake. */
@OptIn(ExperimentalCoroutinesApi::class)
class MemoryMaintenanceCoordinatorTest {
    @get:Rule val tmp = TemporaryFolder()
    private val epoch = 1_788_393_600_000L
    private val name = "2026-09-01.md"
    private inner class Fixture(val scope: TestScope, entries: Int = 25, count: Int = 1,
                                initial: MemoryMaintenanceModel.State = MemoryMaintenanceModel.State(
                                    aiEnabled = true, primaryEntryId = "p", callsDay = "2026-09-03"),
                                failWrites: Int = 0,
    ) {
        val dir = tmp.newFolder()
        val memory = File(dir, "memory").apply { mkdirs() }
        val state = File(dir, "state.json")
        var calls = 0
        var failuresLeft = failWrites
        var config = MemoryMaintenanceModel.Configuration(true, "p", listOf("q", "r", "s", "t", "u"), 0, 0)
        var response: suspend () -> MemoryMaintenanceRunner.ModelOutcome = {
            MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }
        lateinit var coordinator: MemoryMaintenanceCoordinator
        val runner: MemoryMaintenanceRunner
        fun now() = epoch + scope.testScheduler.currentTime
        init {
            repeat(count) { index -> File(memory, "2026-09-${(index + 1).toString().padStart(2, '0')}.md").writeText(
                (1..entries).joinToString("\n") { "<!-- 2026-09-01 10:00:00 -->\n## 完成$it\n用户确认：规则已落地，必须遵守。" }
            ) }
            state.writeText(MemoryMaintenanceStore.encode(initial))
            runner = MemoryMaintenanceRunner(memory, state, { _, _, _ ->
                calls++
                coordinator.refreshProgress() // same checkpoint as real Host, after durable debit
                response()
            }, ::now, { setOf("p", "q", "r", "s", "t", "u") }, atomicWrite = { f, text ->
                if (f.name == "MEMORY-ROLLUP.md" && failuresLeft-- > 0) throw IOException("fixture local disk fault")
                MemoryMaintenanceFileOps.replace(f, text)
            }, liveConfiguration = { config }, liveConsentEnabled = { config.enabled })
            coordinator = rebuild()
        }
        fun rebuild() = MemoryMaintenanceCoordinator(scope.backgroundScope, runner, {
            val s = runner.loadState()
            runner.saveState(MemoryMaintenanceStore.ModelConfig(config.primaryEntryId, config.fallbackEntryIds)
                .toState(s).copy(aiEnabled = config.enabled, consentRevision = config.consentRevision,
                    routeRevision = config.routeRevision))
        }, { File(memory, "MEMORY-ROLLUP.md").takeIf { it.isFile }?.readText()?.let {
            MemoryRuleProjection.project(it, 12 * 1024)
        } }, { setOf("p", "q", "r", "s", "t", "u") }, ::now)
        fun foreground() { coordinator.setForeground(true); scope.runCurrent() }
    }

    @Test fun coalescedSignalsAndManualShareOnePurchaseAndLiveCollector() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.response = { release.await(); MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        val phases = mutableListOf<String>()
        backgroundScope.launch { f.coordinator.snapshots.collect { phases.add(it.maintenance.phase) } }
        f.foreground()
        repeat(30) { f.coordinator.signal() }
        val manual = async { f.coordinator.runManual() }
        runCurrent()
        assertEquals(1, f.calls)
        assertTrue(phases.contains("calling"))
        release.complete(Unit); runCurrent()
        val joined = manual.await()
        assertEquals("checked_no_rules", joined.status)
        assertEquals(1, joined.modelCalls) // the SAME in-flight outcome, not a second no-op manual cycle
        assertEquals(1, f.calls)
        assertEquals(1, f.runner.loadState().callsToday)
        assertEquals(5, f.coordinator.snapshots.value.maintenance.fallbackCount)
    }

    @Test fun foregroundTimerFiresWithoutNavigation() = runTest {
        val f = Fixture(this, entries = 1)
        f.foreground()
        assertEquals(0, f.calls)
        advanceTimeBy(24 * 60 * 60_000L - 1); runCurrent()
        assertEquals(0, f.calls)
        advanceTimeBy(1); runCurrent()
        assertEquals(1, f.calls)
    }

    @Test fun backgroundCannotStartAndResumeReobservesDue() = runTest {
        val f = Fixture(this)
        runCurrent()
        val manual = async { f.coordinator.runManual() }; runCurrent()
        assertEquals("queued", manual.await().status)
        assertEquals(0, f.calls)
        f.foreground()
        assertEquals(1, f.calls)
    }

    @Test fun noNextBatchAfterBackgroundingInFlight() = runTest {
        val f = Fixture(this, entries = 200, count = 2)
        val release = CompletableDeferred<Unit>()
        f.response = { release.await(); MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        f.foreground()
        f.coordinator.setForeground(false)
        release.complete(Unit); runCurrent()
        assertEquals(1, f.calls)
        assertEquals(1, f.runner.snapshot().pendingCount)
    }

    @Test fun backoffRearmsAndNoBusyLoopOnParkedFailure() = runTest {
        val f = Fixture(this)
        f.response = { MemoryMaintenanceRunner.ModelOutcome.Failed("503", "fixture") }
        f.foreground()
        assertEquals(3, f.calls)
        advanceTimeBy(299_999); runCurrent(); assertEquals(3, f.calls)
        advanceTimeBy(1); runCurrent(); assertEquals(6, f.calls)
        advanceTimeBy(900_000); runCurrent(); assertEquals(9, f.calls)
        repeat(4) { f.coordinator.signal(); runCurrent() }
        assertEquals(9, f.calls)
    }

    @Test fun midnightResetsBudgetAndRearmsTheDueBatch() = runTest {
        val f = Fixture(this, initial = MemoryMaintenanceModel.State(aiEnabled = true,
            primaryEntryId = "p", callsToday = 24, callsDay = "2026-09-03"))
        // Calendar-local day is authoritative, not hardcoded in the fixture.
        f.runner.saveState(f.runner.loadState().copy(callsDay = java.text.SimpleDateFormat("yyyy-MM-dd").format(java.util.Date(f.now()))))
        f.foreground(); assertEquals(0, f.calls)
        val midnight = MemoryMaintenanceCoordinator.nextMidnight(f.now())
        advanceTimeBy(midnight - f.now()); runCurrent()
        assertEquals(1, f.calls)
        assertEquals(1, f.runner.loadState().callsToday)
    }

    @Test fun configurationSignalReschedulesWaitingModel() = runTest {
        val f = Fixture(this)
        f.config = f.config.copy(primaryEntryId = "missing")
        f.foreground(); assertEquals(0, f.calls)
        f.config = f.config.copy(primaryEntryId = "p", routeRevision = 1)
        f.coordinator.signal(); runCurrent()
        assertEquals(1, f.calls)
    }

    @Test fun cancelledManualWaiterDoesNotCancelPaidAnswer() = runTest {
        val f = Fixture(this, entries = 1)
        f.foreground()
        val release = CompletableDeferred<Unit>()
        f.response = { release.await(); MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        val caller = async { f.coordinator.runManual() }; runCurrent()
        assertEquals(1, f.calls)
        caller.cancelAndJoin()
        release.complete(Unit); runCurrent()
        assertEquals(1, f.runner.loadState().callsToday)
        assertEquals("checked_no_rules", f.runner.loadState().lastStatus)
    }

    @Test fun receiptRecoveryAtDueTimeIsLocalAcrossTwoWriteFailures() = runTest {
        val f = Fixture(this, failWrites = 2)
        f.foreground()
        assertEquals(1, f.calls)
        assertEquals("publish_pending", f.runner.loadState().phase)
        advanceTimeBy(300_000); runCurrent()
        assertEquals("publish_pending", f.runner.loadState().phase)
        advanceTimeBy(900_000); runCurrent()
        assertEquals("checked_no_rules", f.runner.loadState().lastStatus)
        assertEquals(1, f.calls)
        assertEquals(1, f.runner.loadState().callsToday)
    }

    @Test fun twoBatchCapPersistsYieldAndRestartsRespectIt() = runTest {
        // Exactly 200 entries/source forces one source/batch. Third source remains for next opportunity.
        val f = Fixture(this, entries = 200, count = 3)
        // Make all three past (default test epoch may be earlier than the third).
        File(f.memory, "2026-09-03.md").renameTo(File(f.memory, "2026-08-31.md"))
        f.foreground()
        assertEquals(2, f.calls)
        assertEquals("yielded", f.runner.loadState().phase)
        assertTrue(f.runner.loadState().nextAttemptAtMs > f.now())
        f.coordinator.signal(); runCurrent(); assertEquals(2, f.calls)
        advanceTimeBy(60_000); runCurrent(); assertEquals(3, f.calls)
    }

    @Test fun softWindowDoesNotThrowAwayReceivedAnswerOrBuyNextBatch() = runTest {
        val f = Fixture(this, entries = 200, count = 2)
        f.response = { delay(240_001); MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        f.foreground()
        advanceTimeBy(240_001); runCurrent()
        assertEquals(1, f.calls)
        assertEquals(1, MemoryRollupDocument.parse(File(f.memory, "MEMORY-ROLLUP.md").readText()).commits.size)
        assertEquals("yielded", f.runner.loadState().phase)
    }

    @Test fun offThenOnRevisionRejectsLateAnswer() = runTest {
        val f = Fixture(this)
        val release = CompletableDeferred<Unit>()
        f.response = { release.await(); MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        f.foreground()
        f.config = f.config.copy(enabled = false, consentRevision = 1)
        f.coordinator.signal()
        f.config = f.config.copy(enabled = true, consentRevision = 2)
        f.coordinator.signal()
        release.complete(Unit); runCurrent()
        assertEquals(1, f.calls)
        assertFalse(File(f.memory, "MEMORY-ROLLUP.md").exists())
        assertEquals(1, f.runner.snapshot().blockedCount)
    }

    @Test fun manualCannotAuthoriseOutboundWhenConsentOff() = runTest {
        val f = Fixture(this)
        f.config = f.config.copy(enabled = false)
        f.foreground()
        val result = async { f.coordinator.runManual() }; runCurrent()
        assertEquals("disabled", result.await().status)
        assertEquals(0, f.calls)
        assertFalse(f.runner.loadState().aiEnabled)
    }

    @Test fun corruptStateStaysUnknownAndDoesNotRunOrHeal() = runTest {
        val f = Fixture(this)
        f.state.writeText("{broken")
        val before = f.state.readText()
        f.foreground()
        assertEquals(0, f.calls)
        assertEquals("unknown", f.coordinator.snapshots.value.status)
        assertEquals("corrupt", f.coordinator.snapshots.value.maintenance.storageHealth)
        assertEquals(before, f.state.readText())
    }

    @Test fun registrationPersistsVersionsAndDueOriginEvenWhileBackgrounded() = runTest {
        val f = Fixture(this, entries = 1)
        runCurrent()
        assertEquals(0, f.calls)
        val state = f.runner.loadState()
        assertEquals(f.now(), state.pendingSinceMs)
        assertEquals(MemoryMaintenanceModel.hashOf(File(f.memory, name).readBytes()),
            state.sourceFor(name)!!.observedHash)
        assertEquals(f.now() + 86_400_000L, f.coordinator.snapshots.value.maintenance.nextDueAtMs)
        // Construct a new owner after a simulated process lifetime, using the SAME state.
        f.coordinator.setForeground(false); runCurrent()
        advanceTimeBy(300_000); runCurrent()
        val rebuilt = f.rebuild()
        rebuilt.setForeground(true); runCurrent()
        assertEquals(state.pendingSinceMs, f.runner.loadState().pendingSinceMs)
        assertEquals(0, f.calls)
    }

    @Test fun paidUnknownHasNoRetryTimerOrAutomaticRepurchase() = runTest {
        val f = Fixture(this)
        f.response = { throw IOException("fixture transport outcome uncertain") }
        f.foreground()
        assertEquals(1, f.calls)
        assertEquals("outcome_unknown", f.runner.snapshot().sources.single().disposition)
        repeat(5) { f.coordinator.signal(); runCurrent() }
        assertEquals(1, f.calls)
        assertEquals(MemoryMaintenanceCoordinator.nextMidnight(f.now()), f.coordinator.snapshots.value.nextWakeAtMs)
    }

    @Test fun changedClockSignalRecalculatesMidnightAndBudget() = runTest {
        val f = Fixture(this, entries = 1)
        f.foreground()
        val before = f.coordinator.snapshots.value.nextWakeAtMs
        advanceTimeBy(1_000); runCurrent()
        f.coordinator.signal(); runCurrent()
        assertNotNull(before)
        assertTrue(f.coordinator.snapshots.value.nextWakeAtMs!! > f.now())
        assertEquals(0, f.calls)
    }

    @Test fun readOnlySnapshotCarriesSameProjectionAndNoRawSensitiveDetails() = runTest {
        val f = Fixture(this, entries = 1)
        f.runner.saveState(f.runner.loadState().copy(lastError = "SECRET raw provider quote https://x/?key=TOKEN"))
        File(f.memory, "MEMORY-ROLLUP.md").writeText("## Rollup 2026-08-01\n- retained rule\n")
        f.coordinator.refreshProgress()
        val before = f.state.readBytes()
        val s = f.coordinator.snapshots.value
        val text = s.toJson().toString()
        assertEquals(1, s.hot!!.count)
        assertEquals(0, s.hot.omitted)
        assertEquals("unknown", s.semanticIndexHealth)
        assertFalse(text.contains("SECRET")); assertFalse(text.contains("TOKEN")); assertFalse(text.contains("quote"))
        repeat(5) { s.toJson() }
        assertArrayEquals(before, f.state.readBytes())
        assertEquals(0, f.calls)
    }
}
