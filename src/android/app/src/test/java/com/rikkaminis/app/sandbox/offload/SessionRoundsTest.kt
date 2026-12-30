package com.rikkaminis.app.sandbox.offload

import android.content.ContextWrapper
import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.SessionExecutionCoverageEntity
import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.data.repository.FakeChatExecutionDao
import com.rikkaminis.app.sandbox.NativeOffloadRequest
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class SessionRoundsTest {
    private val dao = FakeChatExecutionDao()
    private val ledger = ChatExecutionRepository(dao)
    private val chat = Proxy.newProxyInstance(ChatDao::class.java.classLoader, arrayOf(ChatDao::class.java)) { _, method, _ ->
        error("Unexpected chat read/write: " + method.name)
    } as ChatDao

    private fun query(vararg args: String, caller: String? = "p", execution: ChatExecutionRepository? = ledger) =
        SessionsOffloadHandler(ChatRepository(chat, execution = execution), ContextWrapper(null)).handle(
            NativeOffloadRequest(0, listOf("minis-sessions-cli", "rounds") + args, emptyMap(), "/", caller),
        )

    @Test fun newChatShowsZeroWithoutSendingOrReadingHistory() {
        runBlocking { ledger.initializeSession("p") }
        val result = query("-q", "--compact")
        assertEquals(0, result.exitCode)
        val data = JSONObject(result.output)
        assertEquals("p", data.getString("session_id"))
        assertEquals(0L, data.getLong("recorded_rounds"))
        assertTrue(data.getBoolean("coverage_complete"))
        assertTrue(data.has("coverage_reason") && data.isNull("coverage_reason"))
        assertEquals(4, data.length())
        assertTrue(dao.events.isEmpty())
    }

    @Test fun retriesCountOnceAndChildSessionsDoNotInflateParent() {
        runBlocking {
            for (id in listOf("p", "c")) ledger.initializeSession(id)
            ledger.recordDispatch("p", "r1", "a", "run", "m")
            ledger.recordDispatch("p", "r1", "b", "run", "fallback")
            ledger.recordDispatch("p", "r2", "c", "run", "m")
            ledger.recordDispatch("p", "r3", "d", "run", "m", purpose = "summary")
            ledger.recordDispatch("c", "r1", "a", "other", "m")
        }
        assertEquals(2L, JSONObject(query().output).getJSONObject("data").getLong("recorded_rounds"))
        val child = JSONObject(query("--id=c").output)
        assertTrue(child.getBoolean("ok"))
        assertEquals("rounds", child.getString("action"))
        assertEquals(1L, child.getJSONObject("data").getLong("recorded_rounds"))
        assertEquals(5, dao.events.size)
    }

    @Test fun legacyHistoryReportsUnknownThenPartial() {
        runBlocking { dao.putCoverage(SessionExecutionCoverageEntity("old", false, "legacy_history")) }
        fun read() = JSONObject(query("--id", "old", caller = null).output).getJSONObject("data")
        val old = read()
        assertTrue(old.has("recorded_rounds") && old.isNull("recorded_rounds"))
        assertFalse(old.getBoolean("coverage_complete"))
        assertEquals("legacy_history", old.getString("coverage_reason"))
        runBlocking { ledger.recordDispatch("old", "r", "a", "run", "m") }
        val partial = read()
        assertEquals(1L, partial.getLong("recorded_rounds"))
        assertFalse(partial.getBoolean("coverage_complete"))
    }

    @Test fun missingSessionAndLedgerRefuseInsteadOfInventingZero() {
        val missing = query()
        assertEquals(1, missing.exitCode)
        assertEquals("SESSION_NOT_FOUND", JSONObject(missing.output).getJSONObject("data").getString("error"))
        val unavailable = query(execution = null)
        assertEquals(1, unavailable.exitCode)
        assertEquals("LEDGER_UNAVAILABLE", JSONObject(unavailable.output).getJSONObject("data").getString("error"))
    }

    @Test fun invalidSelectionNeverFallsBackToCurrentChat() {
        runBlocking { ledger.initializeSession("p") }
        assertEquals(2, query(caller = null).exitCode)
        for (args in listOf(listOf("--id"), listOf("--id="), listOf("--id=p", "--id", "p"),
            listOf("p"), listOf("--async"), listOf("--limit", "2"))) {
            assertEquals(args.toString(), 2, query(*args.toTypedArray()).exitCode)
        }
    }
}
