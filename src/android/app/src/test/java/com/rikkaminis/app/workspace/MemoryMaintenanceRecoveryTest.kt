package com.rikkaminis.app.workspace

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** G1: REAL Runner/Store/Document + real temporary files, only provider/clock/I/O faults fake. */
class MemoryMaintenanceRecoveryTest {
    @get:Rule val tmp = TemporaryFolder()
    private val now = 1_788_393_600_000L
    private val name = "2026-09-01.md"
    private fun log(mem: File) = File(mem, name).apply { writeText((1..25).joinToString("\n") {
        "<!-- 2026-09-01 10:00:00 -->\n## 完成$it\n用户确认：规则已落地，必须遵守。"
    }) }
    private fun answer(text: String = "Keep the original rule.") = JSONObject().put("rules", JSONArray().put(
        JSONObject().put("text", text).put("sources", JSONArray().put(name)).put("quote", "规则已落地")
    )).toString()
    private fun seed(state: File) { state.writeText(MemoryMaintenanceStore.encode(MemoryMaintenanceModel.State(
        aiEnabled = true, primaryEntryId = "p", callsDay = "2026-09-03",
    ))) }
    private fun runner(mem: File, state: File, calls: IntArray, text: String = answer(),
                       write: (File, String) -> Unit = MemoryMaintenanceFileOps::replace,
                       config: () -> MemoryMaintenanceModel.Configuration? = { null },
                       callback: (suspend (String, String, String, (MemoryMaintenanceRunner.ModelOutcome.Answer) -> Unit) -> MemoryMaintenanceRunner.ModelOutcome)? = null,
    ) = MemoryMaintenanceRunner(mem, state,
        { _, _, _ -> calls[0]++; MemoryMaintenanceRunner.ModelOutcome.Answer(text) },
        { now }, { setOf("p", "q") }, atomicWrite = write, liveConfiguration = config,
        modelCallWithReceipt = callback)

