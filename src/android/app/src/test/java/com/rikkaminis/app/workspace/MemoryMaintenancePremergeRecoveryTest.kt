package com.rikkaminis.app.workspace

import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * R1 independent witness SOURCE, authored against exact target f3143d0b.
 * NOT EXECUTED by R1: local JVM resource belongs exclusively to the controller.
 * No real provider, no real memory, no Android fixture. Test data stays temporary.
 * Assertions encode the contract, not today's implementation output.
 */
class MemoryMaintenancePremergeRecoveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private val epoch = 1_788_393_600_000L
    private val day get() = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(epoch))
    private val sourceName = "2026-08-01.md"
    private fun createLog(memory: File) = File(memory, sourceName).apply {
        writeText((1..25).joinToString("\n") { i ->
            "<!-- 2026-08-01 10:00:00 -->\n## 已确认 $i\n用户确认：遵守已经确立的规则。"
        })
    }
    private fun initialState(file: File, fallbacks: List<String> = emptyList()) {
        file.writeText(MemoryMaintenanceStore.encode(MemoryMaintenanceModel.State(
            aiEnabled = true, primaryEntryId = "p", fallbackEntryIds = fallbacks, callsDay = day,
        )))
    }
    private fun freshPair(): Pair<File, File> {
        val root = temporary.newFolder()
        val memory = File(root, "memory").apply { mkdirs() }
        val state = File(root, "state.json")
        createLog(memory)
        initialState(state)
        return memory to state
    }
    private fun validAnswer() = JSONObject().put("rules", JSONArray().put(
        JSONObject().put("text", "Keep the established discipline.")
            .put("sources", JSONArray().put(sourceName)).put("quote", "遵守已经确立的规则")
    )).toString()

    @Test fun R1_F01_repairedDocumentReleasesCorruptStorageWithoutEditingPrivateState() = runBlocking {
        val (memory, state) = freshPair()
        val rollup = File(memory, "MEMORY-ROLLUP.md")
        rollup.writeText("<!-- memory-rollup:versions-v1\nnot-json\n-->\n\n- Keep old rule.\n")
        var requests = 0
        val runner = MemoryMaintenanceRunner(memory, state, { _, _, _ ->
            requests++
            MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }, { epoch }, { setOf("p") })
        runner.runOnce()
        assertEquals(0, requests)
        assertEquals("corrupt", runner.loadState().storageHealth)
        // The documented remedy: restore ONLY the damaged user document, not the private ledger.
        rollup.writeText("- Keep old rule.\n")
        assertTrue(MemoryRollupDocument.parse(rollup.readText()).versionsHealthy)
        runner.runManual()
        assertEquals("repair must restore legal progress without an undocumented state edit", 1, requests)
        assertEquals("valid", runner.loadState().storageHealth)
        assertTrue(rollup.readText().contains("- Keep old rule."))
    }

    @Test fun R1_F02_firstDurableReceiptSurvivesFailureOfRedundantSecondSave() = runBlocking {
        val (memory, state) = freshPair()
        var requests = 0
        var receiptWrites = 0
        val writer: (File, String) -> Unit = { file, text ->
            if (file.parentFile.name == MemoryMaintenanceReceiptStore.DIRECTORY) {
                receiptWrites++
                if (receiptWrites == 2) throw IOException("R1 transient fault on redundant save")
            }
            MemoryMaintenanceFileOps.replace(file, text)
        }
        val withReceipt: suspend (String, String, String, (MemoryMaintenanceRunner.ModelOutcome.Answer) -> Unit) -> MemoryMaintenanceRunner.ModelOutcome = { _, _, _, save ->
            requests++
            val answer = MemoryMaintenanceRunner.ModelOutcome.Answer(validAnswer(), actualEntryId = "p")
            save(answer) // exact host checkpoint: the paid answer is already durable
            answer
        }
        val runner = MemoryMaintenanceRunner(memory, state,
            { _, _, _ -> error("must use host receipt callback") }, { epoch }, { setOf("p") },
            atomicWrite = writer, modelCallWithReceipt = withReceipt)
        runner.runOnce()
        val receiptStore = MemoryMaintenanceReceiptStore(File(state.parentFile, MemoryMaintenanceReceiptStore.DIRECTORY))
        assertEquals("first successful write must exist", 1, receiptStore.openReceipts().size)
        // A fresh owner must recover locally, with no second purchase.
        val rebuilt = MemoryMaintenanceRunner(memory, state, { _, _, _ ->
            requests++
            MemoryMaintenanceRunner.ModelOutcome.Answer(validAnswer())
        }, { epoch }, { setOf("p") })
        rebuilt.runOnce()
        assertEquals(1, requests)
        val rollup = File(memory, "MEMORY-ROLLUP.md")
        assertTrue("a durable paid answer must publish despite the redundant-write fault", rollup.isFile)
        assertTrue(rollup.readText().contains("- Keep the established discipline."))
    }

    @Test fun R1_F03_schemaOnePaidExpiredClaimMustNotBuyAgain() = runBlocking {
        val (memory, state) = freshPair()
        val hash = MemoryMaintenanceModel.hashOf(File(memory, sourceName).readBytes())
        // Schema-1 shape emitted by the BASE store AFTER debit, BEFORE provider return.
        // Old schema has no attemptId/attemptedEntryIds; callsToday=1 is the durable debit.
        val old = JSONObject().put("schema", 1).put("aiEnabled", true).put("primaryEntryId", "p")
            .put("fallbackEntryIds", JSONArray()).put("generation", 0)
            .put("callsDay", day).put("callsToday", 1).put("consecutiveFailures", 0)
            .put("sources", JSONArray()).put("lastStatus", "running")
            .put("claim", JSONObject().put("generation", 0).put("sources", JSONArray().put(sourceName))
                .put("sourceHashes", JSONObject().put(sourceName, hash)).put("startedAtMs", epoch - 600_000L)
                .put("leaseUntilMs", epoch - 1).put("attempt", 1).put("modelEntryId", "p")
                .put("primaryEntryId", "p").put("fallbackEntryIds", JSONArray()))
        state.writeText(old.toString())
        var requests = 0
        val runner = MemoryMaintenanceRunner(memory, state, { _, _, _ ->
            requests++
            MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }, { epoch }, { setOf("p") })
        assertTrue(runner.inspectState().migrated)
        runner.runOnce()
        assertEquals("a lease timeout cannot prove an old-schema paid call was never admitted", 0, requests)
        assertEquals(1, runner.loadState().callsToday)
        assertFalse(File(memory, "MEMORY-ROLLUP.md").exists())
    }

    @Test fun R1_F04_automaticOpportunityMustRetainInvalidReceiptForLocalPolicyReview() = runBlocking {
        val (memory, state) = freshPair()
        var requests = 0
        val runner = MemoryMaintenanceRunner(memory, state, { _, _, _ ->
            requests++
            MemoryMaintenanceRunner.ModelOutcome.Answer("not a complete JSON answer")
        }, { epoch }, { setOf("p") })
        runner.runOnce()
        val store = MemoryMaintenanceReceiptStore(File(state.parentFile, MemoryMaintenanceReceiptStore.DIRECTORY))
        assertEquals(1, store.openReceipts().size)
        runner.runOnce() // ordinary next signal/midnight, no manual retry
        assertEquals(1, requests)
        assertEquals("automatic no-op must not consume a still-reviewable paid answer", 1, store.openReceipts().size)
    }

    @Test fun R1_F05_structuredWorkerTransportFailureIsStillOutcomeUnknown() = runBlocking {
        val (memory, state) = freshPair()
        initialState(state, listOf("q"))
        val requested = mutableListOf<String>()
        val runner = MemoryMaintenanceRunner(memory, state, { entry, _, _ ->
            requested.add(entry)
            if (entry == "p") {
                // This is the REAL boundary shape from nonStreamingFailureResult(IOException("Connection reset"))
                // -> Gateway.RemoteFailure -> Host.Failed, not an HTTP 5xx response.
                MemoryMaintenanceRunner.ModelOutcome.Failed("model_use_failed", "Connection reset")
            } else MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }, { epoch }, { setOf("p", "q") })
        runner.runOnce()
        assertEquals("a transport error envelope proves no absence of billing", listOf("p"), requested)
        assertEquals(1, runner.loadState().callsToday)
        assertEquals("outcome_unknown", runner.loadState().sourceFor(sourceName)?.disposition)
    }

    @Test fun R1_F06_reenableLocallyDisabledProviderMustNotNeedSourceEditOrAnotherModel() = runBlocking {
        val (memory, state) = freshPair()
        var enabled = false
        var gatewayCalls = 0
        // Host returns this before ProviderExecutionGateway.send, so no request exists yet.
        val runner = MemoryMaintenanceRunner(memory, state, { _, _, _ ->
            if (!enabled) MemoryMaintenanceRunner.ModelOutcome.Failed("provider_disabled", "provider fixture is disabled")
            else {
                gatewayCalls++
                MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
            }
        }, { epoch }, { setOf("p") })
        runner.runOnce()
        assertEquals(0, gatewayCalls)
        enabled = true // providerRepository.config signals the same owner in production
        runner.runManual() // even an explicit legal opportunity must recover a known no-send
        assertEquals("a local no-send cannot become a permanently unknown paid result", 1, gatewayCalls)
        assertEquals("checked_no_rules", runner.loadState().lastStatus)
    }

    @Test fun R1_F07_staleConfiguredFallbackMustNotRebuyPrimaryAtEverySignal() = runBlocking {
        val (memory, state) = freshPair()
        initialState(state, listOf("q"))
        // q used to exist and was deleted. Persisted selection is intentionally retained by ProviderRepository.
        var available = setOf("p", "q")
        val requested = mutableListOf<String>()
        val runner = MemoryMaintenanceRunner(memory, state, { entry, _, _ ->
            requested.add(entry)
            assertEquals("removed q must never be called", "p", entry)
            available = setOf("p")
            MemoryMaintenanceRunner.ModelOutcome.Failed("503", "service unavailable")
        }, { epoch }, { available })
        runner.runOnce() // p definite failure; admission correctly rejects removed q
        assertEquals(listOf("p"), requested)
        runner.runOnce() // same time, no source/config edit: must be backed off or terminal, not a new p call
        assertEquals("rejecting removed q must not erase the paid p failure's backoff", listOf("p"), requested)
    }

    @Test fun R1_controlDefinitive503StillAllowsConfiguredFallback() = runBlocking {
        val (memory, state) = freshPair()
        initialState(state, listOf("q"))
        val requested = mutableListOf<String>()
        val runner = MemoryMaintenanceRunner(memory, state, { entry, _, _ ->
            requested.add(entry)
            if (entry == "p") MemoryMaintenanceRunner.ModelOutcome.Failed("503", "service unavailable")
            else MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }, { epoch }, { setOf("p", "q") })
        runner.runOnce()
        assertEquals(listOf("p", "q"), requested)
        assertEquals(2, runner.loadState().callsToday)
        assertEquals("checked_no_rules", runner.loadState().lastStatus)
    }

    @Test fun R1_controlHealthyDocumentAndEmptyAnswerCompleteWithOnePurchase() = runBlocking {
        val (memory, state) = freshPair()
        var requests = 0
        val runner = MemoryMaintenanceRunner(memory, state, { _, _, _ ->
            requests++
            MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[]}")
        }, { epoch }, { setOf("p") })
        runner.runOnce()
        runner.runOnce()
        assertEquals(1, requests)
        assertEquals("checked_no_rules", runner.loadState().lastStatus)
        assertEquals("valid", runner.loadState().storageHealth)
    }
}
