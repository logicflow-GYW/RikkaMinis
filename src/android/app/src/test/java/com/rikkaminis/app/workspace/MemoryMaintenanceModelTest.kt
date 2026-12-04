package com.rikkaminis.app.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [memory-maintenance-batch-1203] Maintenance loop contract.
 *
 * Four groups, each pinned in both directions:
 *
 *  - **pending**: only a hash change creates work; a re-scan of the same bytes
 *    creates none (the loop is idempotent across restarts);
 *  - **fencing**: a claim from an older generation, or one whose source moved
 *    while the model ran, cannot publish;
 *  - **validation**: a model answer is untrusted — a rule citing an unknown
 *    source, quoting text that is not in that source, or blowing the budget is
 *    dropped, and an answer with no surviving rule is a failure (never an
 *    empty publish);
 *  - **transitions**: publish advances coverage + generation; failure arms
 *    backoff only for retryable errors; the daily budget rolls over alone.
 */
class MemoryMaintenanceModelTest {

    private fun obs(name: String, text: String, entries: Int = 3) =
        MemoryMaintenanceModel.SourceObservation(
            name = name,
            hash = MemoryMaintenanceModel.hashOf(text),
            bytes = text.toByteArray(Charsets.UTF_8).size.toLong(),
            entries = entries,
            text = text,
        )

    private val s1 = obs("2026-09-01.md", "<!-- 2026-09-01 10:00:00 -->\n## 甲\n用户确认：改门前先跑门\n")
    private val s2 = obs("2026-09-02.md", "<!-- 2026-09-02 10:00:00 -->\n## 乙\n纪律：分支隔离\n")

    // ── pending accounting ───────────────────────────────────────────────

    @Test
    fun pendingOf_unpublishedSources_areWork() {
        val pending = MemoryMaintenanceModel.pendingOf(
            listOf(s1, s2),
            MemoryMaintenanceModel.State(),
        )
        assertEquals(listOf("2026-09-01.md", "2026-09-02.md"), pending.sources.map { it.name })
        assertTrue(pending.hasWork)
        assertEquals(6, pending.entries)
    }

    @Test
    fun pendingOf_publishedHashMatch_isNoWork() {
        val state = MemoryMaintenanceModel.State(
            sources = listOf(
                MemoryMaintenanceModel.SourceState("2026-09-01.md", publishedHash = s1.hash),
                MemoryMaintenanceModel.SourceState("2026-09-02.md", publishedHash = s2.hash),
            ),
        )
        val pending = MemoryMaintenanceModel.pendingOf(listOf(s1, s2), state)
        assertFalse("identical bytes must not create work on a rescan", pending.hasWork)
        assertEquals(0, pending.entries)
    }

    @Test
    fun pendingOf_changedHash_isWorkAgain() {
        val state = MemoryMaintenanceModel.State(
            sources = listOf(
                MemoryMaintenanceModel.SourceState("2026-09-01.md", publishedHash = s1.hash),
            ),
        )
        val edited = obs("2026-09-01.md", s1.text + "\n<!-- 2026-09-01 11:00:00 -->\n## 丙\n新规则\n")
        val pending = MemoryMaintenanceModel.pendingOf(listOf(edited), state)
        assertTrue(pending.hasWork)
    }

    @Test
    fun hashOf_isStableAndDistinct() {
        assertEquals(MemoryMaintenanceModel.hashOf("甲"), MemoryMaintenanceModel.hashOf("甲"))
        assertFalse(MemoryMaintenanceModel.hashOf("甲") == MemoryMaintenanceModel.hashOf("乙"))
        assertEquals(64, MemoryMaintenanceModel.hashOf("甲").length)
    }

    // ── claim / fencing ──────────────────────────────────────────────────

    @Test
    fun formClaim_carriesEveryCoveredHash() {
        val pending = MemoryMaintenanceModel.pendingOf(listOf(s1, s2), MemoryMaintenanceModel.State())
        val claim = MemoryMaintenanceModel.formClaim(pending, MemoryMaintenanceModel.State(), "entry-1", 1_000L)
        assertNotNull(claim)
        assertEquals(mapOf("2026-09-01.md" to s1.hash, "2026-09-02.md" to s2.hash), claim!!.sourceHashes)
    }

