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

    /** The ledger, not an invented attempt-id match, proves entries 0..15 were paid. */
    private fun advanced(c: Case, earlierRejected: Boolean = false): MemoryMaintenanceModel.State {
        val first = MemoryRollupDocument.VersionCommit("shard-0-8", 12, epoch - 2000,
            mapOf(name to c.hash), if (earlierRejected) "partial" else "published", 23,
            if (earlierRejected) 4 else 0, if (earlierRejected) listOf("missing_source_evidence") else emptyList(),
            shardSource = name, shardFrom = 0, shardTo = 8, shardTotal = c.total)
        val second = first.copy(attemptId = "shard-8-16", generation = 13, committedAtMs = epoch - 1000,
            disposition = "published", acceptedCount = 18, rejectedCount = 0, reasons = emptyList(),
            shardFrom = 8, shardTo = 16)
        val raw = MemoryRollupDocument.withCommit(MemoryRollupDocument.withCommit("", first,
            "## Rollup batch-first\n\n- Existing first-slice rule.\n"), second,
            "## Rollup batch-second\n\n- Existing second-slice rule.\n")
        File(c.mem, "MEMORY-ROLLUP.md").writeText(raw)
        return MemoryMaintenanceModel.afterCommit(c.base(), second).copy(callsToday = 1)
    }

    private fun oldCut(c: Case, id: String = "whole-source-old", terminal: Boolean = false,
                       truncated: Boolean = true, policy: Int = 2) = MemoryMaintenanceReceiptStore.Receipt(
        c.claim(id).copy(generation = 11, consentRevision = 1, routeRevision = 1),
        MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}", truncated = truncated,
            usageLedger = "attempted_or_unknown"), terminal = terminal, policyVersion = policy)

    @Test fun reconcileOldCutAfterShard16RetiresWithoutRewindingPaidEntries() = runBlocking {
        val real = System.getProperty("takeover.realLog") != null
        val c = Case(entries = 31, real = real)
        assertEquals(31, c.total)
        if (real) assertEquals("89ec1e6db0c5adec64d103d1fb7b3189c65c923d8dba01eb4febdd0ba84e8768", c.hash)
        c.save(advanced(c))
        val receipt = oldCut(c)
        assertNotEquals("shard-8-16", receipt.claim.attemptId)
        c.receipts().save(receipt)
        val r = c.runner()
        val before = r.loadState()
        assertEquals(16, before.shards.getValue(name).nextEntry)
        assertEquals("shard-8-16", before.sourceFor(name)!!.attemptId)
        val result = r.runOnce()
        val after = r.loadState()
        val snap = r.snapshot()
        val commits = MemoryRollupDocument.parse(File(c.mem, "MEMORY-ROLLUP.md").readText()).commits
        println("RECONCILE16 real=$real hash=${c.hash} calls=${c.calls} outcome=${result.status} " +
            "park=${after.parkedHashes.containsKey(name)} source=${after.sourceFor(name)?.disposition} " +
            "pending=${snap.pendingCount} blocked=${snap.blockedCount} offset=${after.shards[name]?.nextEntry} " +
            "commits=${commits.size} generation=${after.generation} due=${snap.nextDueAtMs} " +
            "receiptTerminal=${c.receipts().load(receipt.claim.attemptId)?.terminal}")
        assertEquals("only the unprocessed 16..23 slice is sent", 1, c.calls)
        assertEquals(24, after.shards.getValue(name).nextEntry)
        assertEquals(3, commits.size)
        assertEquals(listOf(0, 8, 16), commits.map { it.shardFrom })
        assertEquals(1, snap.pendingCount)
        assertEquals(0, snap.blockedCount)
        assertEquals(c.now, snap.nextDueAtMs)
    }

    @Test fun reconcileLedgerPartialWithoutStateOffsetDoesNotRebuyTheWholeSource() = runBlocking {
        val c = Case(entries = 31)
        c.save(advanced(c).copy(shards = emptyMap()))
        var sent = ""
        c.response = { user -> sent = user; MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        val r = c.runner()
        r.runOnce()
        val commits = MemoryRollupDocument.parse(File(c.mem, "MEMORY-ROLLUP.md").readText()).commits
        println("MISSING_OFFSET calls=${c.calls} from=${commits.last().shardFrom} " +
            "to=${commits.last().shardTo} total=${commits.last().shardTotal} offset=${r.loadState().shards[name]?.nextEntry}")
        assertEquals(1, c.calls)
        assertFalse("ledger already paid for entries 0..15", sent.contains("第0条规则"))
        assertTrue(sent.contains("第16条规则"))
        assertFalse(sent.contains("第24条规则"))
        assertEquals(16, commits.last().shardFrom)
        assertEquals(24, commits.last().shardTo)
        assertEquals(24, r.loadState().shards.getValue(name).nextEntry)
    }

    private fun poisoned(c: Case, reason: String = "configuration/consent revision changed while the batch ran",
                         disposition: String = "blocked") = advanced(c).let { s -> s.copy(
        parkedHashes = mapOf(name to c.hash),
        parked = listOf(MemoryMaintenanceModel.Parked(name, c.hash, reason)),
        sources = s.sources.map { it.copy(disposition = disposition, reasons = listOf(reason)) }) }

    @Test fun reconcileMultipleOldCutsAndTerminalWitnessesAreLocalAndIdempotent() = runBlocking {
        val c = Case(entries = 31)
        c.save(poisoned(c).copy(callsToday = 24))
        c.receipts().save(oldCut(c, "old-a"))
        c.receipts().save(oldCut(c, "old-b", terminal = true))
        val r = c.runner()
        val raw = File(c.mem, "MEMORY-ROLLUP.md").readText()
        repeat(3) { assertEquals("budget-exhausted", r.runOnce().status) }
        assertEquals(0, c.calls)
        assertEquals(24, r.loadState().callsToday)
        assertEquals(16, r.loadState().shards.getValue(name).nextEntry)
        assertTrue(r.loadState().parkedHashes.isEmpty())
        assertTrue(c.receipts().retainedReceipts().all { it.terminal })
        assertEquals(listOf("attempted_or_unknown"), c.receipts().retainedReceipts().map { it.answer.usageLedger }.distinct())
        assertEquals(raw, File(c.mem, "MEMORY-ROLLUP.md").readText())
        assertEquals(1, r.snapshot().pendingCount)
        assertEquals(0, r.snapshot().blockedCount)
    }

    @Test fun reconcileDoesNotReleaseValidCurrentPolicyShardOrUnknownReceipts() = runBlocking {
        for (variant in listOf("valid", "current-policy", "shard", "unknown", "auth-park", "newer-claim")) {
            val c = Case(entries = 31)
            var state = poisoned(c)
            var receipt = oldCut(c, terminal = true)
            when (variant) {
                "valid" -> receipt = oldCut(c, terminal = true, truncated = false)
                "current-policy" -> receipt = oldCut(c, terminal = true, policy = 3)
                "shard" -> receipt = receipt.copy(claim = receipt.claim.copy(shardSource = name,
                    shardFrom = 0, shardTo = 8, shardTotal = 31))
                "unknown" -> state = poisoned(c, "outcome_unknown: a newer paid shard was interrupted", "outcome_unknown")
                "auth-park" -> state = poisoned(c, "401: revoked credential")
                "newer-claim" -> state = state.copy(claim = c.claim("paid-newer-shard").copy(
                    generation = 13, attemptedEntryIds = listOf("p")))
            }
            c.save(state)
            c.receipts().save(receipt)
            val r = c.runner()
            repeat(3) { r.runOnce() }
            assertEquals("$variant must not authorize another purchase", 0, c.calls)
            assertEquals(c.hash, r.loadState().parkedHashes[name])
            assertEquals(16, r.loadState().shards.getValue(name).nextEntry)
            assertEquals(2, MemoryRollupDocument.parse(File(c.mem, "MEMORY-ROLLUP.md").readText()).commits.size)
            if (variant == "unknown") {
                assertEquals("outcome_unknown", r.loadState().sourceFor(name)!!.disposition)
                assertEquals("outcome_unknown", r.snapshot().sources.single().disposition)
            }
        }
    }

    @Test fun reconcileOldPolicyParkCannotRewindOrReleaseANewerUnknown() = runBlocking {
        for (unknown in listOf(false, true)) {
            val c = Case(entries = 31)
            c.save(poisoned(c, "output_ceiling: old policy cut", if (unknown) "outcome_unknown" else "invalid_output")
                .let { s -> s.copy(callsToday = 24, parked = s.parked.map { it.copy(policyVersion = 2) }) })
            val r = c.runner()
            r.runOnce()
            assertEquals(0, c.calls)
            assertEquals("a policy upgrade must preserve already paid 0..15", 16, r.loadState().shards.getValue(name).nextEntry)
            if (unknown) {
                assertEquals(c.hash, r.loadState().parkedHashes[name])
                assertEquals("outcome_unknown", r.loadState().sourceFor(name)!!.disposition)
            }
        }
    }

    @Test fun reconcileAnOldWholeCutCannotReleaseANewerIndivisibleShardCut() = runBlocking {
        val c = Case(entries = 31)
        val s = poisoned(c, "output_ceiling: the one-entry shard was cut", "invalid_output")
        c.save(s.copy(shards = s.shards.mapValues { it.value.copy(perShard = 1) }, callsToday = 24))
        c.receipts().save(oldCut(c))
        val r = c.runner()
        repeat(2) { r.runOnce() }
        assertEquals(0, c.calls)
        assertEquals(c.hash, r.loadState().parkedHashes[name])
        assertEquals(16, r.loadState().shards.getValue(name).nextEntry)
        assertFalse("not an obsolete answer for this newer stop decision", c.receipts().retainedReceipts().single().terminal)
    }

    @Test fun reconcileAnOpenValidAnswerStillHitsTheConfigurationFenceAfterShard16() = runBlocking {
        val c = Case(entries = 31)
        c.save(advanced(c))
        val receipt = oldCut(c, truncated = false)
        c.receipts().save(receipt)
        val r = c.runner()
        r.runOnce(); r.runOnce()
        assertEquals(0, c.calls)
        assertEquals(c.hash, r.loadState().parkedHashes[name])
        assertEquals(2, MemoryRollupDocument.parse(File(c.mem, "MEMORY-ROLLUP.md").readText()).commits.size)
    }

    @Test fun reconcileKeepsBackoffAndLiveConsentChecksAfterLocalRetirement() = runBlocking {
        for (variant in listOf("backoff", "disabled", "revision")) {
            val c = Case(entries = 31)
            c.save(poisoned(c).let { if (variant == "backoff") it.copy(nextAttemptAtMs = c.now + 500_000) else it })
            c.receipts().save(oldCut(c))
            val live = when (variant) {
                "disabled" -> config.copy(enabled = false)
                "revision" -> config.copy(routeRevision = 9)
                else -> config
            }
            val r = c.runner(live = { live })
            r.runOnce()
            assertEquals("$variant must not be bypassed by migration", 0, c.calls)
            assertEquals(1, r.loadState().callsToday)
            assertEquals(16, r.loadState().shards.getValue(name).nextEntry)
            if (variant == "backoff") assertEquals(c.now + 500_000, r.loadState().nextAttemptAtMs)
        }
    }

    @Test fun reconcilePersistsRecoveryBeforeRetiringTheReceiptAcrossEitherCrash() = runBlocking {
        for (fault in listOf("state", "receipt")) {
            val c = Case(entries = 31)
            c.save(poisoned(c).copy(callsToday = 24))
            val cut = oldCut(c)
            c.receipts().save(cut)
            var failed = false
            val writes = mutableListOf<String>()
            val r = c.runner(write = { file, text ->
                val kind = if (file == c.state) "state" else if (file.parentFile.name == MemoryMaintenanceReceiptStore.DIRECTORY) "receipt" else "document"
                writes.add(kind)
                if (!failed && kind == fault) { failed = true; throw IOException("injected $fault persistence fault") }
                MemoryMaintenanceFileOps.replace(file, text)
            })
            try { r.runOnce(); fail("persistence fault must interrupt migration") } catch (_: IOException) { }
            assertTrue(failed)
            assertEquals("state", writes.first())
            assertFalse(c.receipts().load(cut.claim.attemptId)!!.terminal)
            assertEquals(fault == "state", r.loadState().parkedHashes.containsKey(name))
            val restarted = c.runner()
            restarted.runOnce(); restarted.runOnce()
            assertEquals(0, c.calls)
            assertEquals(24, restarted.loadState().callsToday)
            assertEquals(16, restarted.loadState().shards.getValue(name).nextEntry)
            assertTrue(c.receipts().load(cut.claim.attemptId)!!.terminal)
            assertTrue(restarted.loadState().parkedHashes.isEmpty())
        }
    }

    @Test fun reconcileRefusesCorruptLedgerAndIndivisibleOrMismatchingProgress() = runBlocking {
        for (variant in listOf("corrupt", "single", "hash", "total")) {
            val c = Case(entries = if (variant == "single") 1 else 31)
            var state = if (variant == "single") c.split().copy(callsToday = 1,
                sources = listOf(MemoryMaintenanceModel.SourceState(name, observedHash = c.hash,
                    versionHash = c.hash, disposition = "blocked", attemptId = "different-attempt"))) else poisoned(c)
            if (variant == "single") state = state.copy(parkedHashes = mapOf(name to c.hash), parked = listOf(
                MemoryMaintenanceModel.Parked(name, c.hash, "configuration/consent revision changed while the batch ran")))
            if (variant == "hash") {
                state = state.copy(shards = state.shards.mapValues { it.value.copy(sourceHash = "different-bytes") })
                File(c.mem, "MEMORY-ROLLUP.md").delete() // no current-byte checkpoint to restore
            }
            if (variant == "total") {
                state = state.copy(shards = state.shards.mapValues { it.value.copy(totalEntries = 99) })
                File(c.mem, "MEMORY-ROLLUP.md").delete()
            }
            c.save(state)
            c.receipts().save(oldCut(c, terminal = true))
            if (variant == "corrupt") File(c.mem, "MEMORY-ROLLUP.md").writeText("<!-- memory-rollup:versions-v1\nnot-json\n-->\n")
            val r = c.runner()
            repeat(2) { r.runOnce() }
            assertEquals("$variant must fail closed", 0, c.calls)
            assertEquals(c.hash, r.loadState().parkedHashes[name])
        }
    }

    @Test fun reconcileCompletedLedgerCannotBeReopenedByStaleProgressAndAnOldCut() = runBlocking {
        val c = Case(entries = 31)
        val state = advanced(c)
        val doc = File(c.mem, "MEMORY-ROLLUP.md")
        val last = MemoryRollupDocument.VersionCommit("finished-24-31", 14, epoch,
            mapOf(name to c.hash), "checked_no_rules", shardSource = name,
            shardFrom = 24, shardTo = 31, shardTotal = 31)
        doc.writeText(MemoryRollupDocument.withCommit(doc.readText(), last, ""))
        c.save(state.copy(generation = 14)) // same generation but a stale cache from a partial restore
        c.receipts().save(oldCut(c))
        val r = c.runner()
        repeat(3) { r.runOnce() }
        assertEquals(0, c.calls)
        assertEquals(3, MemoryRollupDocument.parse(doc.readText()).commits.size)
        assertTrue(MemoryRollupDocument.versionDecision(doc.readText(), name, c.hash).complete)
        assertEquals(0, r.snapshot().pendingCount)
    }

    @Test fun reconcileEditedBytesNeverInheritThePaidOffset() = runBlocking {
        val c = Case(entries = 31)
        c.save(advanced(c))
        c.receipts().save(oldCut(c))
        File(c.mem, name).appendText("\n\n<!-- 2026-12-04 10:01:00 -->\n## 新确认\n用户确认：这是新版日报。")
        var sent = ""
        c.response = { user -> sent = user; MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}") }
        val r = c.runner()
        r.runOnce()
        assertEquals(1, c.calls)
        assertTrue(sent.contains("第0条规则"))
        val last = MemoryRollupDocument.parse(File(c.mem, "MEMORY-ROLLUP.md").readText()).commits.last()
        assertNotEquals(c.hash, last.sourceHashes[name])
        assertEquals("", last.shardSource)
    }

    @Test fun reconcileForegroundSignalCompletesOnlyTheTwoRemainingSlicesWithoutAnotherSignal() = runTest {
        val path = System.getProperty("takeover.realLog")
        val originalHash = path?.let { MemoryMaintenanceModel.hashOf(File(it).readBytes()) }
        for (partial in listOf(false, true)) {
            val c = Case(entries = 31, real = path != null)
            val seeded = advanced(c, earlierRejected = partial)
            val reason = "configuration/consent revision changed while the batch ran"
            c.save(seeded.copy(lastStatus = "partial", phase = "idle", parkedHashes = mapOf(name to c.hash),
                parked = listOf(MemoryMaintenanceModel.Parked(name, c.hash, reason)),
                sources = seeded.sources.map { it.copy(disposition = "blocked", reasons = listOf(reason)) }))
            c.receipts().save(oldCut(c, "old-terminal", terminal = true))
            c.receipts().save(oldCut(c, "old-open"))
            val r = c.runner()
            assertEquals(0, r.snapshot().pendingCount)
            assertEquals(1, r.snapshot().blockedCount)
            assertNull(r.snapshot().nextDueAtMs)
            val owner = MemoryMaintenanceCoordinator(backgroundScope, r, {}, { null }, { setOf("p") }, { c.now })
            owner.setForeground(true)
            runCurrent()
            repeat(3) { c.now += 60_001; advanceTimeBy(60_001); runCurrent() }
            val raw = File(c.mem, "MEMORY-ROLLUP.md").readText()
            val commits = MemoryRollupDocument.parse(raw).commits
            val snap = owner.snapshots.value
            println("RECONCILE_FOREGROUND partial=$partial calls=${c.calls} pending=${snap.maintenance.pendingCount} " +
                "blocked=${snap.maintenance.blockedCount} commits=${commits.size} " +
                "ranges=${commits.map { it.shardFrom to it.shardTo }} complete=${MemoryRollupDocument.versionDecision(raw, name, c.hash).complete} " +
                "wake=${snap.nextWakeAtMs}")
            assertEquals(2, c.calls)
            assertEquals(3, r.loadState().callsToday)
            assertEquals(listOf(0, 8, 16, 24), commits.map { it.shardFrom })
            assertEquals(listOf(8, 16, 24, 31), commits.map { it.shardTo })
            assertEquals(listOf("shard-0-8", "shard-8-16"), commits.take(2).map { it.attemptId })
            assertFalse(r.loadState().shards.containsKey(name))
            assertEquals(!partial, MemoryRollupDocument.versionDecision(raw, name, c.hash).complete)
            assertEquals(0, snap.maintenance.pendingCount)
            assertEquals(0, snap.maintenance.blockedCount)
            assertNotNull(snap.nextWakeAtMs)
            assertEquals(1, raw.lines().count { it == "- Existing first-slice rule." })
            assertEquals(1, raw.lines().count { it == "- Existing second-slice rule." })
            if (partial) assertEquals(4, commits.last().rejectedCount)
        }
        if (path != null) assertEquals(originalHash, MemoryMaintenanceModel.hashOf(File(path).readBytes()))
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
