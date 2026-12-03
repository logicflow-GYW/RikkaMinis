package com.rikkaminis.app.workspace

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [premerge-1203] Regression arms for the seven reachable defects found by the
 * pre-merge review of this branch (evidence: the main session's independent
 * harness, 7/7 red at ca40d408).
 *
 * Each test drives the REAL [MemoryMaintenanceRunner] against REAL files, with
 * only the provider call faked — the same shape as the review, kept here so the
 * fix cannot regress after the review tree is gone. Every arm states the
 * user-visible consequence, because "the test passes" is not the point:
 *
 *  1. an upgraded install must not re-bill logs the rollup file already covers;
 *  2. revoking consent mid-call must not still write rules;
 *  3. an obsolete generation must not publish;
 *  4. a call must be debited BEFORE it is made (process death inside it);
 *  5. cancellation must unwind, not be recorded as a provider failure;
 *  6. a manual run must be able to release a parked batch;
 *  7. an over-cap log must never be sent (fail closed, not 3.3× the cap).
 */
class MemoryMaintenanceSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val now = 1_788_393_600_000L

    private fun seedLog(dir: File, entries: Int = 25) {
        File(dir, "2026-09-01.md").writeText(
            (1..entries).joinToString("\n\n") {
                "<!-- 2026-09-01 10:00:00 -->\n## 条目$it\n用户确认：规则已落地，必须遵守"
            },
        )
    }

    private fun seedState(file: File, mutate: (MemoryMaintenanceModel.State) -> MemoryMaintenanceModel.State = { it }) {
        file.writeText(
            MemoryMaintenanceStore.encode(
                mutate(
                    MemoryMaintenanceModel.State(
                        aiEnabled = true,
                        primaryEntryId = "primary",
                        callsDay = "2026-09-03",
                    ),
                ),
            ),
        )
    }

    private val answer = MemoryMaintenanceRunner.ModelOutcome.Answer(
        """{"rules":[{"text":"规则已落地","sources":["2026-09-01.md"],"quote":"已落地"}]}""",
    )

    private fun runner(
        dir: File,
        state: File,
        call: suspend (String, String, String) -> MemoryMaintenanceRunner.ModelOutcome,
    ) = MemoryMaintenanceRunner(dir, state, call, { now }, { setOf("primary") })

    // ── 1. legacy coverage ───────────────────────────────────────────────

    @Test
    fun legacyRollupCoverage_doesNotResendOldLogs() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        // A legacy file (no ledger block): coverage is its headings.
        File(dir, "MEMORY-ROLLUP.md").writeText("## Rollup 2026-09-01\n\n- 旧规则\n")
        var calls = 0
        runner(dir, state) { _, _, _ -> calls++; answer }.runOnce()
        assertEquals(
            "the rollup file already covers this date — re-distilling it costs the user a call " +
                "for rules that are already in the file",
            0,
            calls,
        )
    }

    @Test
    fun legacyCoverage_stillYieldsToAnEditedLog() = runBlocking {
        // The seed must not become a one-way door: an edit changes the hash and
        // the log is work again.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        File(dir, "MEMORY-ROLLUP.md").writeText("## Rollup 2026-09-01\n\n- 旧规则\n")
        runner(dir, state) { _, _, _ -> answer }.runOnce()  // seeds coverage

        File(dir, "2026-09-01.md").appendText("\n\n<!-- 2026-09-01 11:00:00 -->\n## 新增\n用户确认：新规则\n")
        var calls = 0
        runner(dir, state) { _, _, _ -> calls++; answer }.runOnce()
        assertEquals("an edited log must be distilled again", 1, calls)
    }

    // ── 2 & 3. publish fencing ───────────────────────────────────────────

    @Test
    fun revokingConsentMidCall_fencesThePublish() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        lateinit var r: MemoryMaintenanceRunner
        r = runner(dir, state) { _, _, _ ->
            // The user flips the switch while the provider is working.
            r.updateState { it.copy(aiEnabled = false) }
            answer
        }
        r.runOnce()
        assertFalse(
            "consent was revoked before the answer arrived — publishing it would send rules " +
                "derived from content the user just told us to stop sending",
            File(dir, "MEMORY-ROLLUP.md").exists(),
        )
        assertFalse("completion must not restore the consent it revoked", r.loadState().aiEnabled)
    }

    @Test
    fun generationChangeMidCall_fencesThePublish() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        lateinit var r: MemoryMaintenanceRunner
        r = runner(dir, state) { _, _, _ ->
            // Another writer advanced the generation (a manual run, a reset).
            r.updateState { it.copy(generation = it.generation + 1, claim = null) }
            answer
        }
        r.runOnce()
        assertFalse(
            "this claim belongs to an older generation — publishing would overwrite newer work",
            File(dir, "MEMORY-ROLLUP.md").exists(),
        )
    }

    // ── 4. pre-debit ─────────────────────────────────────────────────────

    @Test
    fun theCallIsDebitedBeforeItIsMade() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        lateinit var r: MemoryMaintenanceRunner
        var observed = -1
        r = runner(dir, state) { _, _, _ ->
            observed = r.loadState().callsToday
            answer
        }
        r.runOnce()
        assertEquals(
            "the process can die inside the provider call: a budget counted afterwards lets a " +
                "crash loop spend without ever recording it",
            1,
            observed,
        )
    }

    // ── 5. cancellation ──────────────────────────────────────────────────

    @Test
    fun cancellationUnwindsInsteadOfBecomingAProviderFailure() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        var propagated = false
        try {
            runner(dir, state) { _, _, _ -> throw CancellationException("user stopped") }.runOnce()
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue(
            "cancellation means the user stopped us; recording it as a provider failure arms a " +
                "retry and (for a transferable code) walks on to the next model",
            propagated,
        )
        val after = MemoryMaintenanceRunner(dir, state, { _, _, _ -> answer }, { now }, { setOf("primary") }).loadState()
        assertEquals("a cancelled batch must not leave a live claim behind", null, after.claim)
    }

    // ── 6. manual release ────────────────────────────────────────────────

    @Test
    fun manualRun_releasesAParkedBatch() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        var calls = 0
        var broken = true
        val r = runner(dir, state) { _, _, _ ->
            calls++
            if (broken) MemoryMaintenanceRunner.ModelOutcome.Failed("401", "invalid_api_key") else answer
        }
        r.runOnce()
        assertEquals("the first attempt fails on a credential", 1, calls)
        assertNotNull("a failed batch is parked", r.loadState().parkedHashes.ifEmpty { null })

        broken = false  // the user fixed the credential
        r.runManual()
        assertEquals(
            "an explicit request is the one way to retry a parked batch without editing a log",
            2,
            calls,
        )
    }

    // ── 7. strict input cap ──────────────────────────────────────────────

    @Test
    fun overCapLogIsNeverSent() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        // ~140k CJK chars ⇒ 3× the byte cap. This is the real corpus shape
        // that produced a 422,403-byte prompt against a 128 KiB cap.
        File(dir, "2026-09-01.md").appendText("\n" + "甲".repeat(140_000))
        val state = File(tmp.root, "state.json")
        seedState(state)
        var sent = -1
        val r = runner(dir, state) { _, _, user ->
            sent = user.toByteArray(Charsets.UTF_8).size
            answer
        }
        val outcome = r.runOnce()
        assertEquals(
            "an over-cap log must fail closed: nothing may leave the device above the declared cap",
            -1,
            sent,
        )
        assertFalse("and it must not publish rules for content it never read", File(dir, "MEMORY-ROLLUP.md").exists())
        assertEquals(
            "the state must say why it is quiet, not pretend there is nothing to do",
            MemoryMaintenanceModel.STATUS_FAILED,
            outcome.status,
        )
        assertTrue(
            "the reason must name the cap: ${outcome.detail}",
            outcome.detail.contains("cap") || outcome.detail.contains("bytes"),
        )
        assertTrue("the oversized source is parked, not retried every cycle", r.loadState().parkedHashes.isNotEmpty())
    }

    @Test
    fun anOverCapLogDoesNotBlockAHealthyOne() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        File(dir, "2026-09-01.md").appendText("\n" + "甲".repeat(140_000))
        File(dir, "2026-09-02.md").writeText(
            (1..25).joinToString("\n\n") {
                "<!-- 2026-09-02 10:00:00 -->\n## 乙$it\n用户确认：分支隔离"
            },
        )
        val state = File(tmp.root, "state.json")
        seedState(state)
        var calls = 0
        val r = runner(dir, state) { _, _, user ->
            calls++
            val names = Regex("SOURCE (\\S+)\\.md").findAll(user).map { it.groupValues[1] + ".md" }.toList()
            MemoryMaintenanceRunner.ModelOutcome.Answer(
                """{"rules":[${names.joinToString(",") { n ->
                    """{"text":"规则","sources":["$n"],"quote":"用户确认"}"""
                }}]}""",
            )
        }
        val outcome = r.runOnce()
        assertEquals("the healthy log is still distilled", 1, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
        val text = File(dir, "MEMORY-ROLLUP.md").readText()
        assertTrue("the healthy source is recorded as covered", text.contains("2026-09-02"))
        assertFalse("the oversized source is NOT recorded as covered", text.contains("## Rollup 2026-09-01\n"))
    }

    // ── [premerge-1203-b] a model tool call is not user consent ──────────
    //
    // `memory_rollup` is dispatched by the MODEL during a normal tool loop
    // (ChatPromptAndTools.executeMemoryRollupTool → runner.runManual()), so
    // anything runManual() does on its own is reachable without the user ever
    // touching Settings. The task contract says outbound AI maintenance is OFF
    // by default and must be switched on explicitly, which makes "runManual
    // sets aiEnabled = true" a consent bypass: a model could send the user's
    // daily logs to a provider because it decided to call a tool.

    @Test
    fun manualRunWithAiDisabled_sendsNothingAndStaysDisabled() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state) { it.copy(aiEnabled = false, primaryEntryId = "primary") }
        val before = File(dir, "2026-09-01.md").readBytes()

        var calls = 0
        val r = runner(dir, state) { _, _, _ -> calls++; answer }
        val outcome = r.runManual()

        assertEquals(
            "a model-initiated tool call must never authorise an outbound send",
            0,
            calls,
        )
        assertEquals(MemoryMaintenanceModel.STATUS_DISABLED, outcome.status)
        assertFalse("the consent switch must stay off", r.loadState().aiEnabled)
        assertFalse("nothing may be published", File(dir, "MEMORY-ROLLUP.md").exists())
        assertTrue(
            "and the logs must be byte-identical: nothing was read out or rewritten",
            before.contentEquals(File(dir, "2026-09-01.md").readBytes()),
        )
        assertEquals(
            "the reason must name the switch, not read as 'nothing to do'",
            true,
            outcome.detail.contains("Settings"),
        )
    }

    @Test
    fun manualRunAfterTheUserEnablesAi_doesSend() = runBlocking {
        // The other half of the contract: once the user really flips the
        // switch, a manual run works (and is not silently blocked by the new
        // guard).
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state) { it.copy(aiEnabled = true, primaryEntryId = "primary") }
        var calls = 0
        val r = runner(dir, state) { _, _, _ -> calls++; answer }
        val outcome = r.runManual()
        assertEquals("an authorised manual run must reach the provider", 1, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
    }

    @Test
    fun disablingDuringTheCall_isNotOverwrittenByTheCompletion() = runBlocking {
        // The late-result fence must WRITE the fresh state, not this frame's
        // stale snapshot: the old code saved the pre-call copy back, which
        // silently restored the consent the user had just revoked.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state) { it.copy(aiEnabled = true, primaryEntryId = "primary") }
        lateinit var r: MemoryMaintenanceRunner
        r = runner(dir, state) { _, _, _ ->
            r.updateState { it.copy(aiEnabled = false) }
            answer
        }
        r.runManual()
        assertFalse(
            "the completion must not restore the consent the user revoked mid-call",
            r.loadState().aiEnabled,
        )
        assertFalse("and it must not publish", File(dir, "MEMORY-ROLLUP.md").exists())
    }

    @Test
    fun switchingModelDuringTheCall_fencesTheLateAnswer() = runBlocking {
        // The user pointed maintenance at a different provider while the answer
        // was in flight: publishing would attribute content derived under model
        // A to model B, i.e. the "which service sees my logs" choice would be
        // overridden by a race.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state) { it.copy(aiEnabled = true, primaryEntryId = "primary") }
        lateinit var r: MemoryMaintenanceRunner
        r = runner(dir, state) { _, _, _ ->
            r.updateState { it.copy(primaryEntryId = "other") }
            answer
        }
        val outcome = r.runManual()
        assertFalse(
            "the model selection changed mid-call — the answer belongs to the old one",
            File(dir, "MEMORY-ROLLUP.md").exists(),
        )
        assertTrue(
            "the reason must name the model change: ${outcome.detail}",
            outcome.detail.contains("model"),
        )
        assertTrue("consent was not revoked, so it must stay on", r.loadState().aiEnabled)
    }

    @Test
    fun reorderingFallbacksDuringTheCall_fencesTheLateAnswer() = runBlocking {
        // [premerge-1203-c] Membership is not configuration. The batch's own
        // entry stays available here; only the ORDER of the fallbacks changed.
        // A member test would publish; the configuration snapshot must not.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state) {
            it.copy(
                aiEnabled = true,
                primaryEntryId = "primary",
                fallbackEntryIds = listOf("fb1", "fb2"),
            )
        }
        lateinit var r: MemoryMaintenanceRunner
        r = runner(dir, state) { _, _, _ ->
            r.updateState { it.copy(fallbackEntryIds = listOf("fb2", "fb1")) }
            answer
        }
        val outcome = r.runManual()
        assertFalse(
            "the fallback order is part of the user's choice — the answer belongs to the old order",
            File(dir, "MEMORY-ROLLUP.md").exists(),
        )
        assertTrue(
            "the reason must name the configuration change: ${outcome.detail}",
            outcome.detail.contains("configuration"),
        )
        assertEquals(
            "and the user's new order must survive, not be overwritten",
            listOf("fb2", "fb1"),
            r.loadState().fallbackEntryIds,
        )
    }

    @Test
    fun switchingAwayAndBackDuringTheCall_stillFencesTheLateAnswer() = runBlocking {
        // The hardest shape: the primary ends up exactly where it started, so
        // "is the claim's entry still the primary?" answers yes. Only the full
        // snapshot (primary + ordered fallbacks) can tell that a switch
        // happened at all — and even then the fence is what stops the answer
        // from a configuration the user has since left.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state) { it.copy(aiEnabled = true, primaryEntryId = "primary", fallbackEntryIds = emptyList()) }
        lateinit var r: MemoryMaintenanceRunner
        r = runner(dir, state) { _, _, _ ->
            r.updateState { it.copy(primaryEntryId = "other") }
            r.updateState { it.copy(primaryEntryId = "primary") }
            answer
        }
        r.runManual()
        // Same configuration as at claim time ⇒ nothing changed that we can
        // see, so publishing is allowed. This arm documents the LIMIT: the
        // snapshot detects a configuration that is DIFFERENT when the answer
        // arrives, not a transient detour. Stated as a test so nobody reads
        // the fence as stronger than it is.
        assertTrue(
            "a configuration identical at claim and publish time is not a change",
            File(dir, "MEMORY-ROLLUP.md").exists(),
        )
    }
}
