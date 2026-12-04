package com.rikkaminis.app.workspace

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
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
 * [gpt62-memory-1204 / M-03 + M-05 + M-06]
 *
 * M-03 — a publish that fails ANYWHERE must take the same recoverable exit.
 * The read of the old MEMORY-ROLLUP.md used to sit outside the `try` that
 * guarded only `atomicWrite`, so an I/O error there escaped `publish()` and
 * `runOnce()` with no `afterFailure`, no claim release and no failure counter —
 * after a provider call that was already paid for and already debited. The
 * claim then stayed RUNNING until its lease expired, and the next cycle found
 * the same undistilled sources and paid again.
 *
 * The decisive fixture is therefore: coverage and source reads succeed, the
 * provider succeeds, and ONLY the publish-stage reader throws. That is exactly
 * the shape the previous test suite could not express (it faulted the reader
 * BEFORE the call).
 *
 * M-05 — a state file that EXISTS but is empty is a truncated ledger, not a
 * fresh install. It used to decode to defaults, which `syncConfig` then
 * overwrote with the user's prefs: coverage, the call budget and a live claim
 * all vanished and every old log was re-billed.
 *
 * M-06 — the publish fence must read the REAL consent source. The state file
 * only learns about the switch at the next `syncConfig`, so a user who turned
 * outbound AI off mid-call used to get the late answer published anyway.
 */
