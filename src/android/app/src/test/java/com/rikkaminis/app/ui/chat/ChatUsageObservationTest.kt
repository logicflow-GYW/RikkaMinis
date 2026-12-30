package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.agent.runtime.AgentExecutionBudget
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
        assertEquals(SessionTokenStats(6, 2, 3, 4, 700, null, false, "unrecorded_history"), stats)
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
