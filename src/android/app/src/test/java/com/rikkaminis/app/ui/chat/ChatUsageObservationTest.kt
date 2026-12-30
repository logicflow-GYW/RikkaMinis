package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
import com.rikkaminis.app.data.model.LLMUsage
import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.FakeChatExecutionDao
import com.rikkaminis.app.data.repository.ModelInteractionStats
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class ChatUsageObservationTest {
    @Test fun orderedRowsUseLastPositiveContextAndSkipDamagedRows() = runBlocking {
        val rows = listOf(
            """{"inputTokens":1,"latestContextTokens":1300}""",
            """{"outputTokens":2,"latestContextTokens":2000}""",
            """{"inputTokens":5,"cacheReadTokens":3,"cacheCreationTokens":4,"latestContextTokens":700}""",
            "malformed", """{"latestContextTokens":0}""",
        )
        val stats = observeUsageTotals(flowOf(rows), flowOf(null)).first()
        assertEquals(
            SessionTokenStats(6, 2, 3, 4, 700, null, false, "unrecorded_history", TokenReports(5, 2, 1, 1, 1)),
            stats,
        )
        assertEquals(13L, stats.reportedInput)
        assertNull(stats.cacheHitPercent)
    }

    @Test fun onlyConfirmedEmptySessionsDisplayZeroWithoutReports() = runBlocking {
        suspend fun empty(rounds: ModelInteractionStats?) =
            observeUsageTotals(flowOf(emptyList()), flowOf(rounds)).first()
        val new = empty(ModelInteractionStats(0, true))
        assertEquals(0L, new.reportedInput)
        assertEquals(0L, new.reportedOutput)
        assertEquals(0L, new.modelInteractionRounds)
        assertNull(new.lastContext)
        assertNull(new.reportedRead)
        assertNull(new.reportedWrite)
        assertNull(new.cacheHitPercent)
        val legacy = empty(ModelInteractionStats(0, false, "legacy_history"))
        assertNull(legacy.reportedInput)
        assertNull(legacy.reportedOutput)
        assertNull(legacy.modelInteractionRounds)
        assertEquals("legacy_history", legacy.interactionCoverageReason)
        val partial = empty(ModelInteractionStats(3, false))
        assertEquals(3L, partial.modelInteractionRounds)
        assertFalse(partial.interactionCoverageComplete)
        assertNull(partial.reportedInput)
        assertNull(empty(ModelInteractionStats(1, true)).reportedOutput)
    }

    @Test fun persistedZeroIsDistinctFromMissingOrLegacyCoalescedZero() = runBlocking {
        suspend fun stats(json: String) = observeUsageTotals(flowOf(listOf(json)), flowOf(null)).first()
        val zero = stats(buildUsageJson(LLMUsage(20, 0, 0, 0)))
        assertEquals(0L, zero.reportedOutput)
        assertEquals(0L, zero.reportedRead)
        assertEquals(0L, zero.reportedWrite)
        assertEquals(0.0, zero.cacheHitPercent!!, 0.0)
        assertNull(stats(buildUsageJson(LLMUsage(0, 0, 0, 0))).cacheHitPercent)
        for (row in listOf(
            buildUsageJson(LLMUsage(20, 0)),
            """{"inputTokens":20,"cacheReadTokens":0,"cacheCreationTokens":0}""",
            """{"inputTokens":20,"cacheReadTokens":null,"hasCacheRead":true,"hasCacheCreation":true}""",
            "invalid",
        )) {
            val value = stats(row)
            assertNull(value.reportedRead)
            assertNull(value.reportedWrite)
            assertNull(value.cacheHitPercent)
        }
    }

    @Test fun unreportedReplyPreservesKnownTotalsButInvalidatesHitRate() = runBlocking {
        val report = buildUsageJson(LLMUsage(20, 3, cacheReadInputTokens = 0, latestContextTokens = 20))
        val totals = observeUsageTotals(
            flowOf(listOf(report, "{}")), flowOf(ModelInteractionStats(2, true)),
        ).first()
        assertEquals(TokenReports(rows = 2, inputs = 1, outputs = 1, reads = 1), totals.reports)
        assertEquals(20L, totals.reportedInput)
        assertEquals(3L, totals.reportedOutput)
        assertEquals(20, totals.lastContext)
        assertEquals(0L, totals.reportedRead)
        assertNull(totals.cacheHitPercent)
    }

    @Test fun legacyCacheKeysAreCountedOnceAndExplicitNewValuesWin() = runBlocking {
        val old = """"cacheReadInputTokens":22,"cacheCreationInputTokens":11"""
        suspend fun stats(extra: String) = observeUsageTotals(
            flowOf(listOf("""{"inputTokens":10,$old$extra}""")), flowOf(null),
        ).first()
        val legacy = stats("")
        assertEquals(43L, legacy.reportedInput)
        assertEquals(22L, legacy.reportedRead)
        assertEquals(11L, legacy.reportedWrite)
        val both = stats(""","cacheReadTokens":0,"hasCacheRead":true,"cacheCreationTokens":3""")
        assertEquals(13L, both.reportedInput)
        assertEquals(0L, both.reportedRead)
        assertEquals(3L, both.reportedWrite)
    }

    @Test fun readsAndWritesAreIncludedOnceAndCoverageIsIndependent() = runBlocking {
        val rows = listOf(
            buildUsageJson(LLMUsage(49_000, 12_800, 6_400, 129_200, 36_200)),
            buildUsageJson(LLMUsage(0, 0, cacheReadInputTokens = 0)),
        )
        val full = observeUsageTotals(flowOf(rows), flowOf(null)).first()
        assertEquals(184_600L, full.reportedInput)
        assertEquals(12_800L, full.reportedOutput)
        assertEquals(36_200, full.lastContext)
        assertEquals(129_200L, full.reportedRead)
        assertEquals(6_400L, full.reportedWrite)
        assertEquals(70.0, full.cacheHitPercent!!, 0.02)
        assertEquals(TokenReports(2, 2, 2, 2, 1), full.reports)
        val partial = observeUsageTotals(
            flowOf(rows + buildUsageJson(LLMUsage(1, 0))), flowOf(null),
        ).first()
        assertEquals(129_200L, partial.reportedRead)
        assertEquals(184_601L, partial.reportedInput)
        assertNull(partial.cacheHitPercent)
    }

    @Test fun unchangedUsageAndRoundOnlyUpdatesDoNotReparseTenThousandRows() = runBlocking {
        val reads = AtomicInteger()
        val rows = object : AbstractList<String>() {
            override val size: Int = 10_000
            override fun get(index: Int): String {
                reads.incrementAndGet()
                return """{"inputTokens":1}"""
            }
        }
        val rounds = MutableStateFlow(ModelInteractionStats(1, true))
        val result = Channel<SessionTokenStats>(Channel.UNLIMITED)
        val collector = launch {
            observeUsageTotals(flow { repeat(60) { emit(rows) } }, rounds).collect { result.send(it) }
        }
        try {
            withTimeout(10_000) {
                assertEquals(10_000L, result.receive().input)
                rounds.value = ModelInteractionStats(2, true)
                assertEquals(2L, result.receive().modelInteractionRounds)
                assertEquals(10_000, reads.get())
            }
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test fun repositoryObservesNewMessagesAndCoverageForOnlyTheSelectedSession() = runBlocking {
        val dao = FakeChatExecutionDao()
        val repo = ChatExecutionRepository(dao)
        repo.initializeSession("A")
        val updates = Channel<SessionTokenStats>(Channel.UNLIMITED)
        val collector = launch {
            observeUsageTotals(repo.observeTokenUsages("A"), repo.observeStats("A")).collect { updates.send(it) }
        }
        try {
            withTimeout(5000) {
                assertEquals(0L, updates.receive().modelInteractionRounds)
                repo.recordDispatch("B", "r", "a", "run", "m")
                dao.tokenRows.value = mapOf("B" to listOf("""{"inputTokens":99}"""))
                dao.tokenRows.value += "A" to listOf("""{"inputTokens":4}""")
                assertEquals(4L, updates.receive().input)
                repo.recordDispatch("A", "r", "a", "run", "m")
                val dispatched = updates.receive()
                assertEquals(1L, dispatched.modelInteractionRounds)
                assertEquals(4L, dispatched.input)
                dao.tokenRows.value = emptyMap()
                assertEquals(0L, updates.receive().input)
            }
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test fun warningsTrackTheActualRunLimitsAndClockIncludingTheTenthBoundary() {
        var now = 1000L
        val budget = AgentExecutionBudget(1000, 11_000, 10, 20, 30, 6, 3, 2, null) { now }
        assertFalse(budget.displayBudget().warning)
        repeat(9) { budget.consumeTurn() }
        repeat(18) { budget.consumeProviderAttempt() }
        repeat(27) { budget.consumeToolCall() }
        val view = budget.displayBudget()
        assertTrue(view.warning)
        assertTrue(view.lowTurns)
        assertTrue(view.lowAttempts)
        assertTrue(view.lowTools)
        assertFalse(view.lowTime)
        now = 10_000
        assertTrue(budget.displayBudget().lowTime)
        assertEquals("0:00:01", usageClock(1))
        assertEquals("2:00:01", usageClock(7_200_001))
        now = 11_000
        assertEquals("0:00:00", usageClock(budget.displayBudget().remaining.millisRemaining))
        assertEquals("0:00:00", usageClock(-1))
    }
}
