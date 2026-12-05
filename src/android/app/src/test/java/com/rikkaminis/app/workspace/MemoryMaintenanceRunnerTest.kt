package com.rikkaminis.app.workspace

import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [memory-maintenance-batch-1203] The whole loop, end to end on the JVM.
 *
 * Real files, real state file, real engine — only the model call is a fake.
 * Every assertion below is a product rule from the task contract, so a
 * regression in the loop shows up here rather than on a device:
 *
 *  - below the thresholds nothing is sent (one call per memory_write would be
 *    a runaway);
 *  - each of the three thresholds fires on its own;
 *  - primary success publishes and covers; a second scan is quiet;
 *  - a 429 moves to the configured fallback exactly once; auth does not move;
 *  - a log edited during the call invalidates the answer;
 *  - an unusable answer keeps the previous rules;
 *  - a claim from a dead process is taken over, a live one is not;
 *  - AI off means no model call at all.
 */
class MemoryMaintenanceRunnerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var memoryDir: File
    private lateinit var stateFile: File
    // A real wall-clock instant (2026-09-03T00:00:00Z): the observation step
    // filters "past daily logs" against today's date, so a synthetic tiny
    // epoch would make every 2026 log look future-dated.
    private var nowMs = 1_788_393_600_000L

    private fun setup(entries: Int = 25) {
        memoryDir = tmp.newFolder("memory")
        stateFile = File(tmp.newFolder("state"), MemoryMaintenanceStore.FILE_NAME)
        // Two past logs with a realistic number of distillable entries.
        writeLog("2026-09-01.md", "2026-09-01", entries, "甲")
        writeLog("2026-09-02.md", "2026-09-02", entries, "乙")
    }

    private fun writeLog(name: String, date: String, entries: Int, tag: String) {
        val sb = StringBuilder()
        for (i in 1..entries) {
            sb.append("<!-- $date 10:%02d:00 -->\n".format(i % 60))
            sb.append("## $tag 条目$i\n")
            sb.append("用户确认：$tag 规则$i 已落地，纪律必须遵守\n\n")
        }
        File(memoryDir, name).writeText(sb.toString())
    }

    private fun runner(
        call: suspend (String, String, String) -> MemoryMaintenanceRunner.ModelOutcome,
        available: Set<String> = setOf("primary", "fallback"),
    ) = MemoryMaintenanceRunner(
        memoryDir = memoryDir,
        stateFile = stateFile,
        modelCall = call,
        clock = { nowMs },
        availableEntryIds = { available },
        log = {},
    )

    private fun seedState(
        aiEnabled: Boolean = true,
        primary: String = "primary",
        fallbacks: List<String> = listOf("fallback"),
        pendingSinceMs: Long = 0L,
    ) {
        stateFile.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = aiEnabled,
                    primaryEntryId = primary,
                    fallbackEntryIds = fallbacks,
                    pendingSinceMs = pendingSinceMs,
                    callsDay = "2026-09-03",
                ),
            ),
        )
    }

    private fun answerFor(batchNames: List<String>, ruleText: String = "规则甲"): String {
        val sources = batchNames.joinToString(",") { "\"$it\"" }
        return """{"rules":[{"text":"$ruleText","sources":[$sources],"quote":"已落地"}]}"""
    }

    private fun rollupFile() = File(memoryDir, MemoryRollupEngine.ROLLUP_FILE)

    // ── gating ───────────────────────────────────────────────────────────

    @Test
    fun belowThreshold_noModelCall() = runBlocking {
        memoryDir = tmp.newFolder("memory")
        stateFile = File(tmp.newFolder("state"), MemoryMaintenanceStore.FILE_NAME)
        // 3 entries / well under 16 KiB.
        writeLog("2026-09-01.md", "2026-09-01", 3, "甲")
        seedState(pendingSinceMs = nowMs)

        var calls = 0
        val outcome = runner(
            call = { _, _, _ -> calls++; MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
        ).runOnce()

        assertEquals(0, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_ACCUMULATING, outcome.status)
    }

    @Test
    fun entryThreshold_firesWithoutBytes() = runBlocking {
        memoryDir = tmp.newFolder("memory")
        stateFile = File(tmp.newFolder("state"), MemoryMaintenanceStore.FILE_NAME)
        writeLog("2026-09-01.md", "2026-09-01", MemoryMaintenancePolicy.TRIGGER_ENTRIES, "甲")
        seedState(pendingSinceMs = nowMs)

        var seen: List<String> = emptyList()
        val outcome = runner(
            call = { _, _, user ->
                seen = listOf("2026-09-01.md")
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(seen))
            },
        ).runOnce()

        assertEquals(1, outcome.modelCalls)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
        assertNotNull(rollupFile().takeIf { it.exists() })
    }

    @Test
    fun maxWait_firesWithASingleEntry() = runBlocking {
        memoryDir = tmp.newFolder("memory")
        stateFile = File(tmp.newFolder("state"), MemoryMaintenanceStore.FILE_NAME)
        writeLog("2026-09-01.md", "2026-09-01", 1, "甲")
        seedState(pendingSinceMs = nowMs - MemoryMaintenancePolicy.MAX_WAIT_MS)

        var calls = 0
        runner(
            call = { _, _, _ ->
                calls++
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(listOf("2026-09-01.md")))
            },
        ).runOnce()
        assertEquals(1, calls)
    }

    @Test
    fun aiDisabled_noModelCallAtAll() = runBlocking {
        setup()
        seedState(aiEnabled = false)
        var calls = 0
        val outcome = runner(
            call = { _, _, _ -> calls++; MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
        ).runOnce()
        assertEquals(0, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_DISABLED, outcome.status)
    }

    @Test
    fun noModelConfigured_waitsInsteadOfBorrowing() = runBlocking {
        setup()
        seedState(primary = "")
        var calls = 0
        val outcome = runner(
            call = { _, _, _ -> calls++; MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
            available = setOf("some-session-model"),
        ).runOnce()
        assertEquals(0, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_WAITING_MODEL, outcome.status)
    }

    @Test
    fun stalePrimary_waitsInsteadOfSubstituting() = runBlocking {
        setup()
        seedState(primary = "deleted-entry", fallbacks = listOf("fallback"))
        var calls = 0
        val outcome = runner(
            call = { _, _, _ -> calls++; MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
        ).runOnce()
        assertEquals(0, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_WAITING_MODEL, outcome.status)
    }

    // ── publish ──────────────────────────────────────────────────────────

    @Test
    fun success_publishesCoversAndBecomesQuiet() = runBlocking {
        setup()
        seedState()

        val r = runner(
            call = { _, _, user ->
                val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
            },
        )
        val first = r.runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, first.status)
        assertTrue(first.publishedRules >= 1)

        val text = rollupFile().readText()
        assertTrue("coverage must be recorded in the ledger", text.contains(MemoryRollupDocument.LEDGER_OPEN))
        // The injected view carries the rule and none of the bookkeeping.
        val injected = MemoryRollupDocument.injectableBody(text)!!
        assertTrue(injected.contains("规则甲"))
        assertFalse(injected.contains("## Rollup"))

        // Second cycle: nothing pending, no call.
        var calls = 0
        val second = runner(
            call = { _, _, _ -> calls++; MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
        ).runOnce()
        assertEquals(0, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_NEVER, second.status)
    }

    @Test
    fun publishedCoverage_survivesLegacyFile() = runBlocking {
        setup()
        // Pre-existing legacy rollup covering 2026-09-01 only.
        rollupFile().writeText(
            "## Rollup 2026-09-01\n\n<!-- auto-generated at 2026-09-02 03:00 -->\n\n" +
                "### 约定与纪律\n\n- **旧规则**：不要动\n",
        )
        seedState()

        var names = emptyList<String>()
        runner(
            call = { _, _, user ->
                names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
            },
        ).runOnce()

        val text = rollupFile().readText()
        assertTrue("old rule must survive the upgrade", text.contains("- **旧规则**：不要动"))
        assertTrue("the new batch must be published", text.contains("规则甲"))
        assertTrue(
            "the legacy date must stay covered",
            MemoryRollupDocument.covers(text, "2026-09-01"),
        )
    }

    // ── failure routing ──────────────────────────────────────────────────

    @Test
    fun rateLimit_movesToFallbackOnce() = runBlocking {
        setup()
        seedState()
        val tried = mutableListOf<String>()
        val outcome = runner(
            call = { entry, _, user ->
                tried.add(entry)
                if (entry == "primary") {
                    MemoryMaintenanceRunner.ModelOutcome.Failed("429", "rate limit exceeded")
                } else {
                    val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                    MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
                }
            },
        ).runOnce()

        assertEquals(listOf("primary", "fallback"), tried)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
        assertEquals(2, outcome.modelCalls)
    }

    @Test
    fun authFailure_doesNotMoveToFallback() = runBlocking {
        setup()
        seedState()
        val tried = mutableListOf<String>()
        val outcome = runner(
            call = { entry, _, _ ->
                tried.add(entry)
                MemoryMaintenanceRunner.ModelOutcome.Failed("invalid_api_key", "401 unauthorized")
            },
        ).runOnce()

        assertEquals("auth is an account problem, not a route problem", listOf("primary"), tried)
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        assertFalse("no rules may be published on a failed batch", rollupFile().exists())
    }

    @Test
    fun allModelsFail_keepsPreviousRules() = runBlocking {
        setup()
        rollupFile().writeText("## Rollup 2026-08-01\n\n### 约定\n\n- **旧规则**：保留\n")
        seedState()
        runner(
            call = { _, _, _ -> MemoryMaintenanceRunner.ModelOutcome.Failed("503", "unavailable") },
        ).runOnce()
        assertEquals(
            "a failed batch must leave the published rules byte-identical",
            "## Rollup 2026-08-01\n\n### 约定\n\n- **旧规则**：保留\n",
            rollupFile().readText(),
        )
    }

    @Test
    fun unusableAnswer_publishesNothing() = runBlocking {
        setup()
        seedState()
        val outcome = runner(
            call = { _, _, _ -> MemoryMaintenanceRunner.ModelOutcome.Answer("这不是 JSON") },
        ).runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        assertFalse(rollupFile().exists())
    }

    @Test
    fun hallucinatedSource_publishesNothing() = runBlocking {
        setup()
        seedState()
        val outcome = runner(
            call = { _, _, _ ->
                MemoryMaintenanceRunner.ModelOutcome.Answer(
                    """{"rules":[{"text":"凭空规则","sources":["2020-01-01.md"],"quote":"x"}]}""",
                )
            },
        ).runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        assertFalse(rollupFile().exists())
    }

    @Test
    fun sourceChangedDuringCall_invalidatesTheAnswer() = runBlocking {
        setup()
        seedState()
        val outcome = runner(
            call = { _, _, user ->
                // The user writes to the log while the model is answering.
                File(memoryDir, "2026-09-01.md").appendText(
                    "\n<!-- 2026-09-01 23:00:00 -->\n## 新增\n用户确认：新规则\n",
                )
                val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
            },
        ).runOnce()

        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        assertTrue(outcome.detail.contains("source changed"))
        assertFalse("a stale batch must not publish", rollupFile().exists())
    }

    // ── claims ───────────────────────────────────────────────────────────

    @Test
    fun expiredClaim_isTakenOver() = runBlocking {
        setup()
        stateFile.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = true,
                    primaryEntryId = "primary",
                    fallbackEntryIds = listOf("fallback"),
                    pendingSinceMs = 1L,
                    callsDay = "2026-09-03",
                    claim = MemoryMaintenanceModel.Claim(
                        generation = 0L,
                        sources = listOf("2026-09-01.md"),
                        sourceHashes = mapOf("2026-09-01.md" to "deadbeef"),
                        startedAtMs = nowMs - 10_000_000L,
                        leaseUntilMs = nowMs - 1L,
                        attempt = 1,
                        modelEntryId = "primary",
                    ),
                ),
            ),
        )
        var calls = 0
        val outcome = runner(
            call = { _, _, user ->
                calls++
                val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
            },
        ).runOnce()
        assertEquals(1, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
    }

    @Test
    fun liveClaim_blocksASecondCycle() = runBlocking {
        setup()
        stateFile.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = true,
                    primaryEntryId = "primary",
                    pendingSinceMs = 1L,
                    callsDay = "2026-09-03",
                    claim = MemoryMaintenanceModel.Claim(
                        generation = 0L,
                        sources = listOf("2026-09-01.md"),
                        sourceHashes = mapOf("2026-09-01.md" to "live"),
                        startedAtMs = nowMs,
                        leaseUntilMs = nowMs + 60_000L,
                        attempt = 1,
                        modelEntryId = "primary",
                    ),
                ),
            ),
        )
        var calls = 0
        val outcome = runner(
            call = { _, _, _ -> calls++; MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
        ).runOnce()
        assertEquals("only one effective batch at a time", 0, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_RUNNING, outcome.status)
    }

    // ── manual path ──────────────────────────────────────────────────────

    @Test
    fun manualRun_bypassesThresholdsButNotModelSelection() = runBlocking {
        memoryDir = tmp.newFolder("memory")
        stateFile = File(tmp.newFolder("state"), MemoryMaintenanceStore.FILE_NAME)
        writeLog("2026-09-01.md", "2026-09-01", 2, "甲")
        seedState(primary = "primary")

        var calls = 0
        val outcome = runner(
            call = { _, _, user ->
                calls++
                val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
            },
        ).runManual()

        assertEquals(1, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
    }

    @Test
    fun manualRun_noPending_answersHonestly() = runBlocking {
        setup()
        seedState()
        // Publish once so everything is covered...
        runner(
            call = { _, _, user ->
                val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
            },
        ).runOnce()
        // ...then ask again by hand.
        val outcome = runner(
            call = { _, _, _ -> MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
        ).runManual()
        assertEquals(MemoryMaintenanceModel.STATUS_NEVER, outcome.status)
        assertTrue(outcome.detail.contains("no undistilled"))
    }

    @Test
    fun stateIsPersistedAcrossRunnerInstances() = runBlocking {
        setup()
        seedState()
        runner(
            call = { _, _, user ->
                val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
            },
        ).runOnce()

        val fresh = runner(
            call = { _, _, _ -> MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
        ).loadState()
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, fresh.lastStatus)
        assertEquals(1L, fresh.generation)
        assertNull(fresh.claim)
    }

    // ── parked batches must stay parked ──────────────────────────────────
    //
    // [fix after CI run 47047997827] `afterFailure` writes `nextAttemptAtMs = 0`
    // for a non-retryable failure (auth, unusable answer) and for an exhausted
    // retry budget, and `decide()` reads 0 as "no backoff armed". Nothing else
    // gates the trigger, so the parked batch was re-attempted on EVERY
    // foreground resume — one paid call each time, forever, for a batch whose
    // outcome cannot change until the user edits the sources or fixes the
    // credential. These two arms pin "parked means parked" at the loop level;
    // the state-level arm lives in MemoryMaintenanceModelTest.

    @Test
    fun authFailure_isNotRetriedOnTheNextCycle() = runBlocking {
        setup()
        seedState()
        var calls = 0
        val first = runner(
            call = { _, _, _ ->
                calls++
                MemoryMaintenanceRunner.ModelOutcome.Failed("invalid_api_key", "401 unauthorized")
            },
        ).runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, first.status)
        assertEquals(1, calls)

        // Same sources, same day, one resume later: nothing may be sent.
        nowMs += 5 * 60_000L
        val second = runner(
            call = { _, _, _ -> calls++; MemoryMaintenanceRunner.ModelOutcome.Answer("{}") },
        ).runOnce()
        assertEquals(
            "an auth failure is a configuration problem: re-sending it on every " +
                "resume is a paid no-op that can never succeed",
            1,
            calls,
        )
        // [maint-visibility-1205] The cycle that actually spent the call still
        // reports failed; a later idle cycle reports parked (waiting work, not a
        // fresh failure).
        assertEquals(MemoryMaintenanceModel.STATUS_PARKED, second.status)
    }

    @Test
    fun editingAParkedSource_releasesTheBatch() = runBlocking {
        setup()
        seedState()
        var calls = 0
        runner(
            call = { _, _, _ ->
                calls++
                MemoryMaintenanceRunner.ModelOutcome.Failed("invalid_api_key", "401 unauthorized")
            },
        ).runOnce()
        assertEquals(1, calls)

        // The user fixes the log (the other action the parking message names).
        writeLog("2026-09-02.md", "2026-09-02", 25, "乙改")

        val outcome = runner(
            call = { _, _, user ->
                calls++
                val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(answerFor(names))
            },
        ).runOnce()

        assertEquals("an edited source must be attemptable again", 2, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
    }

    @Test
    fun exhaustedRetries_stopSendingAndTheStatusStaysHonest() = runBlocking {
        setup()
        // No fallback: one model call per attempt, so "attempts" and "calls"
        // are the same number and the arm measures the retry budget alone.
        seedState(fallbacks = emptyList())
        var calls = 0
        val call: suspend (String, String, String) -> MemoryMaintenanceRunner.ModelOutcome =
            { _, _, _ -> calls++; MemoryMaintenanceRunner.ModelOutcome.Failed("503", "unavailable") }

        // MAX_ATTEMPTS_PER_BATCH real attempts, each after the armed backoff.
        repeat(MemoryMaintenancePolicy.MAX_ATTEMPTS_PER_BATCH) {
            runner(call = call).runOnce()
            nowMs += 61 * 60_000L  // past the longest backoff step
        }
        val spent = calls
        assertEquals(MemoryMaintenancePolicy.MAX_ATTEMPTS_PER_BATCH, spent)

        // Out of attempts: the batch is parked until the sources change.
        val parked = runner(call = call).runOnce()
        assertEquals(
            "a batch that exhausted its attempts must not keep calling the provider",
            spent,
            calls,
        )
        // [maint-visibility-1205] Parked, not failed: the attempts are spent
        // and nothing will be sent until the sources change.
        assertEquals(MemoryMaintenanceModel.STATUS_PARKED, parked.status)
    }

    // ── [maintenance-ux-1203] truncation is named, not blamed on the parser ──
    // [maint-shard-1205] …and it is no longer a dead end: a cut answer now
    // starts a split instead of parking the source forever.

    @Test
    fun truncatedEmptyAnswer_splitsInsteadOfParking() = runBlocking {
        setup()
        seedState(fallbacks = emptyList())
        val outcome = runner(
            // What a reasoning model actually returned on 2026-12-03: zero
            // content characters, finish_reason=length.
            call = { _, _, _ ->
                MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true)
            },
        ).runOnce()

        // Not "failed": the bytes are not unusable, the batch was too big. The
        // cycle records a split and the next one sends the first slice.
        assertEquals(MemoryMaintenanceModel.STATUS_ACCUMULATING, outcome.status)
        assertTrue(
            "the status must name the output ceiling, not blame the parser: ${outcome.detail}",
            outcome.detail.contains("output_ceiling") || outcome.detail.contains("split"),
        )
        assertFalse(
            "a budget failure must not be reported as a JSON problem: ${outcome.detail}",
            outcome.detail.contains("NOT_JSON"),
        )
        val progress = MemoryMaintenanceModel.shardProgressFor(
            MemoryMaintenanceModel.State().let { _ ->
                // Read what the cycle persisted: a split must be resumable.
                runner(call = { _, _, _ -> MemoryMaintenanceRunner.ModelOutcome.Answer("") })
                    .loadState()
            },
            "2026-09-01.md",
            MemoryMaintenanceModel.hashOf(File(memoryDir, "2026-09-01.md").readBytes()),
        )
        assertTrue("the cut source must carry a resumable split plan", progress != null && !progress.complete)
    }

    @Test
    fun truncatedJsonAnswer_alsoSplits() = runBlocking {
        setup()
        seedState(fallbacks = emptyList())
        val outcome = runner(
            // JSON cut mid-object: parseable-looking, still the same cause.
            call = { _, _, _ ->
                MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[{\"text\":\"half", truncated = true)
            },
        ).runOnce()

        assertEquals(MemoryMaintenanceModel.STATUS_ACCUMULATING, outcome.status)
        assertTrue(
            "a half-written answer at the ceiling must say so: ${outcome.detail}",
            outcome.detail.contains("output_ceiling") || outcome.detail.contains("split"),
        )
    }

    @Test
    fun aSingleEntrySourceStillParksBecauseThereIsNothingToSplit() = runBlocking {
        // The split is not a blanket "never fail": one entry that overruns the
        // ceiling is a real limit, and it must still park (not loop forever).
        memoryDir = tmp.newFolder("memory-one")
        stateFile = File(tmp.newFolder("state-one"), MemoryMaintenanceStore.FILE_NAME)
        writeLog("2026-09-01.md", "2026-09-01", 1, "甲")
        // Force the trigger: one entry is below every threshold, so without an
        // aged pending clock the cycle would simply wait (accumulating) and the
        // model would never be called.
        seedState(fallbacks = emptyList(), pendingSinceMs = nowMs - MemoryMaintenancePolicy.MAX_WAIT_MS)
        val outcome = runner(
            call = { _, _, _ -> MemoryMaintenanceRunner.ModelOutcome.Answer("", truncated = true) },
        ).runOnce()
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        assertTrue("the reason must still name the ceiling", outcome.detail.contains("output_ceiling"))
    }

    @Test
    fun untruncatedBadJson_stillReportsTheParser() = runBlocking {
        // Guard against over-correction: a model that finished normally and
        // simply answered with prose must keep the honest parser message.
        setup()
        seedState(fallbacks = emptyList())
        val outcome = runner(
            call = { _, _, _ ->
                MemoryMaintenanceRunner.ModelOutcome.Answer("I could not find any rules.")
            },
        ).runOnce()

        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        assertTrue(
            "a finished answer with no JSON must still report the parser: ${outcome.detail}",
            outcome.detail.contains("NOT_JSON"),
        )
        assertFalse(
            "a normal finish must not be labelled a ceiling cut: ${outcome.detail}",
            outcome.detail.contains("output_ceiling"),
        )
    }

    @Test
    fun outputCeilingIsClassifiedAsContentFailureNotRouteFailure() {
        // Not transferable: the next model on the same ceiling would fail the
        // same way, and a transferable code would make the loop spend a second
        // paid call on it.
        assertEquals(
            MemoryMaintenanceModel.FailKind.BAD_OUTPUT,
            MemoryMaintenanceModel.classifyFailure(
                "output_ceiling",
                "model hit the 8192-token output ceiling with no visible text",
            ),
        )
        assertFalse(
            MemoryMaintenanceModel.isTransferable(MemoryMaintenanceModel.FailKind.BAD_OUTPUT),
        )
    }
}