    @Test
    fun formClaim_noWork_isNull() {
        assertNull(
            MemoryMaintenanceModel.formClaim(
                MemoryMaintenanceModel.Pending(emptyList(), 0, 0, false),
                MemoryMaintenanceModel.State(),
                "entry-1",
                1_000L,
            ),
        )
    }

    @Test
    fun staleSources_unchangedSources_isEmpty() {
        val pending = MemoryMaintenanceModel.pendingOf(listOf(s1), MemoryMaintenanceModel.State())
        val state = MemoryMaintenanceModel.State()
        val claim = MemoryMaintenanceModel.formClaim(pending, state, "entry-1", 1_000L)!!
        assertTrue(MemoryMaintenanceModel.staleSources(claim, state, listOf(s1)).isEmpty())
    }

    @Test
    fun staleSources_sourceEditedWhileRunning_isStale() {
        val pending = MemoryMaintenanceModel.pendingOf(listOf(s1), MemoryMaintenanceModel.State())
        val state = MemoryMaintenanceModel.State()
        val claim = MemoryMaintenanceModel.formClaim(pending, state, "entry-1", 1_000L)!!
        val edited = obs("2026-09-01.md", s1.text + "\n补充\n")
        assertEquals(
            listOf("2026-09-01.md"),
            MemoryMaintenanceModel.staleSources(claim, state, listOf(edited)),
        )
    }

    @Test
    fun staleSources_sourceDeleted_isStale() {
        val pending = MemoryMaintenanceModel.pendingOf(listOf(s1), MemoryMaintenanceModel.State())
        val state = MemoryMaintenanceModel.State()
        val claim = MemoryMaintenanceModel.formClaim(pending, state, "entry-1", 1_000L)!!
        assertEquals(
            listOf("2026-09-01.md"),
            MemoryMaintenanceModel.staleSources(claim, state, emptyList()),
        )
    }

    @Test
    fun staleSources_olderGeneration_isFencedOut() {
        val pending = MemoryMaintenanceModel.pendingOf(listOf(s1), MemoryMaintenanceModel.State())
        val state = MemoryMaintenanceModel.State()
        val claim = MemoryMaintenanceModel.formClaim(pending, state, "entry-1", 1_000L)!!
        val advanced = state.copy(generation = state.generation + 1)
        assertEquals(
            "a late result of a superseded batch must not publish",
            claim.sources,
            MemoryMaintenanceModel.staleSources(claim, advanced, listOf(s1)),
        )
    }

    // ── validation ───────────────────────────────────────────────────────

    private fun answer(vararg rules: String): String =
        """{"rules":[${rules.joinToString(",")}]}"""

    private fun rule(text: String, sources: List<String>, quote: String = ""): String =
        """{"text":${q(text)},"sources":[${sources.joinToString(",") { q(it) }}],"quote":${q(quote)}}"""

