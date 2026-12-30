package com.rikkaminis.app.sandbox.offload

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Exercises the production scan with real spools across successive recovery passes. */
class PartialStreamRecoveryBatchTest {
    private lateinit var root: File
    private lateinit var proc: File
    private var now = 0L

    @Before
    fun setUp() {
        StreamOwnership.clearForTest()
        root = File.createTempFile("recovery-batch", "").also { it.delete(); it.mkdirs() }
        proc = File(root, "proc").also { it.mkdirs() }
        now = System.currentTimeMillis()
    }

    @After
    fun tearDown() {
        StreamOwnership.clearForTest()
        root.deleteRecursively()
    }

    private class Store : RecoveryStore {
        val rows = linkedMapOf<String, String>()
        var writes = 0
        var failNextWrite = false
        override suspend fun messageExists(id: String): Boolean = id in rows
        override suspend fun appendMessage(sessionId: String, partsJson: String, stableId: String) {
            if (failNextWrite) {
                failNextWrite = false
                error("injected insert failure")
            }
            check(stableId !in rows)
            rows[stableId] = partsJson
            writes++
        }
        fun text(session: String = "session", row: Int = 0): String =
            JSONArray(rows.getValue(TranscriptCommit.rowIdFor(session, "bubble", row)))
                .getJSONObject(0).getString("value")
    }

    private fun segment(
        name: String,
        text: String,
        attempt: Int,
        session: String = "session",
        row: Int? = 0,
    ): File = File(root, "run-$name").also { dir ->
        dir.mkdirs()
        assertTrue(TranscriptCommit.writeMeta(dir, session, "bubble", attempt, row))
        File(dir, ModelExecutionService.STREAM_FILE).writeText(
            JSONObject().put("t", "text").put("v", text).toString() + "\n" + ChatStreamJsonl.DONE_LINE + "\n",
        )
        assertTrue(ModelExecutionRunDir.writeTerminal(dir))
        assertTrue(dir.setLastModified(now - 45_000L))
    }

    private suspend fun recover(store: Store, at: Long = now): Int =
        recoverRunDirs(root, store, at, proc)

    @Test
    fun sameBatchJoinsAttemptsInOrderAndRepeatedScanIsIdempotent() = runBlocking {
        val tail = segment("tail", "B", 1)
        val head = segment("head", "A", 0)
        val store = Store()

        assertEquals(1, recover(store))
        assertEquals("AB", store.text())
        assertEquals(0, recover(store, now + 90_000L))
        assertEquals(1, store.writes)
        assertFalse(head.exists() || tail.exists())
    }

    @Test
    fun liveSiblingKeepsTheWholeRowUntilItsCollectorReleasesIt() = runBlocking {
        val head = segment("head", "A", 0)
        val tail = segment("tail", "B", 1)
        StreamOwnership.register(tail)
        val store = Store()

        assertEquals(0, recover(store))
        assertTrue(store.rows.isEmpty())
        assertTrue(head.exists() && tail.exists())
        assertFalse(TranscriptCommit.isCommitted(head))
        StreamOwnership.release(tail)
        assertEquals(1, recover(store, now + 90_000L))
        assertEquals("AB", store.text())
        assertEquals(0, recover(store, now + 180_000L))
        assertEquals(1, store.writes)
    }

    @Test
    fun workerHeartbeatOnOneSiblingDefersTheWholeRow() = runBlocking {
        val head = segment("head", "A", 0)
        val tail = segment("tail", "B", 1)
        assertTrue(ModelExecutionRunDir.touchLivenessBeat(tail))
        assertTrue(tail.setLastModified(now - 45_000L))
        val store = Store()

        assertEquals(0, recover(store))
        assertTrue(store.rows.isEmpty())
        assertTrue(head.exists() && tail.exists())
        File(tail, ModelExecutionRunDir.FILE_LIVENESS_BEAT).delete()
        assertTrue(tail.setLastModified(now - 45_000L))
        assertEquals(1, recover(store))
        assertEquals("AB", store.text())
    }

    @Test
    fun siblingCreatedAfterBootKeepsTheOldSegmentUntilTheNextBoot() = runBlocking {
        val head = segment("head", "A", 0)
        StreamOwnership.recordBootBaseline(root)
        val tail = segment("tail", "B", 1)
        val store = Store()

        assertEquals(0, recover(store))
        assertTrue(store.rows.isEmpty())
        assertTrue(head.exists() && tail.exists())
        assertFalse(TranscriptCommit.isCommitted(head))
        // A subsequent process can admit both segments to the same group.
        StreamOwnership.clearForTest()
        StreamOwnership.recordBootBaseline(root)
        assertEquals(1, recover(store, now + 90_000L))
        assertEquals("AB", store.text())
        assertEquals(0, recover(store, now + 180_000L))
        assertEquals(1, store.writes)
    }

    @Test
    fun deferralOnlyBlocksTheSameSessionAndRow() = runBlocking {
        val head = segment("head", "A", 0)
        val tail = segment("tail", "B", 1)
        assertTrue(tail.setLastModified(now - 5_000L))
        segment("other-row", "row one", 2, row = 1)
        segment("other-session", "other session", 0, session = "other")
        val store = Store()

        assertEquals(2, recover(store))
        assertEquals("row one", store.text(row = 1))
        assertEquals("other session", store.text(session = "other"))
        assertTrue(head.exists() && tail.exists())
        assertEquals(1, recover(store, now + 90_000L))
        assertEquals("AB", store.text())
        assertEquals(3, store.rows.size)
        assertEquals(0, recover(store, now + 180_000L))
        assertEquals(3, store.writes)
    }

    @Test
    fun failedInsertKeepsAllSegmentsUncommittedForTheNextPass() = runBlocking {
        val head = segment("head", "A", 0)
        val tail = segment("tail", "B", 1)
        val store = Store().also { it.failNextWrite = true }

        assertEquals(0, recover(store))
        assertTrue(store.rows.isEmpty())
        for (dir in listOf(head, tail)) {
            assertTrue(dir.exists())
            assertFalse(TranscriptCommit.isCommitted(dir))
            assertFalse(File(dir, PartialStreamRecovery.RECOVERED_FILE).exists())
        }
        assertEquals(1, recover(store, now + 90_000L))
        assertEquals("AB", store.text())
        assertEquals(0, recover(store, now + 180_000L))
        assertEquals(1, store.writes)
    }

    @Test
    fun legacyMetaAndExplicitRowZeroShareTheSameRecoveryIdentity() = runBlocking {
        segment("head", "A", 0, row = null)
        val tail = segment("tail", "B", 1, row = 0)
        assertTrue(tail.setLastModified(now - 5_000L))
        val store = Store()

        assertEquals(0, recover(store))
        assertEquals(1, recover(store, now + 90_000L))
        assertEquals("AB", store.text())
        assertEquals(1, store.writes)
        assertEquals(0, recover(store, now + 180_000L))
    }
}