class MemoryMaintenancePublishFailureTest {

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
        calls: IntArray,
        reader: (File) -> String = File::readText,
        writer: (File, String) -> Unit = MemoryMaintenanceFileOps::replace,
        consent: () -> Boolean? = { null },
        clock: () -> Long = { now },
    ) = MemoryMaintenanceRunner(
        memoryDir = dir,
        stateFile = state,
        modelCall = { _, _, _ -> calls[0]++; answer },
        clock = clock,
        availableEntryIds = { setOf("primary") },
        log = {},
        atomicWrite = writer,
        readText = reader,
        liveConsentEnabled = consent,
    )

    // ── M-03 ─────────────────────────────────────────────────────────────

    /**
     * The exact shape the audit asked for: coverage + source reads and the
     * provider call all succeed; only the publish-stage read of
     * MEMORY-ROLLUP.md fails.
     */
    private fun publishOnlyReadFailure(dir: File, state: File, calls: IntArray): MemoryMaintenanceRunner {
        val rollup = File(dir, MemoryRollupEngine.ROLLUP_FILE)
        var publishReadAttempts = 0
        return runner(dir, state, calls, reader = { f ->
            if (f == rollup) {
                // First read (coverage, before the call) succeeds; the read
                // INSIDE publish() — after the provider answered — throws.
                publishReadAttempts++
                if (publishReadAttempts >= 2) throw IOException("read denied during publish")
            }
            f.readText()
        })
    }

    @Test
    fun publishStageReadFailure_releasesClaimAndRecordsTheFailure() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        // A pre-existing rollup file so coverage reads it before the call.
        val rollup = File(dir, MemoryRollupEngine.ROLLUP_FILE)
        rollup.writeText("## Rollup 2026-08-01\n\n- 旧规则\n")
        val before = rollup.readText()
        val calls = intArrayOf(0)

        val outcome = publishOnlyReadFailure(dir, state, calls).runOnce()

        assertEquals("exactly one paid call", 1, calls[0])
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        val after = MemoryMaintenanceRunner(dir, state, { _, _, _ -> answer }, { now }, { setOf("primary") }).loadState()
        assertNull(
            "a publish failure must release the claim — otherwise the batch looks RUNNING " +
                "until its lease expires and the next cycle takes it over",
            after.claim,
        )
        assertEquals(
            "the failure must be counted, not silently dropped",
            1,
            after.consecutiveFailures,
        )
        assertTrue("the reason must name the file", after.lastError.contains("MEMORY-ROLLUP.md"))
        assertEquals(
            "the previous rules must be untouched byte for byte",
            before,
            rollup.readText(),
        )
        assertEquals("coverage must not advance", 0L, after.generation)
        assertEquals("the paid call is still debited", 1, after.callsToday)
    }

    @Test
    fun aPublishFailureIsBounded_notAPaidCallPerResume() = runBlocking {
        // The old defect was UNBOUNDED: no failure record at all, so the claim
        // survived to its lease expiry and every following resume could take
        // the batch over and pay again, forever.
        //
        // [memory-reliability-core-1204] The paid answer is persisted the
        // moment it arrives, so a publish failure retries LOCALLY for as long
        // as the disk stays broken: the provider is called ONCE no matter how
        // many resumes happen, and the batch never returns to the queue as
        // spendable work.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        val rollup = File(dir, MemoryRollupEngine.ROLLUP_FILE)
        rollup.writeText("## Rollup 2026-08-01\n\n- 旧规则\n")
        val calls = intArrayOf(0)
        // The ledger write never succeeds: a full/denied disk does not fix
        // itself, and this arm is about what the loop does while it is broken.
        val brokenWriter: (File, String) -> Unit = { f, content ->
            if (f == rollup) throw IOException("write denied for publish")
            MemoryMaintenanceFileOps.replace(f, content)
        }

        runner(dir, state, calls, writer = brokenWriter).runOnce()
        assertEquals(1, calls[0])

        var clock = now
        val failing = MemoryMaintenanceRunner(
            dir, state,
            { _, _, _ -> calls[0]++; answer },
            { clock }, { setOf("primary") }, {},
            brokenWriter,
        )
        repeat(MemoryMaintenancePolicy.MAX_ATTEMPTS_PER_BATCH + 3) {
            clock += 25L * 60L * 60L * 1000L
            failing.runOnce()
        }

        assertEquals(
            "the same bytes must stop being bought: the paid answer is resumed " +
                "locally, so no number of resumes can resurrect a second call",
            1,
            calls[0],
        )
        val after = MemoryMaintenanceRunner(dir, state, { _, _, _ -> answer }, { clock }, { setOf("primary") }).loadState()
        assertTrue("the batch is parked on the exact bytes", after.parkedHashes.isNotEmpty())
        assertNull("no claim is left dangling", after.claim)
        assertEquals(
            "the previous rules are still untouched",
            "## Rollup 2026-08-01\n\n- 旧规则\n",
            rollup.readText(),
        )
        assertTrue(
            "an open receipt is kept for the local retry: ${after.lastError}",
            after.phase == "publish_pending",
        )

        // The other half of the contract: once the disk works again the SAME
        // paid answer must be published locally — "stops buying" alone would
        // also be satisfied by never publishing at all.
        val healed = MemoryMaintenanceRunner(dir, state, { _, _, _ ->
            calls[0]++
            answer
        }, { clock }, { setOf("primary") })
        healed.runOnce()
        assertEquals("the healed cycle publishes without a second call", 1, calls[0])
        assertTrue(
            "the retained answer must reach the document: ${healed.loadState().lastError}",
            rollup.readText().contains("规则已落地"),
        )
        assertNull(healed.loadState().claim)
    }

    @Test
    fun anEditReleasesTheBatchAfterAPublishFailure() = runBlocking {
        // Parking must not become a one-way door: editing the log is the
        // user's "try again" gesture.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        File(dir, MemoryRollupEngine.ROLLUP_FILE).writeText("## Rollup 2026-08-01\n\n- 旧规则\n")
        val calls = intArrayOf(0)
        publishOnlyReadFailure(dir, state, calls).runOnce()
        assertEquals(1, calls[0])

        File(dir, "2026-09-01.md").appendText("\n\n<!-- 2026-09-01 11:00:00 -->\n## 新增\n用户确认：新规则\n")
        val later = now + 25L * 60L * 60L * 1000L
        runner(dir, state, calls, clock = { later }).runOnce()
        assertEquals("an edited source is legitimate new work", 2, calls[0])
    }

    @Test
    fun cancellationDuringPublish_isNotRecordedAsAPublishFailure() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        val rollup = File(dir, MemoryRollupEngine.ROLLUP_FILE)
        rollup.writeText("## Rollup 2026-08-01\n\n- 旧规则\n")
        val calls = intArrayOf(0)
        var propagated = false
        val r = runner(dir, state, calls, writer = { _, _ ->
            throw CancellationException("user stopped")
        })
        try {
            r.runOnce()
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue(
            "cancellation means stop, not 'the disk failed' — converting it would arm a retry " +
                "for a batch nobody is running",
            propagated,
        )
    }

    // ── M-05 ─────────────────────────────────────────────────────────────

    @Test
    fun anEmptyExistingStateFile_failsClosedInsteadOfResettingTheLedger() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        // A real ledger that was truncated to zero bytes.
        state.writeText("")
        val calls = intArrayOf(0)
        val r = runner(dir, state, calls)

        var threw = false
        try {
            r.runOnce()
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(
            "an empty file that EXISTS is a truncated ledger; resetting it silently would " +
                "restore consent from prefs and re-bill every old log",
            threw,
        )
        assertEquals("no provider call on a corrupt ledger", 0, calls[0])
        assertEquals("the corrupt file must be left for inspection", "", state.readText())
        assertFalse(File(dir, MemoryRollupEngine.ROLLUP_FILE).exists())
    }

    @Test
    fun aMissingStateFile_isStillAFreshInstall() = runBlocking {
        // The distinction M-05 exists for: "never created" must keep working.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state-never-created.json")
        assertFalse(state.exists())
        val r = runner(dir, state, intArrayOf(0))
        assertEquals(MemoryMaintenanceModel.State(), r.loadState())
    }

    @Test
    fun aWhitespaceOnlyStateFile_isAlsoTreatedAsCorrupt() {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        state.writeText("   \n\t\n")
        var threw = false
        try {
            runner(dir, state, intArrayOf(0)).loadState()
        } catch (_: IOException) {
            threw = true
        }
        assertTrue("whitespace is a blank ledger, not a fresh one", threw)
    }

    // ── M-06 ─────────────────────────────────────────────────────────────

    @Test
    fun consentRevokedInPrefsMidCall_fencesThePublish() = runBlocking {
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        var pref = true
        val calls = intArrayOf(0)
        // The state file still says aiEnabled = true — that is the whole point:
        // it is only refreshed at cycle start.
        val r = runner(dir, state, calls, consent = { pref }).let { built ->
            MemoryMaintenanceRunner(
                dir, state,
                { _, _, _ -> pref = false; calls[0]++; answer },  // user flips the switch
                { now }, { setOf("primary") }, {},
                MemoryMaintenanceFileOps::replace, File::readText,
                { pref },
            )
        }
        val outcome = r.runOnce()

        assertFalse(
            "the user turned outbound AI off while the request was in flight — publishing the " +
                "late answer would send rules derived from content they just revoked",
            File(dir, MemoryRollupEngine.ROLLUP_FILE).exists(),
        )
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, outcome.status)
        assertEquals(1, calls[0])
        val after = MemoryMaintenanceRunner(dir, state, { _, _, _ -> answer }, { now }, { setOf("primary") }).loadState()
        assertNull("the fenced batch must not leave a live claim", after.claim)
        assertTrue(
            "the state file must still say enabled — the fence reads the preference, it does " +
                "not rewrite consent",
            after.aiEnabled,
        )
    }

    @Test
    fun aNullLiveConsent_fallsBackToThePersistedState() = runBlocking {
        // Callers with no live source (tests, previews) must keep the old,
        // conservative behaviour rather than failing open.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state) { it.copy(aiEnabled = false) }
        val calls = intArrayOf(0)
        val outcome = runner(dir, state, calls, consent = { null }).runOnce()
        assertEquals(0, calls[0])
        assertEquals(MemoryMaintenanceModel.STATUS_DISABLED, outcome.status)
    }

    @Test
    fun liveConsentStillOn_publishesNormally() = runBlocking {
        // Negative control for the fence: it must not block a legitimate run.
        val dir = tmp.newFolder("memory")
        seedLog(dir)
        val state = File(tmp.root, "state.json")
        seedState(state)
        val calls = intArrayOf(0)
        val outcome = runner(dir, state, calls, consent = { true }).runOnce()
        assertEquals(1, calls[0])
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
        assertNotNull(File(dir, MemoryRollupEngine.ROLLUP_FILE).takeIf { it.exists() })
    }
}