    @Test fun G1a_emptySecondRunNeverCallsProvider() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val calls = intArrayOf(0)
        val first = runner(mem, state, calls, "{\"rules\":[]}").runOnce()
        assertEquals("checked_no_rules", first.status)
        assertEquals("checked_no_rules", runner(mem, state, calls).runOnce().status)
        assertEquals(1, calls[0])
        val hash = MemoryMaintenanceModel.hashOf(File(mem, name).readBytes())
        assertTrue(MemoryRollupDocument.versionDecision(File(mem, "MEMORY-ROLLUP.md").readText(), name, hash).complete)
        assertNull(MemoryRollupDocument.injectableBody(File(mem, "MEMORY-ROLLUP.md").readText()))
    }

    @Test fun G1a_partialRestartCannotBeCoveredByLegacyDate() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val mixed = JSONObject(answer()); mixed.getJSONArray("rules").put(
            JSONObject().put("text", "bad").put("sources", JSONArray().put(name)).put("quote", "absent"))
        val calls = intArrayOf(0)
        assertEquals("partial", runner(mem, state, calls, mixed.toString()).runOnce().status)
        val file = File(mem, "MEMORY-ROLLUP.md")
        file.writeText(MemoryRollupDocument.withCoverage(file.readText() + "\n## Rollup 2026-09-01\n", "2026-09-01"))
        val rebuilt = runner(mem, state, calls)
        assertEquals("partial", rebuilt.runOnce().status)
        assertEquals(1, calls[0]); assertNull(rebuilt.loadState().sourceFor(name)!!.publishedHash)
        val snapshot = rebuilt.snapshot()
        assertEquals(1, snapshot.partialCount); assertEquals(0, snapshot.pendingCount)
        assertFalse(MemoryRollupEngine.isRollupCandidate(name, File(mem, name).length(), "2026-09-03", file.readText()) { File(mem, name).readText() })
    }

    @Test fun partialNeverAdvancesTheLegacyDateLedger() {
        // Date-only readers (backups, the older manual picker, a downgraded
        // build) ask "is this date done?". A partial answer must not answer
        // yes, so the date may only appear for a COMPLETE disposition.
        val partial = MemoryRollupDocument.VersionCommit("a1", 1, 1L, mapOf(name to "h1"), "partial", 1, 1)
        val complete = partial.copy(attemptId = "a2", disposition = "published")
        val empty = partial.copy(attemptId = "a3", disposition = "checked_no_rules")
        val base = "## Rollup 2026-08-01\n\n- Old rule.\n"
        val afterPartial = MemoryRollupDocument.withCommit(base, partial, "- New rule.\n")
        assertFalse("partial must not claim the date", MemoryRollupDocument.coveredDates(afterPartial).contains("2026-09-01"))
        assertEquals(listOf("2026-08-01"), MemoryRollupDocument.parse(afterPartial).ledgerDates)
        assertEquals("partial must still be recorded exactly",
            "partial", MemoryRollupDocument.versionDecision(afterPartial, name, "h1").disposition)
        assertTrue(MemoryRollupDocument.coveredDates(MemoryRollupDocument.withCommit(base, complete, "- x\n")).contains("2026-09-01"))
        assertTrue(MemoryRollupDocument.coveredDates(MemoryRollupDocument.withCommit(base, empty, "")).contains("2026-09-01"))
    }

    @Test fun G1b_twoPublishFailuresRecoverWithOnePaidCall() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val old = "## Rollup 2026-08-01\n\n- Old rule.\n"
        File(mem, "MEMORY-ROLLUP.md").writeText(old)
        val calls = intArrayOf(0); var failures = 2
        val write: (File, String) -> Unit = { f, text ->
            if (f.name == "MEMORY-ROLLUP.md" && failures-- > 0) throw IOException("disk fault")
            MemoryMaintenanceFileOps.replace(f, text)
        }
        runner(mem, state, calls, write = write).runOnce()
        assertEquals(old, File(mem, "MEMORY-ROLLUP.md").readText())
        runner(mem, state, calls, write = write).runOnce()
        assertEquals(old, File(mem, "MEMORY-ROLLUP.md").readText())
        assertEquals("published", runner(mem, state, calls, write = write).runOnce().status)
        val end = runner(mem, state, calls); end.runOnce()
        assertEquals(1, calls[0]); assertEquals(1, end.loadState().callsToday)
        assertEquals(1, File(mem, "MEMORY-ROLLUP.md").readLines().count { it == "- Keep the original rule." })
        assertEquals(1, MemoryRollupDocument.parse(File(mem, "MEMORY-ROLLUP.md").readText()).commits.size)
    }

    @Test fun G1b_documentCommittedStateWriteInterruptedReconciles() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val calls = intArrayOf(0); var documentWritten = false; var injected = false
        val write: (File, String) -> Unit = { f, text ->
            if (f == state && documentWritten && !injected) { injected = true; throw IOException("state unavailable after commit") }
            MemoryMaintenanceFileOps.replace(f, text)
            if (f.name == "MEMORY-ROLLUP.md") documentWritten = true
        }
        try { runner(mem, state, calls, write = write).runOnce() } catch (_: IOException) { }
        val end = runner(mem, state, calls)
        end.runOnce(); end.runOnce()
        assertEquals(1, calls[0]); assertEquals(1, end.loadState().callsToday)
        assertEquals(1L, end.loadState().generation)
        assertEquals(1, File(mem, "MEMORY-ROLLUP.md").readLines().count { it == "- Keep the original rule." })
    }

    @Test fun G1b_receiptSavedBeforeUsageCancellationRecoversWithoutUsageReplay() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val calls = intArrayOf(0); var usageAttempts = 0
        val host: suspend (String, String, String, (MemoryMaintenanceRunner.ModelOutcome.Answer) -> Unit) -> MemoryMaintenanceRunner.ModelOutcome = { _, _, _, save ->
            calls[0]++
            save(MemoryMaintenanceRunner.ModelOutcome.Answer(answer(), actualEntryId = "p", usageJson = "{\"inputTokens\":42}", usageLedger = "attempted_or_unknown"))
            usageAttempts++
            throw CancellationException("cancelled while recording usage")
        }
        try { runner(mem, state, calls, callback = host).runOnce(); fail("must unwind") } catch (_: CancellationException) { }
        assertEquals("published", runner(mem, state, calls).runOnce().status)
        assertEquals(1, calls[0]); assertEquals(1, usageAttempts)
        assertEquals(1, runner(mem, state, calls).loadState().callsToday)
    }

    @Test fun beforeReceiptUnknownNeverBuysAgainEvenManual() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val calls = intArrayOf(0)
        val host: suspend (String, String, String, (MemoryMaintenanceRunner.ModelOutcome.Answer) -> Unit) -> MemoryMaintenanceRunner.ModelOutcome = { _, _, _, _ ->
            calls[0]++; throw IOException("connection lost without reliable answer")
        }
        val r = runner(mem, state, calls, callback = host)
        val first = r.runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, first.status)
        assertEquals("outcome_unknown", r.loadState().sourceFor(name)!!.disposition)
        assertTrue("the reason must not read as 'never called': ${first.detail}", first.detail.contains("outcome_unknown"))
        runner(mem, state, calls).runOnce(); runner(mem, state, calls).runManual()
        assertEquals(1, calls[0]); assertEquals(1, runner(mem, state, calls).loadState().callsToday)
        assertFalse(File(mem, "MEMORY-ROLLUP.md").exists())
    }

    @Test fun receiptWriteFailureKeepsDebitAndStopsPurchase() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val calls = intArrayOf(0)
        val write: (File, String) -> Unit = { f, text ->
            if (f.parentFile.name == MemoryMaintenanceReceiptStore.DIRECTORY) throw IOException("receipt disk fault")
            MemoryMaintenanceFileOps.replace(f, text)
        }
        val r = runner(mem, state, calls, write = write)
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, r.runOnce().status)
        assertEquals("outcome_unknown", r.loadState().sourceFor(name)!!.disposition)
        runner(mem, state, calls).runOnce()
        assertEquals(1, calls[0]); assertEquals(1, runner(mem, state, calls).loadState().callsToday)
    }

    @Test fun roundTripConsentRevisionAndRouteRevisionFenceSwitchBack() = runBlocking {
        for (route in listOf(false, true)) {
            val base = tmp.newFolder(if (route) "route" else "consent"); val mem = File(base, "memory").apply { mkdirs() }; log(mem)
            val state = File(base, "state.json"); seed(state); val calls = intArrayOf(0)
            var revision = 0L
            val config = { MemoryMaintenanceModel.Configuration(true, "p", emptyList(), if (route) 0 else revision, if (route) revision else 0) }
            val host: suspend (String, String, String, (MemoryMaintenanceRunner.ModelOutcome.Answer) -> Unit) -> MemoryMaintenanceRunner.ModelOutcome = { _, _, _, _ ->
                calls[0]++; revision = 2
                MemoryMaintenanceRunner.ModelOutcome.Answer(answer())
            }
            runner(mem, state, calls, config = config, callback = host).runOnce()
            assertFalse("switching away/back must fence", File(mem, "MEMORY-ROLLUP.md").exists())
            assertEquals(1, runner(mem, state, calls).loadState().callsToday)
        }
    }

    @Test fun liveConfigurationRevisionAloneFencesALateAnswer() = runBlocking {
        // The persisted state still says "enabled, revision 0" (it only learns
        // about a change at the next sync). The LIVE configuration is what the
        // user actually chose, so it alone must stop the publish.
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        var live = MemoryMaintenanceModel.Configuration(true, "p", emptyList(), 0, 0)
        val calls = intArrayOf(0)
        val r = runner(mem, state, calls, config = { live },
            callback = { _, _, _, _ ->
                // The revision moves DURING the call: admission legitimately
                // passed at revision 0, and this test pins the PUBLICATION
                // fence. (Admission itself is proven by the route/consent arms.)
                calls[0]++
                live = live.copy(consentRevision = 5)
                MemoryMaintenanceRunner.ModelOutcome.Answer(answer())
            })
        val outcome = r.runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        assertTrue("the reason must name the fence: ${outcome.detail}", outcome.detail.contains("revision"))
        assertFalse("a fenced answer must not publish", File(mem, "MEMORY-ROLLUP.md").exists())
        assertEquals(1, r.loadState().callsToday)
    }

    @Test fun editedSourceSameRuleIsNotAppendedTwiceAndBothHashesRemain() = runBlocking {
        val mem = tmp.newFolder("memory"); val src = log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val calls = intArrayOf(0); runner(mem, state, calls).runOnce()
        src.appendText("\n用户确认：新追加内容。")
        runner(mem, state, calls).runOnce()
        val raw = File(mem, "MEMORY-ROLLUP.md").readText()
        assertEquals(2, calls[0]); assertEquals(1, raw.lineSequence().count { it == "- Keep the original rule." })
        assertEquals(2, MemoryRollupDocument.parse(raw).commits.size)
        assertEquals(2, MemoryRollupDocument.parse(raw).commits.map { it.sourceHashes.getValue(name) }.distinct().size)
        assertFalse(MemoryRollupDocument.injectableBody(raw)!!.contains("规则已落地"))
    }

    @Test fun corruptAndUnsupportedStateNeverDebitOrReset() = runBlocking {
        for (raw in listOf("", "not JSON", "{\"schema\":99,\"callsToday\":23}")) {
            val base = tmp.newFolder(); val mem = File(base, "memory").apply { mkdirs() }; log(mem)
            val state = File(base, "state.json").apply { writeText(raw) }; val calls = intArrayOf(0)
            val r = runner(mem, state, calls)
            try { r.runOnce(); fail("must refuse") } catch (_: IOException) { }
            assertEquals(0, calls[0]); assertEquals(raw, state.readText())
            assertNull(r.snapshot().callsToday); assertNull(r.snapshot().pendingCount)
        }
    }

    @Test fun schemaOneMigrationRetainsBudgetParkClaimAndFailure() {
        val raw = JSONObject().put("schema", 1).put("callsToday", 23).put("callsDay", "2026-09-03")
            .put("consecutiveFailures", 2).put("parkedHashes", JSONObject().put(name, "old"))
            .put("claim", JSONObject().put("sources", JSONArray().put(name)).put("sourceHashes", JSONObject().put(name, "h")))
        val s = MemoryMaintenanceStore.decode(raw.toString())
        assertEquals(MemoryMaintenanceStore.Health.VALID, s.health); assertTrue(s.migrated)
        val round = MemoryMaintenanceStore.decode(MemoryMaintenanceStore.encode(s.state)).state
        assertEquals(23, round.callsToday); assertEquals(2, round.consecutiveFailures)
        assertEquals("old", round.parkedHashes[name]); assertNotNull(round.claim)
        val changed = MemoryMaintenanceStore.ModelConfig("new", emptyList()).toState(round)
        assertEquals(round.parkedHashes, changed.parkedHashes)
        assertEquals("legacy reason unknown", round.parked.single().reason)
    }

    @Test fun overBudgetReceiptCanRevalidateLocallyWithoutProvider() = runBlocking {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val rules = JSONArray(); repeat(50) { rules.put(JSONObject().put("text", "R".repeat(190) + it)
            .put("sources", JSONArray().put(name)).put("quote", "规则已落地")) }
        val calls = intArrayOf(0)
        val r = runner(mem, state, calls, JSONObject().put("rules", rules).toString())
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, r.runOnce().status)
        assertEquals("invalid_output", r.loadState().sourceFor(name)!!.disposition)
        assertTrue(r.loadState().lastError.contains("OVER_BUDGET"))
        val store = MemoryMaintenanceReceiptStore(File(tmp.root, MemoryMaintenanceReceiptStore.DIRECTORY))
        val open = store.openReceipts()
        assertEquals(1, open.size); assertTrue(open.single().answer.text.length > 9000)
        r.runManual(); r.runOnce()
        assertEquals(1, calls[0]); assertEquals(1, r.loadState().callsToday)
    }

    @Test fun allInvalidIsNeverCheckedAndMultiSourceQuoteCannotBeBorrowed() {
        val first = MemoryMaintenanceModel.SourceObservation(name, "h1", 40, 1, "actual first evidence")
        val second = first.copy(name = "2026-09-02.md", hash = "h2", text = "another source")
        val raw = """{"rules":[{"text":"Rule.","sources":["2026-09-01.md","2026-09-02.md"],"quote":"actual first evidence"}]}"""
        val v = MemoryMaintenanceModel.validate(raw, listOf(first, second))
        assertTrue(v is MemoryMaintenanceModel.Validation.Rejected)
        val date = raw.replace("actual first evidence", "2026-09-01")
        assertTrue(MemoryMaintenanceModel.validate(date, listOf(first.copy(text = "2026-09-01"), second)) is MemoryMaintenanceModel.Validation.Rejected)
    }

    /**
     * F-B1 (controller preflight witness, reproduced here so it cannot regress).
     *
     * A COMPLETE but invalid versions block means the coverage ledger is
     * unreadable. A fresh, never-recorded daily log then looks like "never
     * sent" to a null-tolerant pending decision, so the loop used to buy a
     * brand-new model call from a damaged document. Fail closed: no call, no
     * rewrite of the damaged document, no budget/park reset, readable reason.
     */
    @Test fun corruptVersionLedgerNeverAuthorisesANewModelCall() = runBlocking {
        for (manual in listOf(false, true)) {
            val base = tmp.newFolder(); val mem = File(base, "memory").apply { mkdirs() }
            log(mem); val state = File(base, "state.json"); seed(state)
            val doc = File(mem, MemoryRollupEngine.ROLLUP_FILE)
            doc.writeText("<!-- memory-rollup:versions-v1\nnot-json\n-->\n\n- Old evidence.\n")
            val before = doc.readText()
            // Seed a spend budget and a parked batch: the blocked cycle must
            // preserve BOTH (the requirement is "do not erase budget/park",
            // not "do not write a disposition").
            state.writeText(MemoryMaintenanceStore.encode(MemoryMaintenanceModel.State(
                aiEnabled = true, primaryEntryId = "p", callsDay = "2026-09-03", callsToday = 7,
                parkedHashes = mapOf("2026-08-01.md" to "oldhash"),
                parked = listOf(MemoryMaintenanceModel.Parked("2026-08-01.md", "oldhash", "auth")),
            )))
            val calls = intArrayOf(0)
            val r = runner(mem, state, calls)
            val outcome = if (manual) r.runManual() else r.runOnce()
            assertEquals("manual=$manual: unreadable coverage must not admit a billed send", 0, calls[0])
            assertEquals("manual=$manual: the damaged document is not rewritten", before, doc.readText())
            val after = r.loadState()
            assertEquals("manual=$manual: the spend budget is preserved", 7, after.callsToday)
            assertEquals("manual=$manual: an unrelated parked batch is preserved",
                mapOf("2026-08-01.md" to "oldhash"), after.parkedHashes)
            assertEquals(MemoryMaintenanceModel.DISPOSITION_BLOCKED, outcome.status)
            assertTrue("manual=$manual: reason must be readable: ${outcome.detail}",
                outcome.detail.contains("unreadable"))
            // The read-only surface reports it as blocked/unknown, never as work.
            val snap = r.snapshot()
            assertEquals("corrupt", snap.storageHealth)
            assertEquals(0, snap.pendingCount)
            assertEquals(1, snap.blockedCount)
        }
    }

    @Test fun corruptLedgerBlockIsNotHealedByTheNextGoodCycle() = runBlocking {
        // A damaged ledger must not be "repaired" by appending to it: the rules
        // in it are still there, and rewriting would destroy evidence. Once the
        // file is fixed by the user/backup, the loop works again.
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val doc = File(mem, MemoryRollupEngine.ROLLUP_FILE)
        doc.writeText("<!-- memory-rollup:versions-v1\n{\"attemptId\":\"x\"}\n-->\n\n- Old evidence.\n")
        val calls = intArrayOf(0)
        runner(mem, state, calls).runOnce()
        assertEquals(0, calls[0])
        assertEquals(1, File(mem, MemoryRollupEngine.ROLLUP_FILE).readText().lines().count { it == "- Old evidence." })
    }

    @Test fun readOnlySnapshotDoesNotWriteOrCallProvider() {
        val mem = tmp.newFolder("memory"); log(mem); val state = File(tmp.root, "state.json"); seed(state)
        val before = state.readBytes(); val calls = intArrayOf(0)
        val s = runner(mem, state, calls, write = { _, _ -> error("read must never write") }).snapshot()
        assertEquals(1, s.pendingCount); assertArrayEquals(before, state.readBytes()); assertEquals(0, calls[0])
    }
}
