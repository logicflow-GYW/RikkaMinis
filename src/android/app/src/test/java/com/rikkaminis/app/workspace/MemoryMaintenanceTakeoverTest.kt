package com.rikkaminis.app.workspace

import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Independent takeover: real runner, receipts, document and coordinator; provider/time only are fake. */
@OptIn(ExperimentalCoroutinesApi::class)
class MemoryMaintenanceTakeoverTest {
    @get:Rule val tmp = TemporaryFolder()
    private val epoch = 1_796_486_400_000L // 2026-12-06: the real failed log is past
    private val name = "2026-12-04.md"
    private val config = MemoryMaintenanceModel.Configuration(true, "p", emptyList(), 3, 4)
    private inner class Case(val entries: Int = 25, val real: Boolean = false) {
        val root = tmp.newFolder()
        val mem = File(root, "memory").apply { mkdirs() }
        val state = File(root, "state.json")
        var now = epoch
        var calls = 0
        var response: suspend (String) -> MemoryMaintenanceRunner.ModelOutcome = {
            MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }
        val text = if (real) File(System.getProperty("takeover.realLog")).readText() else
            (0 until entries).joinToString("\n\n") {
                "<!-- 2026-12-04 10:00:00 -->\n## 已完成 $it\n用户确认：第${it}条规则必须遵守。"
            }
        val hash = MemoryMaintenanceModel.hashOf(text)
        val total = MemoryRollupEngine.distillableEntries(MemoryRollupEngine.extractEntries(text)).size
        val observation = MemoryMaintenanceModel.SourceObservation(name, hash, text.toByteArray().size.toLong(), total, text)
        init { File(mem, name).writeText(text); save() }
        fun base() = MemoryMaintenanceModel.State(aiEnabled = true, primaryEntryId = "p",
            consentRevision = 3, routeRevision = 4,
            callsDay = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(epoch)),
            pendingSinceMs = epoch - 86_400_000L)
        fun save(s: MemoryMaintenanceModel.State = base()) { state.writeText(MemoryMaintenanceStore.encode(s)) }
        fun split(from: Int = 0, size: Int = 8) = MemoryMaintenanceModel.advanceShard(base(), name, hash, from, total, size)
        fun claim(id: String = "old-answer") = MemoryMaintenanceModel.formClaim(
            MemoryMaintenanceModel.Pending(listOf(observation), total, observation.bytes, true),
            base(), "p", epoch - 1000)!!.copy(attemptId = id)
        fun receipts() = MemoryMaintenanceReceiptStore(File(root, MemoryMaintenanceReceiptStore.DIRECTORY))
        fun runner(write: (File, String) -> Unit = MemoryMaintenanceFileOps::replace,
                   live: () -> MemoryMaintenanceModel.Configuration = { config }) = MemoryMaintenanceRunner(
            mem, state, { _, _, user -> calls++; response(user) }, { now }, { setOf("p") },
            atomicWrite = write, liveConfiguration = live, liveConsentEnabled = { live().enabled })
    }

    @Test fun upgradeWithAnOPENOldTruncatedReceiptCannotReblockTheReleasedSource() = runBlocking {
        val c = Case()
        val old = c.claim().copy(consentRevision = 1, routeRevision = 1)
        c.save(c.base().copy(callsToday = 1, parkedHashes = mapOf(name to c.hash),
            parked = listOf(MemoryMaintenanceModel.Parked(name, c.hash, "output_ceiling: cut", policyVersion = 2)),
            sources = listOf(MemoryMaintenanceModel.SourceState(name, observedHash = c.hash,
                versionHash = c.hash, disposition = "invalid_output", attemptId = old.attemptId))))
        c.receipts().save(MemoryMaintenanceReceiptStore.Receipt(old,
            MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true), policyVersion = 2))
        val r = c.runner()
        repeat(7) { r.runOnce(); c.now += 60_001 }
        assertTrue("old invalid receipt must not win over the new split", File(c.mem, "MEMORY-ROLLUP.md").isFile)
        assertEquals(4, c.calls)
        assertEquals(5, r.loadState().callsToday) // retain historical debit; don't call it a new payment
        assertEquals("checked_no_rules", r.loadState().sourceFor(name)!!.disposition)
    }

    @Test fun retainedTERMINALTruncationRecoversTheAlreadyPoisonedDeviceShape() = runBlocking {
        val c = Case()
        val old = c.claim().copy(consentRevision = 1, routeRevision = 1)
        val reason = "configuration/consent revision changed while the batch ran"
        c.save(c.base().copy(callsToday = 1, parkedHashes = mapOf(name to c.hash),
            parked = listOf(MemoryMaintenanceModel.Parked(name, c.hash, reason, policyVersion = 3)),
            sources = listOf(MemoryMaintenanceModel.SourceState(name, observedHash = c.hash,
                versionHash = c.hash, disposition = "blocked", attemptId = old.attemptId, reasons = listOf(reason)))))
        c.receipts().save(MemoryMaintenanceReceiptStore.Receipt(old,
            MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true), terminal = true, policyVersion = 2))
        val r = c.runner()
        repeat(7) { r.runOnce(); c.now += 60_001 }
        assertEquals("only the obsolete truncated answer is retired, not a valid fence bypass", 4, c.calls)
        assertEquals("checked_no_rules", r.loadState().sourceFor(name)!!.disposition)
    }

    @Test fun aValidOldAnswerStillCannotPublishAcrossAConfigurationFence() = runBlocking {
        val c = Case()
        val old = c.claim().copy(consentRevision = 1)
        c.save(c.base().copy(callsToday = 1))
        c.receipts().save(MemoryMaintenanceReceiptStore.Receipt(old,
            MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}"), policyVersion = 2))
        val r = c.runner()
        repeat(4) { r.runOnce() }
        assertEquals(0, c.calls)
        assertFalse(File(c.mem, "MEMORY-ROLLUP.md").exists())
        assertEquals("blocked", r.loadState().sourceFor(name)!!.disposition)
    }

    @Test fun aTerminalVALIDFencedAnswerDoesNotBecomeAReleaseWitness() = runBlocking {
        val c = Case()
        val old = c.claim().copy(consentRevision = 1)
        val reason = "configuration/consent revision changed while the batch ran"
        c.save(c.base().copy(callsToday = 1, parkedHashes = mapOf(name to c.hash),
            parked = listOf(MemoryMaintenanceModel.Parked(name, c.hash, reason)),
            sources = listOf(MemoryMaintenanceModel.SourceState(name, observedHash = c.hash,
                versionHash = c.hash, disposition = "blocked", attemptId = old.attemptId))))
        c.receipts().save(MemoryMaintenanceReceiptStore.Receipt(old,
            MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}"), terminal = true, policyVersion = 2))
        val r = c.runner()
        repeat(4) { r.runOnce() }
        assertEquals("only proven TRUNCATED answers authorize a new split", 0, c.calls)
        assertFalse(File(c.mem, "MEMORY-ROLLUP.md").exists())
    }

    @Test fun aShardUnknownOutcomeIsNeverPurchasedAgain() = runBlocking {
        val c = Case()
        c.save(c.split())
        c.response = { throw IOException("transport result unknown") }
        val r = c.runner()
        repeat(4) { r.runOnce() }
        assertEquals("shard progress cannot outrank paid-unknown safety", 1, c.calls)
        assertEquals("outcome_unknown", r.loadState().sourceFor(name)!!.disposition)
    }

    @Test fun aShardInvalidAnswerIsNeverPurchasedAgain() = runBlocking {
        val c = Case()
        c.save(c.split())
        c.response = { MemoryMaintenanceRunner.ModelOutcome.Answer("not JSON") }
        val r = c.runner()
        repeat(4) { r.runOnce() }
        assertEquals("a split is not permission to re-buy a decided invalid answer", 1, c.calls)
    }

    @Test fun shardBackoffIsNotBypassedByDirectRunOnce() = runBlocking {
        val c = Case()
        c.save(c.split())
        c.response = { MemoryMaintenanceRunner.ModelOutcome.Failed("503", "temporary") }
        val r = c.runner()
        r.runOnce()
        val spent = c.calls
        r.runOnce()
        assertEquals("a shard can skip accumulation, NOT retry backoff", spent, c.calls)
    }

    @Test fun shardBudgetExhaustionStaysBudgetNotAFreshFailure() = runBlocking {
        val c = Case()
        c.save(c.split().copy(callsToday = 24))
        val result = c.runner().runOnce()
        assertEquals(0, c.calls)
        assertEquals("budget-exhausted", result.status)
    }

    @Test fun recuttingASecondShardHalvesItsSizeWithoutRewindingPaidProgress() = runBlocking {
        val c = Case()
        c.save(c.split(from = 8))
        c.response = { MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true) }
        val r = c.runner()
        r.runOnce()
        val p = r.loadState().shards.getValue(name)
        assertEquals("do not buy already committed entries 0..7 again", 8, p.nextEntry)
        assertEquals("adaptive halving must be in the RUNNER, not only its utility test", 4, p.perShard)
    }

    @Test fun singleEntryShardTruncationStopsRatherThanRestartingTheWholeLog() = runBlocking {
        val c = Case()
        c.save(c.split(from = 8, size = 1))
        c.response = { MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true) }
        val r = c.runner()
        repeat(4) { r.runOnce(); c.now += 60_001 }
        assertEquals("the indivisible slice is a real limit", 1, c.calls)
    }

    @Test fun reducedShardSizeSurvivesASuccessfulCommitAndRestart() = runBlocking {
        val c = Case()
        c.save(c.split(from = 8, size = 2))
        c.runner().runOnce()
        val after = c.runner().loadState().shards.getValue(name)
        assertEquals(10, after.nextEntry)
        assertEquals("a success must not restore the known-too-large default 8", 2, after.perShard)
    }

    @Test fun shardValidatorRejectsEvidenceOutsideTheActuallySentSlice() = runBlocking {
        val c = Case()
        c.save(c.split())
        c.response = { user ->
            assertFalse(user.contains("第24条规则"))
            MemoryMaintenanceRunner.ModelOutcome.Answer(
                """{"rules":[{"text":"a rule the model did not see","sources":["$name"],"quote":"第24条规则必须遵守"}]}""")
        }
        val r = c.runner()
        r.runOnce()
        assertFalse("validating against the full log falsely attributes evidence to this shard",
            File(c.mem, "MEMORY-ROLLUP.md").exists())
        assertEquals("invalid_output", r.loadState().sourceFor(name)!!.disposition)
    }

    @Test fun anOldTerminalReceiptCannotReleaseANewerUnknownShardAttempt() = runBlocking {
        val c = Case()
        val old = c.claim().copy(consentRevision = 1)
        val reason = "outcome_unknown: new shard transport lost"
        c.save(c.split(from = 8).copy(callsToday = 2, parkedHashes = mapOf(name to c.hash),
            parked = listOf(MemoryMaintenanceModel.Parked(name, c.hash, reason)),
            sources = listOf(MemoryMaintenanceModel.SourceState(name, observedHash = c.hash,
                versionHash = c.hash, disposition = "outcome_unknown", attemptId = "new-shard"))))
        c.receipts().save(MemoryMaintenanceReceiptStore.Receipt(old,
            MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true), terminal = true, policyVersion = 2))
        val r = c.runner()
        repeat(4) { r.runOnce() }
        assertEquals(0, c.calls)
        assertEquals("outcome_unknown", r.loadState().sourceFor(name)!!.disposition)
        assertEquals(2, r.loadState().callsToday)
    }

    @Test fun anotherPendingLogCannotDragAParkedShardIntoItsPurchase() = runBlocking {
        val c = Case()
        val reason = "outcome_unknown: previous shard lost"
        c.save(c.split().copy(parkedHashes = mapOf(name to c.hash),
            parked = listOf(MemoryMaintenanceModel.Parked(name, c.hash, reason)),
            sources = listOf(MemoryMaintenanceModel.SourceState(name, observedHash = c.hash,
                versionHash = c.hash, disposition = "outcome_unknown"))))
        File(c.mem, "2026-12-03.md").writeText(c.text)
        var sent = ""
        c.response = { user -> sent = user; MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        c.runner().runOnce()
        assertEquals(1, c.calls)
        assertFalse("only the unparked source may be sent", sent.contains(name))
    }

    @Test fun currentSliceEvidencePassesAndKeepsWholeSourceCoveragePending() = runBlocking {
        val c = Case()
        c.save(c.split(from = 8, size = 4))
        c.response = { user ->
            assertTrue(user.contains("第8条规则"))
            assertFalse(user.contains("第12条规则"))
            MemoryMaintenanceRunner.ModelOutcome.Answer(
                """{"rules":[{"text":"a valid current-slice rule","sources":["$name"],"quote":"第8条规则必须遵守"}]}""")
        }
        val r = c.runner()
        val o = r.runOnce()
        assertEquals(1, o.publishedRules)
        val raw = File(c.mem, "MEMORY-ROLLUP.md").readText()
        assertFalse(MemoryRollupDocument.versionDecision(raw, name, c.hash).complete)
        assertEquals(12, r.loadState().shards.getValue(name).nextEntry)
    }

    @Test fun everyAdaptiveCutMakesProgressAndEventuallyFinishesWithASmallerModelLimit() = runBlocking {
        val c = Case()
        c.save(c.split())
        c.response = { user ->
            if (Regex("<!--").findAll(user).count() > 2) MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true)
            else MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }
        val r = c.runner()
        repeat(20) { r.runOnce(); c.now += 60_001 }
        assertEquals("2 cut calls + 13 slices", 15, c.calls)
        assertTrue(MemoryRollupDocument.versionDecision(File(c.mem, "MEMORY-ROLLUP.md").readText(), name, c.hash).complete)
    }

    @Test fun anEarlierPartialShardCannotBecomeWholeSourceCoverageAtTheLastSlice() = runBlocking {
        val c = Case(entries = 10)
        c.save(c.split())
        c.response = {
            if (c.calls == 1) MemoryMaintenanceRunner.ModelOutcome.Answer(
                """{"rules":[{"text":"verified rule","sources":["$name"],"quote":"第0条规则必须遵守"},{"text":"bad rule","sources":["$name"],"quote":"not present anywhere"}]}""")
            else MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }
        val r = c.runner()
        r.runOnce(); r.runOnce()
        val raw = File(c.mem, "MEMORY-ROLLUP.md").readText()
        assertFalse("a later clean slice cannot erase an earlier rejected rule",
            MemoryRollupDocument.versionDecision(raw, name, c.hash).complete)
        assertFalse(MemoryRollupDocument.parse(raw).ledgerDates.contains("2026-12-04"))
        assertEquals("partial", r.loadState().sourceFor(name)!!.disposition)
    }

    @Test fun provenBatchCoverageIsNotMistakenForAnEmptyLegacyHeading() {
        for (accepted in listOf(0, 1)) {
            val commit = MemoryRollupDocument.VersionCommit("done-$accepted", 1, epoch,
                mapOf(name to "h"), if (accepted == 0) "checked_no_rules" else "published", acceptedCount = accepted)
            val raw = MemoryRollupDocument.withCommit("", commit,
                if (accepted == 0) "" else "## Rollup batch-done\n\n- actual rule")
            assertTrue("a verified batch is not an unprocessed legacy date",
                MemoryMaintenanceModel.ledgerDatesWithoutRules(raw).isEmpty())
        }
    }

    @Test fun coordinatorContinuesAfterTruncationWithoutNavigationOrAnotherSignal() = runTest {
        val c = Case()
        val r = c.runner()
        c.response = { if (c.calls == 1) MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true)
            else MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        val owner = MemoryMaintenanceCoordinator(backgroundScope, r, {}, { null }, { setOf("p") }, { c.now })
        owner.setForeground(true)
        runCurrent()
        assertEquals(1, c.calls)
        repeat(5) { c.now += 60_001; advanceTimeBy(60_001); runCurrent() }
        assertEquals("a foreground opportunity must finish all four slices, not wait until midnight", 5, c.calls)
        assertEquals("checked_no_rules", r.loadState().sourceFor(name)!!.disposition)
    }

    @Test fun aSmallShardSnapshotIsDueNowInsteadOfWaitingAnotherDay() {
        val c = Case(entries = 2)
        c.save(c.split().copy(pendingSinceMs = c.now))
        assertEquals(c.now, c.runner().snapshot().nextDueAtMs)
    }

    @Test fun realLogAndOldReceiptReplayFinishesWithoutTouchingOriginals() = runBlocking {
        val path = System.getProperty("takeover.realLog") ?: return@runBlocking // local-only corpus, no CI dependency
        assertTrue(File(path).isFile)
        val c = Case(real = true)
        val old = c.claim().copy(consentRevision = 0, routeRevision = 0)
        c.save(c.base().copy(callsToday = 1, parkedHashes = mapOf(name to c.hash),
            parked = listOf(MemoryMaintenanceModel.Parked(name, c.hash, "output_ceiling: cut", policyVersion = 2)),
            sources = listOf(MemoryMaintenanceModel.SourceState(name, observedHash = c.hash,
                versionHash = c.hash, disposition = "invalid_output", attemptId = old.attemptId))))
        c.receipts().save(MemoryMaintenanceReceiptStore.Receipt(old,
            MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true), policyVersion = 2))
        val r = c.runner()
        repeat(10) { r.runOnce(); c.now += 60_001 }
        assertEquals(4, c.calls)
        val commits = MemoryRollupDocument.parse(File(c.mem, "MEMORY-ROLLUP.md").readText()).commits
        assertEquals(4, commits.size)
        assertEquals(c.total, commits.last().shardTo)
        assertTrue(MemoryRollupDocument.versionDecision(File(c.mem, "MEMORY-ROLLUP.md").readText(), name, c.hash).complete)
        println("REAL_REPLAY bytes=${c.text.toByteArray().size} entries=${c.total} calls=${c.calls} commits=${commits.size} finalTo=${commits.last().shardTo}")
    }
}
