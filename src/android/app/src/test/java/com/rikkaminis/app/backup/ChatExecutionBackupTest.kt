package com.rikkaminis.app.backup

import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.FakeChatExecutionDao
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ChatExecutionBackupTest {
    @Test fun `complete ledger roundtrips false coverage and remapped session without duplicate accumulation`() = runBlocking {
        val source = ChatExecutionRepository(FakeChatExecutionDao())
        source.initializeSession("source")
        source.recordDispatch("source", "r", "a", "run", "m")
        source.recordDispatch("source", "r", "b", "run", "fallback")
        val json = ChatExecutionBackup.export(source, "source", 20)
        assertTrue(json.getBoolean("complete"))
        val decoded = ChatExecutionBackup.decode("mapped", json, false)
        val target = ChatExecutionRepository(FakeChatExecutionDao())
        repeat(2) { target.importDispatches("mapped", decoded.events, decoded.complete, decoded.reason, it == 0) }
        assertEquals(1L, target.stats("mapped").recordedRounds)
        assertTrue(target.stats("mapped").complete)
        val missing = ChatExecutionBackup.decode("old", null, false)
        assertFalse(missing.complete)
        assertTrue(missing.events.isEmpty())
        val partial = ChatExecutionBackup.decode("mapped", json, true)
        assertFalse(partial.complete)
        target.importDispatches("partial", partial.events, partial.complete, partial.reason, true)
        val partialExport = ChatExecutionBackup.export(target, "partial", 20)
        assertFalse(partialExport.getBoolean("complete"))
    }

    @Test fun `event budget truncation unknown version and malformed rows remain incomplete`() = runBlocking {
        val repository = ChatExecutionRepository(FakeChatExecutionDao())
        repository.initializeSession("s")
        repeat(3) { repository.recordDispatch("s", "r$it", "a$it", "run", "m") }
        val capped = ChatExecutionBackup.export(repository, "s", 2)
        assertEquals(2, capped.getJSONArray("dispatches").length())
        assertFalse(capped.getBoolean("complete"))
        assertEquals("incomplete_export", capped.getString("reason"))
        val zero = ChatExecutionBackup.export(repository, "s", 0)
        assertEquals(0, zero.getJSONArray("dispatches").length())
        assertFalse(zero.getBoolean("complete"))
        val malformed = JSONObject().put("version", 1).put("complete", true).put("dispatches", JSONArray().put(JSONObject()))
        assertFalse(ChatExecutionBackup.decode("s", malformed, false).complete)
        assertFalse(ChatExecutionBackup.decode("s", JSONObject().put("version", 99), false).complete)
    }

    @Test fun `conflicting reuse of an attempt identity cannot claim complete coverage`() = runBlocking {
        val repository = ChatExecutionRepository(FakeChatExecutionDao())
        repository.initializeSession("s")
        repository.recordDispatch("s", "round", "attempt", "run", "m")
        val json = ChatExecutionBackup.export(repository, "s", 10)
        val events = json.getJSONArray("dispatches")
        val original = events.getJSONObject(0)
        events.put(JSONObject(original.toString()))
        val duplicated = ChatExecutionBackup.decode("mapped", json, false)
        assertTrue(duplicated.complete)
        assertEquals(1, duplicated.events.size)
        events.put(JSONObject(original.toString()).put("logicalRoundId", "conflicting-round"))
        val conflicting = ChatExecutionBackup.decode("mapped", json, false)
        assertFalse(conflicting.complete)
        assertEquals("incomplete_import", conflicting.reason)
        assertEquals("round", conflicting.events.single().logicalRoundId)
    }
}
