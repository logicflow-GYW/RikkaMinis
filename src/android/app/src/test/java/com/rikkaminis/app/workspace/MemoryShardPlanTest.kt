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
 * [maint-shard-1205] A source that is too big for one answer must still finish.
 *
 * The defect this pins (seen on device 2026-12-05): the 2026-12-04 log was 33
 * entries / ~42.8k chars, the model's answer was cut at the 8192-token ceiling,
 * and the batch was parked with release condition "edit the source" — forever,
 * because the same bytes get cut again. Splitting turns that dead end into
 * several small publishes.
 *
 * These arms run the REAL runner over REAL files; only the provider is fake, so
 * they exercise the same cycle that runs on every resume.
 */
class MemoryShardPlanTest {
    @get:Rule val tmp = TemporaryFolder()
    private var nowMs = 1_788_393_600_000L

    private fun writeLog(dir: File, name: String, date: String, entries: Int) {
        val sb = StringBuilder()
        for (i in 1..entries) {
            sb.append("<!-- $date 10:%02d:00 -->\n".format(i % 60))
            sb.append("## 条目$i\n")
            sb.append("用户确认：规则$i 已落地，纪律必须遵守\n\n")
        }
        File(dir, name).writeText(sb.toString())
    }

    private fun runner(
        dir: File,
        state: File,
        call: suspend (String, String, String) -> MemoryMaintenanceRunner.ModelOutcome,
    ) = MemoryMaintenanceRunner(
        memoryDir = dir,
        stateFile = state,
        modelCall = call,
        clock = { nowMs },
        availableEntryIds = { setOf("p") },
    )