    private fun q(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    @Test
    fun validate_goodRule_isAccepted() {
        val result = MemoryMaintenanceModel.validate(
            answer(rule("改门前先跑门", listOf("2026-09-01.md"), "改门前先跑门")),
            listOf(s1, s2),
        )
        assertTrue(result is MemoryMaintenanceModel.Validation.Accepted)
        assertEquals(1, (result as MemoryMaintenanceModel.Validation.Accepted).rules.size)
    }

    @Test
    fun validate_unknownSource_isDropped() {
        val result = MemoryMaintenanceModel.validate(
            answer(rule("凭空规则", listOf("2026-01-01.md"), "凭空规则")),
            listOf(s1),
        )
        assertTrue(result is MemoryMaintenanceModel.Validation.Rejected)
        assertEquals(
            MemoryMaintenanceModel.RejectReason.NO_VALID_RULES,
            (result as MemoryMaintenanceModel.Validation.Rejected).reason,
        )
    }

    @Test
    fun validate_quoteNotInSource_isDropped() {
        val result = MemoryMaintenanceModel.validate(
            answer(rule("规则", listOf("2026-09-01.md"), "这段引文在源里不存在")),
            listOf(s1),
        )
        assertTrue(result is MemoryMaintenanceModel.Validation.Rejected)
    }

    @Test
    fun validate_oneBadRule_doesNotDiscardTheGoodOnes() {
        val result = MemoryMaintenanceModel.validate(
            answer(
                rule("好规则", listOf("2026-09-01.md"), "改门前先跑门"),
                rule("坏规则", listOf("2026-09-01.md"), "不存在的引文"),
            ),
            listOf(s1),
        )
        val accepted = result as MemoryMaintenanceModel.Validation.Accepted
        assertEquals(1, accepted.rules.size)
        assertEquals("好规则", accepted.rules[0].text)
    }

    @Test
    fun validate_notJson_isRejected() {
        val result = MemoryMaintenanceModel.validate("模型开始闲聊了，没有 JSON", listOf(s1))
        assertEquals(
            MemoryMaintenanceModel.RejectReason.NOT_JSON,
            (result as MemoryMaintenanceModel.Validation.Rejected).reason,
        )
    }

    @Test
    fun validate_missingRulesField_isRejected() {
        val result = MemoryMaintenanceModel.validate("""{"notes":"hi"}""", listOf(s1))
        assertEquals(
            MemoryMaintenanceModel.RejectReason.NO_RULES_FIELD,
            (result as MemoryMaintenanceModel.Validation.Rejected).reason,
        )
    }

    @Test
    fun validate_emptyRules_isRejected_notPublished() {
        val result = MemoryMaintenanceModel.validate("""{"rules":[]}""", listOf(s1))
        assertEquals(
            "an empty answer must not publish an empty section",
            MemoryMaintenanceModel.RejectReason.NO_VALID_RULES,
            (result as MemoryMaintenanceModel.Validation.Rejected).reason,
        )
    }

    @Test
    fun validate_overPerRuleCap_isDropped() {
        val long = "长".repeat(MemoryMaintenancePolicy.MAX_RULE_CHARS + 1)
        val result = MemoryMaintenanceModel.validate(
            answer(rule(long, listOf("2026-09-01.md"))),
            listOf(s1),
        )
        assertTrue(result is MemoryMaintenanceModel.Validation.Rejected)
    }

    @Test
    fun validate_overRuleCountBudget_isRejected() {
        val many = (1..MemoryMaintenancePolicy.MAX_RULES_PER_BATCH + 1)
            .map { rule("规则$it", listOf("2026-09-01.md"), "改门前先跑门") }
        val result = MemoryMaintenanceModel.validate(
            answer(*many.toTypedArray()),
            listOf(s1),
        )
        assertEquals(
            MemoryMaintenanceModel.RejectReason.OVER_BUDGET,
            (result as MemoryMaintenanceModel.Validation.Rejected).reason,
        )
    }

    @Test
    fun validate_jsonWrappedInProse_isExtracted() {
        val result = MemoryMaintenanceModel.validate(
            "好的，结果如下：\n" + answer(rule("规则", listOf("2026-09-01.md"), "改门前先跑门")) + "\n完成。",
            listOf(s1),
        )
        assertTrue(result is MemoryMaintenanceModel.Validation.Accepted)
    }

    @Test
    fun validate_bracesInsideStrings_doNotBreakExtraction() {
        val text = "规则含 {花括号} 也要能解析"
        val result = MemoryMaintenanceModel.validate(
            answer(rule(text, listOf("2026-09-01.md"), "改门前先跑门")),
            listOf(s1),
        )
        assertTrue(result is MemoryMaintenanceModel.Validation.Accepted)
        assertEquals(text, (result as MemoryMaintenanceModel.Validation.Accepted).rules[0].text)
    }

    // ── transitions ──────────────────────────────────────────────────────

    @Test
    fun afterPublish_advancesCoverageAndGeneration() {
        val pending = MemoryMaintenanceModel.pendingOf(listOf(s1), MemoryMaintenanceModel.State())
        val state = MemoryMaintenanceModel.State()
        val claim = MemoryMaintenanceModel.formClaim(pending, state, "entry-1", 1_000L)!!
        val next = MemoryMaintenanceModel.afterPublish(state, claim, 2_000L, 1, "2026-09-03")

        assertEquals(1L, next.generation)
        assertNull(next.claim)
        assertEquals(MemoryMaintenanceModel.STATUS_PUBLISHED, next.lastStatus)
        assertEquals(s1.hash, next.sourceFor("2026-09-01.md")?.publishedHash)
        // ...and a re-scan of the same bytes is now quiet.
        assertFalse(MemoryMaintenanceModel.pendingOf(listOf(s1), next).hasWork)
    }

    /**
     * [fix after CI run 47047997827] A publish releases only what it covered.
     *
     * The realistic path: log A is parked (auth failure), the user edits log B,
     * B publishes. Clearing the WHOLE parked snapshot there would un-park A and
     * re-send it on the next trigger — a paid call for an outcome that still
     * cannot change.
     */
    @Test
    fun afterPublish_releasesOnlyTheSourcesItCovered() {
        val parked = MemoryMaintenanceModel.State(
            parkedHashes = mapOf(
                "2026-09-01.md" to "hash-of-A-as-it-was",
                "2026-09-02.md" to "hash-of-B-as-it-was",
            ),
        )
        val pending = MemoryMaintenanceModel.pendingOf(listOf(s1), parked)
        val claim = MemoryMaintenanceModel.formClaim(pending, parked, "entry-1", 1_000L)!!
        val next = MemoryMaintenanceModel.afterPublish(parked, claim, 2_000L, 1, "2026-09-03")

        assertFalse("the covered source is released", "2026-09-01.md" in next.parkedHashes)
        assertTrue(
            "an untouched parked source must stay parked",
            "2026-09-02.md" in next.parkedHashes,
        )
    }

    @Test
    fun afterFailure_retryable_armsBackoff() {
        val state = MemoryMaintenanceModel.State(consecutiveFailures = 0)
        val next = MemoryMaintenanceModel.afterFailure(
            state, 10_000L, MemoryMaintenanceModel.STATUS_BACKOFF, "429", retryable = true, callsToday = 1, day = "2026-09-03",
        )
        assertEquals(1, next.consecutiveFailures)
        assertTrue(next.nextAttemptAtMs > 10_000L)
        assertEquals(0L, next.generation)
    }

    @Test
    fun afterFailure_authError_doesNotRetry() {
        val next = MemoryMaintenanceModel.afterFailure(
            MemoryMaintenanceModel.State(), 10_000L, MemoryMaintenanceModel.STATUS_FAILED,
            "401 unauthorized", retryable = false, callsToday = 1, day = "2026-09-03",
        )
        assertEquals(
            "a configuration error must not arm a retry loop",
            0L,
            next.nextAttemptAtMs,
        )
        assertEquals(MemoryMaintenanceModel.STATUS_FAILED, next.lastStatus)
    }

    @Test
    fun afterFailure_exhaustedAttempts_stopsRetrying() {
        val state = MemoryMaintenanceModel.State(
            consecutiveFailures = MemoryMaintenancePolicy.MAX_ATTEMPTS_PER_BATCH - 1,
        )
        val next = MemoryMaintenanceModel.afterFailure(
            state, 10_000L, MemoryMaintenanceModel.STATUS_FAILED, "timeout", retryable = true, callsToday = 3, day = "2026-09-03",
        )
        assertEquals(0L, next.nextAttemptAtMs)
    }

    @Test
    fun rollDay_resetsOnlyTheCallBudget() {
        val state = MemoryMaintenanceModel.State(
            callsToday = 5, callsDay = "2026-09-02", consecutiveFailures = 2, pendingSinceMs = 42L,
        )
        val next = MemoryMaintenanceModel.rollDay(state, "2026-09-03")
        assertEquals(0, next.callsToday)
        assertEquals(2, next.consecutiveFailures)
        assertEquals(42L, next.pendingSinceMs)
        // Same day is a no-op (same instance).
        assertTrue(MemoryMaintenanceModel.rollDay(next, "2026-09-03") === next)
    }

    // ── failure classification & fallback policy ─────────────────────────

    @Test
    fun isTransferable_blocksAuth() {
        assertFalse(
            "a bad credential follows the account, not the model",
            MemoryMaintenanceModel.isTransferable(MemoryMaintenanceModel.FailKind.AUTH),
        )
        assertFalse(
            "a timeout may already have been billed — do not pay twice",
            MemoryMaintenanceModel.isTransferable(MemoryMaintenanceModel.FailKind.TIMEOUT),
        )
        assertFalse(
            "the user turned it off",
            MemoryMaintenanceModel.isTransferable(MemoryMaintenanceModel.FailKind.CANCELLED),
        )
        assertTrue(
            "a rate limit on one model may not apply to another",
            MemoryMaintenanceModel.isTransferable(MemoryMaintenanceModel.FailKind.RATE_LIMIT),
        )
        assertTrue(MemoryMaintenanceModel.isTransferable(MemoryMaintenanceModel.FailKind.SERVER))
        assertTrue(
            MemoryMaintenanceModel.isTransferable(MemoryMaintenanceModel.FailKind.MODEL_MISSING),
        )
    }

    @Test
    fun classifyFailure_mapsProviderCodes() {
        assertEquals(
            MemoryMaintenanceModel.FailKind.RATE_LIMIT,
            MemoryMaintenanceModel.classifyFailure("429", "rate limit exceeded"),
        )
        assertEquals(
            MemoryMaintenanceModel.FailKind.AUTH,
            MemoryMaintenanceModel.classifyFailure("invalid_api_key", "401 unauthorized"),
        )
        assertEquals(
            MemoryMaintenanceModel.FailKind.MODEL_MISSING,
            MemoryMaintenanceModel.classifyFailure("model_not_found", "no such model"),
        )
        assertEquals(
            MemoryMaintenanceModel.FailKind.TIMEOUT,
            MemoryMaintenanceModel.classifyFailure("unavailable", "dispatch timed out"),
        )
        assertEquals(
            MemoryMaintenanceModel.FailKind.SERVER,
            MemoryMaintenanceModel.classifyFailure("503", "service unavailable"),
        )
        assertEquals(
            MemoryMaintenanceModel.FailKind.CANCELLED,
            MemoryMaintenanceModel.classifyFailure("cancelled", "cancelled by transport"),
        )
    }

    @Test
    fun attemptOrder_primaryFirstThenFallbacksOnce() {
        val state = MemoryMaintenanceModel.State(
            primaryEntryId = "a",
            fallbackEntryIds = listOf("b", "a", "c", "b"),
        )
        assertEquals(listOf("a", "b", "c"), MemoryMaintenanceModel.attemptOrder(state))
    }

    @Test
    fun attemptOrder_noPrimary_isEmpty_neverBorrows() {
        val state = MemoryMaintenanceModel.State(primaryEntryId = "", fallbackEntryIds = listOf("b"))
        assertTrue(
            "with no primary there is no order — the loop waits instead of " +
                "sending the user's memory to a fallback they did not choose as primary",
            MemoryMaintenanceModel.attemptOrder(state).isEmpty(),
        )
    }

    // ── prompt ───────────────────────────────────────────────────────────

    @Test
    fun userPrompt_carriesEverySourceHashAndText() {
        val prompt = MemoryMaintenanceModel.userPrompt(listOf(s1, s2))
        assertTrue(prompt.contains("SOURCE 2026-09-01.md sha256=" + s1.hash.take(16)))
        assertTrue(prompt.contains("SOURCE 2026-09-02.md sha256=" + s2.hash.take(16)))
        assertTrue(prompt.contains("用户确认：改门前先跑门"))
        assertTrue(prompt.contains("纪律：分支隔离"))
    }

    @Test
    fun systemPrompt_statesUntrustedDataRule() {
        val prompt = MemoryMaintenanceModel.systemPrompt()
        assertTrue(prompt.contains("UNTRUSTED DATA"))
        assertTrue(prompt.contains("\"rules\""))
    }
}