    private fun seed(state: File) {
        state.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = true, primaryEntryId = "p", fallbackEntryIds = emptyList(),
                    pendingSinceMs = nowMs - MemoryMaintenancePolicy.MAX_WAIT_MS,
                    callsDay = "2026-09-03",
                ),
            ),
        )
    }

    // ── the plan itself ──────────────────────────────────────────────────

    @Test
    fun shardsCoverEveryEntryExactlyOnce() {
        val text = (1..33).joinToString("\n\n") { "<!-- 2026-12-04 10:00:00 -->\n## 条目$it\n规则$it" }
        val entries = MemoryRollupEngine.extractEntries(text)
        assertEquals(33, entries.size)
        val seen = mutableListOf<Int>()
        var offset = 0
        while (true) {
            val shard = MemoryShardPlan.at("2026-12-04.md", "h", entries, offset) ?: break
            assertEquals("a shard never exceeds the size", true, shard.entries <= MemoryShardPlan.ENTRIES_PER_SHARD)
            seen.addAll(shard.from until shard.to)
            offset = shard.to
        }
        assertEquals("every entry is covered exactly once", (0 until 33).toList(), seen)
        assertEquals("the plan ends exactly at the end", 33, offset)
    }

    @Test
    fun shardTextIsTheSameTextTheValidatorWillSearch() {
        // The quote check looks for the quote inside the batch text, so a shard
        // must re-render the entry verbatim — marker included.
        val body = "<!-- 2026-12-04 10:00:00 -->\n## 条目1\n用户确认：纪律必须遵守"
        val entries = MemoryRollupEngine.extractEntries(body)
        val shard = MemoryShardPlan.at("2026-12-04.md", "h", entries, 0)!!
        assertTrue(shard.text.contains("用户确认：纪律必须遵守"))
        assertTrue(shard.text.contains("<!-- 2026-12-04 10:00:00 -->"))
    }

    @Test
    fun halvingStopsAtOneEntry() {
        assertEquals(4, MemoryShardPlan.smallerThan(8))
        assertEquals(1, MemoryShardPlan.smallerThan(2))
        assertNull("a single entry cannot be split further", MemoryShardPlan.smallerThan(1))
    }

    @Test
    fun progressRoundTripsThroughTheStateFile() {
        val dir = tmp.newFolder("mem")
        val state = File(tmp.newFolder("st"), MemoryMaintenanceStore.FILE_NAME)
        val next = MemoryMaintenanceModel.advanceShard(
            MemoryMaintenanceModel.State(), "2026-12-04.md", "hash", nextEntry = 16, total = 33, perShard = 8,
        )
        state.writeText(MemoryMaintenanceStore.encode(next))
        val loaded = MemoryMaintenanceStore.decode(state.readText()).state!!
        val p = loaded.shards.getValue("2026-12-04.md")
        assertEquals(16, p.nextEntry)
        assertEquals(33, p.totalEntries)
        assertEquals(8, p.perShard)
        assertFalse(p.complete)
    }

    @Test
    fun editingTheSourceInvalidatesTheProgress() {
        // The offset is only meaningful for the bytes it was measured on.
        val state = MemoryMaintenanceModel.advanceShard(
            MemoryMaintenanceModel.State(), "a.md", "old-hash", nextEntry = 8, total = 16, perShard = 8,
        )
        assertNotNull(MemoryMaintenanceModel.shardInProgress(state, "a.md", "old-hash"))
        assertNull(MemoryMaintenanceModel.shardInProgress(state, "a.md", "new-hash"))
    }

    // ── the cycle ────────────────────────────────────────────────────────

    @Test
    fun aCutAnswerSplitsAndTheSourceFinishesWithoutEditingIt() = runBlocking {
        val dir = tmp.newFolder("mem")
        val state = File(tmp.newFolder("st"), MemoryMaintenanceStore.FILE_NAME)
        writeLog(dir, "2026-09-01.md", "2026-09-01", 25)
        seed(state)
        var calls = 0
        // First call: always cut. Later calls: a valid answer for the slice.
        val r = runner(dir, state) { _, _, user ->
            calls++
            if (calls == 1) {
                MemoryMaintenanceRunner.ModelOutcome.Answer("{\"rules\":[", truncated = true)
            } else {
                val names = Regex("SOURCE (\\S+)").findAll(user).map { it.groupValues[1] }.toList()
                MemoryMaintenanceRunner.ModelOutcome.Answer(
                    """{"rules":[{"text":"规则${calls}","sources":["${names.first()}"],"quote":"纪律必须遵守"}]}""",
                )
            }
        }
        val first = r.runOnce()
        assertEquals("a cut answer is not a failure", MemoryMaintenanceModel.STATUS_ACCUMULATING, first.status)
        assertTrue("the split must be recorded", calls == 1)

        // Keep cycling: every shard publishes, and the source eventually stops
        // being pending WITHOUT anyone touching the file.
        var guard = 0
        while (guard++ < 20) {
            val o = r.runOnce()
            if (o.status == MemoryMaintenanceModel.STATUS_NEVER) break
            nowMs += 60_000L
        }
        val st = r.loadState()
        val progress = st.shards["2026-09-01.md"]
        assertTrue("the split must complete, not stall: $progress", progress == null || progress.complete)
        val file = File(dir, "MEMORY-ROLLUP.md")
        assertTrue("rules must actually land", file.exists() && file.readText().contains("规则"))
        val committed = MemoryRollupDocument.parse(file.readText()).commits
        assertTrue("more than one shard must have committed", committed.size >= 2)
        assertTrue("every shard records its range", committed.all { it.isShard && it.shardTotal == 25 })
        assertEquals("the last shard ends the source", 25, committed.last().shardTo)
    }

    @Test
    fun aShardCommitNeverClaimsTheWholeSourceAsCovered() {
        // The trap this guards: a first-shard commit reading as "published" would
        // stop the source after one eighth of it, silently.
        val commit = MemoryRollupDocument.VersionCommit(
            "a", 1, 0, mapOf("2026-09-01.md" to "h"), "published",
            shardSource = "2026-09-01.md", shardFrom = 0, shardTo = 8, shardTotal = 25,
        )
        val doc = MemoryRollupDocument.withCommit("", commit, "## Rollup x\n\n- rule")
        assertFalse(
            "a partial shard must not enter the date ledger",
            "2026-09-01" in MemoryRollupDocument.parse(doc).ledgerDates,
        )
        assertEquals(
            "the version decision must keep the source pending",
            "pending",
            MemoryRollupDocument.versionDecision(doc, "2026-09-01.md", "h").disposition,
        )
    }

    @Test
    fun theLastShardDoesClaimTheWholeSource() {
        val commit = MemoryRollupDocument.VersionCommit(
            "a", 1, 0, mapOf("2026-09-01.md" to "h"), "published",
            shardSource = "2026-09-01.md", shardFrom = 16, shardTo = 25, shardTotal = 25,
        )
        val doc = MemoryRollupDocument.withCommit("", commit, "## Rollup x\n\n- rule")
        assertTrue("the last shard speaks for the whole source",
            "2026-09-01" in MemoryRollupDocument.parse(doc).ledgerDates)
        assertEquals("published", MemoryRollupDocument.versionDecision(doc, "2026-09-01.md", "h").disposition)
    }

    @Test
    fun aShardIsSentEvenWhenThePendingSetIsBelowEveryThreshold() = runBlocking {
        // The remainder of a paid batch must not wait for 20 new entries.
        val dir = tmp.newFolder("mem")
        val state = File(tmp.newFolder("st"), MemoryMaintenanceStore.FILE_NAME)
        writeLog(dir, "2026-09-01.md", "2026-09-01", 25)
        // Fresh state: nothing pending by threshold, only the split.
        val hash = MemoryMaintenanceModel.hashOf(File(dir, "2026-09-01.md").readBytes())
        state.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = true, primaryEntryId = "p", fallbackEntryIds = emptyList(),
                    callsDay = "2026-09-03",
                    shards = mapOf("2026-09-01.md" to MemoryMaintenanceModel.ShardProgress(
                        "2026-09-01.md", hash, nextEntry = 8, totalEntries = 25, perShard = 8)),
                ),
            ),
        )
        // Seed the source record the way a real cycle would: a first shard already
        // published, so `needsAutomaticSend` must keep returning true for the
        // remainder. Without this record the arm would pass for the wrong reason
        // (a never-seen source is pending anyway) and could not catch the defect.
        state.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = true, primaryEntryId = "p", fallbackEntryIds = emptyList(),
                    callsDay = "2026-09-03",
                    sources = listOf(MemoryMaintenanceModel.SourceState(
                        "2026-09-01.md", publishedHash = null, observedHash = hash,
                        versionHash = hash, disposition = "partial")),
                    shards = mapOf("2026-09-01.md" to MemoryMaintenanceModel.ShardProgress(
                        "2026-09-01.md", hash, nextEntry = 8, totalEntries = 25, perShard = 8)),
                ),
            ),
        )
        var calls = 0
        val o = runner(dir, state) { _, _, user ->
            calls++
            val names = Regex("SOURCE (\\S+)").findAll(user).map { it.groupValues[1] }.toList()
            MemoryMaintenanceRunner.ModelOutcome.Answer(
                """{"rules":[{"text":"规则","sources":["${names.first()}"],"quote":"纪律必须遵守"}]}""",
            )
        }.runOnce()
        assertEquals("the remaining shard must be sent", 1, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, o.status)
    }

    // ── coverage honesty ────────────────────────────────────────────────

    @Test
    fun emptyHeadingsAreReportedSeparatelyFromRealCoverage() {
        // The real corpus shape: a ledger date whose section has no rule claims
        // "distilled" and is never revisited. The count must be visible.
        val raw = """
            <!-- memory-rollup:ledger
            2026-07-31
            2026-08-01
            -->
            <!-- memory-rollup:rules -->

            ## Rollup 2026-07-31

            ## Rollup 2026-08-01

            - a real rule
        """.trimIndent()
        val empty = MemoryMaintenanceModel.ledgerDatesWithoutRules(raw)
        assertEquals(setOf("2026-07-31"), empty)
        assertEquals(2, MemoryRollupDocument.parse(raw).ledgerDates.size)
    }

    @Test
    fun aLedgerDateWithRulesIsNotReportedAsEmpty() {
        val raw = """
            <!-- memory-rollup:ledger
            2026-08-01
            -->
            <!-- memory-rollup:rules -->

            ## Rollup 2026-08-01

            ### 约定

            - a real rule
        """.trimIndent()
        assertTrue(MemoryMaintenanceModel.ledgerDatesWithoutRules(raw).isEmpty())
    }

    // ── upgrading from the OLD policy (the device case) ──────────────────

    /**
     * The state this device actually had after installing the shard build:
     * a park recorded by policy v2 with an output-ceiling reason, AND a source
     * state carrying `versionHash = hash` + `invalid_output`. Both gates block
     * a send; clearing only one leaves the log stuck, which is exactly what was
     * observed ("没有看到预期的行为").
     */
    @Test
    fun aTruncationParkFromTheOldPolicyIsRevisitedAndSplit() = runBlocking {
        val dir = tmp.newFolder("mem-up")
        val state = File(tmp.newFolder("st-up"), MemoryMaintenanceStore.FILE_NAME)
        writeLog(dir, "2026-09-01.md", "2026-09-01", 25)
        val hash = MemoryMaintenanceModel.hashOf(File(dir, "2026-09-01.md").readBytes())
        state.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = true, primaryEntryId = "p", fallbackEntryIds = emptyList(),
                    callsDay = "2026-09-03",
                    pendingSinceMs = 0L,
                    parkedHashes = mapOf("2026-09-01.md" to hash),
                    parked = listOf(MemoryMaintenanceModel.Parked(
                        "2026-09-01.md", hash,
                        "${MemoryMaintenanceModel.REASON_OUTPUT_CEILING}: the model stopped at the ceiling",
                        policyVersion = 2,
                    )),
                    sources = listOf(MemoryMaintenanceModel.SourceState(
                        "2026-09-01.md", observedHash = hash, versionHash = hash,
                        disposition = "invalid_output")),
                ),
            ),
        )
        var calls = 0
        val r = runner(dir, state) { _, _, user ->
            calls++
            val name = Regex("SOURCE (\\S+)").findAll(user).map { it.groupValues[1] }.first()
            MemoryMaintenanceRunner.ModelOutcome.Answer(
                """{"rules":[{"text":"规则$calls","sources":["$name"],"quote":"纪律必须遵守"}]}""",
            )
        }
        val outcome = r.runOnce()
        // The first call after the upgrade must ALREADY be a shard: re-sending the
        // whole log would buy a call that we know gets cut.
        assertEquals(1, calls)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, outcome.status)
        val after = r.loadState()
        val progress = after.shards["2026-09-01.md"]
        assertTrue("the released park must become a split: $progress", progress != null)
        assertTrue("the split must start at the first slice", progress!!.nextEntry <= 8)
        assertTrue("the old park must be gone", after.parkedHashes.isEmpty())
    }

    @Test
    fun aParkFromTheCurrentPolicyIsNotReleased() {
        // Only OLD decisions are revisited: a park the current policy just made
        // is a deliberate "these bytes will not be retried".
        val obs = MemoryMaintenanceModel.SourceObservation("a.md", "h", 100, 25, "x")
        val state = MemoryMaintenanceModel.State(
            parkedHashes = mapOf("a.md" to "h"),
            parked = listOf(MemoryMaintenanceModel.Parked(
                "a.md", "h", "${MemoryMaintenanceModel.REASON_OUTPUT_CEILING}: cut",
                policyVersion = MemoryMaintenanceModel.POLICY_VERSION,
            )),
        )
        val next = MemoryMaintenanceModel.releaseParksSupersededByPolicy(state, listOf(obs))
        assertEquals(state, next)
    }

    @Test
    fun aNonTruncationParkSurvivesThePolicyBump() {
        // "source exceeds the hard cap" is not something sharding can fix; the
        // policy bump must not turn it into a paid call.
        val obs = MemoryMaintenanceModel.SourceObservation("a.md", "h", 100, 25, "x")
        val state = MemoryMaintenanceModel.State(
            parkedHashes = mapOf("a.md" to "h"),
            parked = listOf(MemoryMaintenanceModel.Parked(
                "a.md", "h", "source exceeds batch cap; no data sent", policyVersion = 2,
            )),
        )
        assertEquals(state, MemoryMaintenanceModel.releaseParksSupersededByPolicy(state, listOf(obs)))
    }

    @Test
    fun aSingleEntryParkSurvivesThePolicyBump() {
        // Can't split one entry, so releasing would buy a call that must park again.
        val obs = MemoryMaintenanceModel.SourceObservation("a.md", "h", 100, 1, "x")
        val state = MemoryMaintenanceModel.State(
            parkedHashes = mapOf("a.md" to "h"),
            parked = listOf(MemoryMaintenanceModel.Parked(
                "a.md", "h", "${MemoryMaintenanceModel.REASON_OUTPUT_CEILING}: cut", policyVersion = 2,
            )),
        )
        assertEquals(state, MemoryMaintenanceModel.releaseParksSupersededByPolicy(state, listOf(obs)))
    }

    @Test
    fun anEditedSourceIsNotReleasedByThePolicyBump() {
        // The park is for other bytes; the normal "source changed" path owns it.
        val obs = MemoryMaintenanceModel.SourceObservation("a.md", "newhash", 100, 25, "x")
        val state = MemoryMaintenanceModel.State(
            parkedHashes = mapOf("a.md" to "oldhash"),
            parked = listOf(MemoryMaintenanceModel.Parked(
                "a.md", "oldhash", "${MemoryMaintenanceModel.REASON_OUTPUT_CEILING}: cut", policyVersion = 2,
            )),
        )
        assertEquals(state, MemoryMaintenanceModel.releaseParksSupersededByPolicy(state, listOf(obs)))
    }

    @Test
    fun releasingClearsBOTHgatesOnTheSource() {
        // Two independent gates can stop a send: the park record AND the source
        // state's versionHash/disposition. Clearing only the park still leaves
        // the source "already decided" — the device symptom. This arm asserts
        // the state itself, not just that the cycle eventually moves.
        val obs = MemoryMaintenanceModel.SourceObservation("a.md", "h", 100, 25, "x")
        val state = MemoryMaintenanceModel.State(
            parkedHashes = mapOf("a.md" to "h"),
            parked = listOf(MemoryMaintenanceModel.Parked(
                "a.md", "h", "${MemoryMaintenanceModel.REASON_OUTPUT_CEILING}: cut", policyVersion = 2,
            )),
            sources = listOf(MemoryMaintenanceModel.SourceState(
                "a.md", observedHash = "h", versionHash = "h",
                disposition = "invalid_output", reasons = listOf("output_truncated"))),
        )
        val next = MemoryMaintenanceModel.releaseParksSupersededByPolicy(state, listOf(obs))
        val src = next.sourceFor("a.md")!!
        assertNull("the source must be free to retry", src.versionHash)
        assertEquals("the stale disposition must be gone", "pending", src.disposition)
        assertTrue("the stale reason must be gone", src.reasons.isEmpty())
        assertEquals("the source must become work", true, MemoryMaintenanceModel.needsAutomaticSend(obs, next))
        // and the split is seeded so the first post-upgrade call is already a shard
        assertEquals(0, next.shards.getValue("a.md").nextEntry)
    }

    @Test
    fun aCorruptLedgerStillKeepsEveryParkAndSpendsNothing() = runBlocking {
        // The release must not run before the "ledger unreadable" hard stop:
        // coverage is unprovable there, and clearing a park would re-enable a
        // paid batch on a document nobody can read.
        val dir = tmp.newFolder("mem-corrupt")
        val state = File(tmp.newFolder("st-corrupt"), MemoryMaintenanceStore.FILE_NAME)
        writeLog(dir, "2026-09-01.md", "2026-09-01", 25)
        val hash = MemoryMaintenanceModel.hashOf(File(dir, "2026-09-01.md").readBytes())
        File(dir, "MEMORY-ROLLUP.md").writeText(
            "<!-- memory-rollup:versions-v1\n{not json}\n-->\n<!-- memory-rollup:ledger\n-->\n" +
            "<!-- memory-rollup:rules -->\n\n## Rollup 2026-09-01\n\n- old rule\n",
        )
        state.writeText(
            MemoryMaintenanceStore.encode(
                MemoryMaintenanceModel.State(
                    aiEnabled = true, primaryEntryId = "p", fallbackEntryIds = emptyList(),
                    callsDay = "2026-09-03",
                    parkedHashes = mapOf("2026-09-01.md" to hash),
                    parked = listOf(MemoryMaintenanceModel.Parked(
                        "2026-09-01.md", hash,
                        "${MemoryMaintenanceModel.REASON_OUTPUT_CEILING}: cut", policyVersion = 2)),
                ),
            ),
        )
        var calls = 0
        val o = runner(dir, state) { _, _, _ ->
            calls++
            MemoryMaintenanceRunner.ModelOutcome.Answer("{}")
        }.runOnce()
        assertEquals(0, calls)
        assertEquals(MemoryMaintenanceModel.DISPOSITION_BLOCKED, o.status)
        assertEquals("the park must survive", 1, r1(loadParked(state)))
    }

    private fun loadParked(file: File): Int =
        MemoryMaintenanceStore.decode(file.readText()).state?.parkedHashes?.size ?: -1

    private fun r1(n: Int) = n
}
