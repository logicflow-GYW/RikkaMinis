package com.rikkaminis.app.backup

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-backup-byte-budget] JVM coverage for the linear byte-budget packing of
 * chat history (see [packChatHistoryWithBudget]) and the new per-part caps in
 * [ConfigBackup.sanitizeChatParts].
 *
 * Contract under test:
 *  - packing granularity is ONE MESSAGE: whatever budget remains is filled
 *    exactly, no days-ladder jumps
 *  - newest-first: when the budget runs out mid-session, the messages that
 *    landed are the newest ones
 *  - the frontier is a hard stop: nothing after the first message that does
 *    not fit is carried (no silent holes in a restored transcript)
 *  - text parts and toolUse inputs are now capped like tool outputs
 */
class ChatBackupBudgetTest {

    private fun sessionJson(id: String): JSONObject = JSONObject()
        .put("id", id)
        .put("title", "s-$id")
        .put("modelId", "m")
        .put("createdAt", 1L)
        .put("updatedAt", 2L)

    private fun msg(
        id: String,
        sessionId: String,
        text: String,
        sortOrder: Int,
    ) = BudgetChatMessage(
        id = id,
        sessionId = sessionId,
        role = "user",
        partsJson = """[{"type":"text","value":"$text"}]""",
        createdAt = 100L + sortOrder,
        sortOrder = sortOrder,
        reasoningContent = null,
    )

    private fun sanitize(s: String?): String? = ConfigBackup.sanitizeChatParts(s)
    private fun capReasoning(s: String?): String? = ConfigBackup.capReasoningContent(s)

    // ── Budget packing ──────────────────────────────────────────────────

    @Test
    fun `everything fits when budget is generous`() {
        val result = packChatHistoryWithBudget(
            skeletonBytes = 100L,
            budgetTotalBytes = 1_000_000L,
            sessionsInOrder = listOf(
                sessionJson("a") to listOf(msg("a1", "a", "hello", 1), msg("a2", "a", "world", 2)),
                sessionJson("b") to listOf(msg("b1", "b", "hi", 1)),
            ),
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertEquals(2, result.sessions.size)
        assertEquals(3, result.messages.size)
        assertEquals(0, result.sessionsDropped)
        assertEquals(0, result.messagesDropped)
    }

    @Test
    fun `budget cuts at single-message granularity inside one session`() {
        // Budget sized so that skeleton + session + exactly the first
        // (newest) message fits, the second does not. The days-ladder
        // equivalent would have dropped the whole session.
        val session = sessionJson("a")
        val newest = msg("a2", "a", "newest message", 2)
        val older = msg("a1", "a", "older message", 1)
        val newestJson = JSONObject()
            .put("id", newest.id).put("sessionId", "a").put("role", "user")
            .put("partsJson", newest.partsJson).put("createdAt", newest.createdAt)
            .put("sortOrder", 2).put("reasoningContent", JSONObject.NULL)
        // measure what one message costs serialized — in UTF-8 BYTES, the
        // unit the packer charges (bodies here are ASCII so the numbers match
        // .length, but the ruler has to be the same one production uses)
        val oneMsgBytes = ConfigBackup.utf8Length(newestJson.toString())
        val sessionBytes = ConfigBackup.utf8Length(session.toString())

        val budget = 100L + sessionBytes + oneMsgBytes // room for exactly ONE message

        val result = packChatHistoryWithBudget(
            skeletonBytes = 100L,
            budgetTotalBytes = budget,
            sessionsInOrder = listOf(
                session to listOf(newest, older), // newest-first input order
            ),
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertEquals(1, result.sessions.size)
        assertEquals("exactly one message must land", 1, result.messages.size)
        assertEquals("the NEWEST message must be the one that lands", "a2", result.messages[0].optString("id"))
        assertEquals(1, result.messagesDropped)
        assertEquals(0, result.sessionsDropped)
    }

    @Test
    fun `frontier is a hard stop - older sessions are counted as dropped`() {
        // Two sessions; budget only covers the first session's metadata.
        val s1 = sessionJson("a")
        val s2 = sessionJson("b")
        val budget = 50L + ConfigBackup.utf8Length(s1.toString())

        val result = packChatHistoryWithBudget(
            skeletonBytes = 50L,
            budgetTotalBytes = budget,
            sessionsInOrder = listOf(
                s1 to listOf(msg("a1", "a", "x", 1)),
                s2 to listOf(msg("b1", "b", "y", 1)),
            ),
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        // Session a's metadata fit but its message did not → exhausted;
        // session b is dropped entirely.
        assertEquals(1, result.sessions.size)
        assertEquals("a", result.sessions[0].optString("id"))
        assertTrue("session b must be dropped", result.sessionsDropped >= 1)
    }

    @Test
    fun `zero remaining budget carries no chat but never throws`() {
        // Skeleton alone eats the whole budget (pathological skills/memory).
        val result = packChatHistoryWithBudget(
            skeletonBytes = 10_000L,
            budgetTotalBytes = 5_000L,
            sessionsInOrder = listOf(
                sessionJson("a") to listOf(msg("a1", "a", "x", 1)),
            ),
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertEquals(0, result.sessions.size)
        assertEquals(0, result.messages.size)
        assertEquals(1, result.sessionsDropped)
    }

    @Test
    fun `media-only messages keep a small placeholder row`() {
        // Media-only message: sanitize returns null, so packing keeps a
        // bounded placeholder instead of silently deleting the turn.
        val mediaMsg = BudgetChatMessage(
            id = "m1", sessionId = "a", role = "user",
            partsJson = """[{"type":"image","image_base64":"x"}]""",
            createdAt = 1L, sortOrder = 1,
        )
        val result = packChatHistoryWithBudget(
            skeletonBytes = 0L,
            budgetTotalBytes = 10_000L,
            sessionsInOrder = listOf(sessionJson("a") to listOf(mediaMsg)),
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertEquals(1, result.sessions.size)
        assertEquals(1, result.messages.size)
        assertEquals(0, result.messagesDropped)
        assertTrue(result.messages[0].getString("partsJson").contains("media message elided"))
    }

    // ── Lazy per-session loading [T-backup-lazy-chat-load] ──────────────

    @Test
    fun `lazy driver produces exactly the eager driver's result`() = runBlocking {
        val sessionsInOrder = listOf(
            sessionJson("a") to listOf(msg("a1", "a", "one", 1), msg("a2", "a", "two", 2)),
            sessionJson("b") to listOf(msg("b1", "b", "three", 1)),
            sessionJson("c") to listOf(msg("c1", "c", "four", 1)),
        )
        val eager = packChatHistoryWithBudget(
            skeletonBytes = 100L,
            budgetTotalBytes = 1_000_000L,
            sessionsInOrder = sessionsInOrder,
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        val lazyResult = packChatHistoryWithBudgetLazily(
            skeletonBytes = 100L,
            budgetTotalBytes = 1_000_000L,
            sessionJsons = sessionsInOrder.map { it.first },
            messagesAt = { sessionsInOrder[it].second },
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertEquals(eager.sessions.map { it.toString() }, lazyResult.sessions.map { it.toString() })
        assertEquals(eager.messages.map { it.toString() }, lazyResult.messages.map { it.toString() })
        assertEquals(eager.sessionsDropped, lazyResult.sessionsDropped)
        assertEquals(eager.messagesDropped, lazyResult.messagesDropped)
    }

    @Test
    fun `lazy driver stops loading sessions once the budget frontier is reached`() = runBlocking {
        // 40 sessions × 20 messages, budget worth a handful of them. The whole
        // point of the lazy driver is that the sessions past the frontier are
        // never read: materializing every eligible body up front is what blew
        // the 512MB largeHeap on a heavy install (2026-10-09).
        val total = 40
        val per = 20
        val loaded = mutableListOf<Int>()
        val result = packChatHistoryWithBudgetLazily(
            skeletonBytes = 0L,
            budgetTotalBytes = 3_000L,
            sessionJsons = (0 until total).map { sessionJson("s$it") },
            messagesAt = { index ->
                loaded += index
                (0 until per).map { msg("m-$index-$it", "s$index", "body $index $it", it) }
            },
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertTrue("some session must be dropped", result.sessionsDropped > 0)
        assertTrue("frontier must cut the loads (${loaded.size} of $total)", loaded.size < total)
        assertEquals("loads must be the first N sessions, in order",
            (0 until loaded.size).toList(), loaded.toList())
        assertTrue(result.messages.isNotEmpty())
    }

    @Test
    fun `lazy driver reads no message body when the skeleton already fills the budget`() = runBlocking {
        val loaded = mutableListOf<Int>()
        val result = packChatHistoryWithBudgetLazily(
            skeletonBytes = 10_000L,
            budgetTotalBytes = 5_000L,
            sessionJsons = listOf(sessionJson("a")),
            messagesAt = { loaded += it; emptyList() },
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertEquals(0, result.sessions.size)
        assertEquals(0, result.messages.size)
        assertEquals(1, result.sessionsDropped)
        assertEquals("no message body may be read", emptyList<Int>(), loaded.toList())
    }

    @Test
    fun `lazy preparation charges the full snapshot ledger before messages`() = runBlocking {
        val header = sessionJson("a")
        val ledger = JSONObject().put("complete", true).put("proof", "x".repeat(200))
        val full = JSONObject(header.toString()).put(ChatExecutionBackup.KEY, ledger)
        val budget = ConfigBackup.utf8Length(full.toString()) - 1
        val prepared = mutableListOf<Int>()
        val bodies = mutableListOf<Int>()
        val result = packChatHistoryWithBudgetLazily(
            skeletonBytes = 0L,
            budgetTotalBytes = budget,
            sessionJsons = listOf(header, sessionJson("b")),
            prepareSession = { index ->
                prepared += index
                header.put(ChatExecutionBackup.KEY, ledger)
            },
            messagesAt = { bodies += it; emptyList() },
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertEquals(listOf(0), prepared)
        assertTrue("ledger cannot evade the metadata byte charge", result.sessions.isEmpty())
        assertTrue(bodies.isEmpty())
        assertEquals(2, result.sessionsDropped)
    }

    @Test
    fun `base metadata frontier does not start any snapshot read`() = runBlocking {
        val prepared = mutableListOf<Int>()
        val result = packChatHistoryWithBudgetLazily(
            skeletonBytes = 0L,
            budgetTotalBytes = 1L,
            sessionJsons = listOf(sessionJson("a"), sessionJson("b")),
            prepareSession = { prepared += it },
            messagesAt = { error("tail must not be pulled") },
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertTrue(prepared.isEmpty())
        assertEquals(2, result.sessionsDropped)
    }

    @Test
    fun `exact prepared metadata frontier keeps header without uncharged growth`() = runBlocking {
        val header = sessionJson("a")
        val ledger = JSONObject().put("complete", true)
        val full = JSONObject(header.toString()).put(ChatExecutionBackup.KEY, ledger)
        val result = packChatHistoryWithBudgetLazily(
            skeletonBytes = 0L,
            budgetTotalBytes = ConfigBackup.utf8Length(full.toString()),
            sessionJsons = listOf(header),
            prepareSession = { header.put(ChatExecutionBackup.KEY, ledger) },
            messagesAt = { emptyList() },
            sanitize = ::sanitize,
            capReasoning = ::capReasoning,
        )
        assertEquals(1, result.sessions.size)
        assertEquals(full.toString(), result.sessions.single().toString())
        assertEquals(0, result.sessionsDropped)
    }

    // ── Per-part caps (sanitizeChatParts) ───────────────────────────────

    @Test
    fun `oversized text part is capped with marker`() {
        val huge = "t".repeat(ConfigBackup.MAX_BACKUP_TEXT_CHARS + 5_000)
        val json = """[{"type":"text","value":"$huge"}]"""
        val out = ConfigBackup.sanitizeChatParts(json)
        assertNotNull(out)
        val value = JSONArray(out!!).getJSONObject(0).optString("value")
        assertTrue(
            "text must be capped near the limit",
            value.length <= ConfigBackup.MAX_BACKUP_TEXT_CHARS + 64,
        )
        assertTrue("marker must be present", value.contains("truncated"))
    }

    @Test
    fun `small text part is untouched`() {
        val json = """[{"type":"text","value":"plain words"}]"""
        val out = ConfigBackup.sanitizeChatParts(json)!!
        assertEquals("plain words", JSONArray(out).getJSONObject(0).optString("value"))
    }

    @Test
    fun `oversized toolUse input is capped with marker`() {
        // Mirror of the production write shape: input is an escaped JSON
        // STRING inside value (ChatViewModel.buildAssistantPartsJson).
        val hugeArg = """{"command":"${"x".repeat(50_000)}"}"""
        val json = """
            [{"type":"toolUse","value":{
                "toolUseId":"call_1",
                "name":"shell_execute",
                "input":"${hugeArg.replace("\"", "\\\"")}",
                "description":""
            }}]
        """.trimIndent()
        val out = ConfigBackup.sanitizeChatParts(json)
        assertNotNull(out)
        val tu = JSONArray(out!!).getJSONObject(0).getJSONObject("value")
        val input = tu.optString("input")
        assertTrue(
            "toolUse input must be capped near the limit",
            input.length <= ConfigBackup.MAX_BACKUP_TOOL_INPUT_CHARS + 64,
        )
        assertTrue("marker must be present", input.contains("truncated"))
        assertEquals("toolUseId must survive", "call_1", tu.optString("toolUseId"))
        assertEquals("name must survive", "shell_execute", tu.optString("name"))
    }

    @Test
    fun `small toolUse input is untouched`() {
        val json = """
            [{"type":"toolUse","value":{
                "toolUseId":"c2","name":"file_read","input":"{\"path\":\"/tmp/a\"}"
            }}]
        """.trimIndent()
        val out = ConfigBackup.sanitizeChatParts(json)!!
        val tu = JSONArray(out).getJSONObject(0).getJSONObject("value")
        assertEquals("""{"path":"/tmp/a"}""", tu.optString("input"))
    }

    // ── Private replay has no portable backup/import lane ────────────────

    @Test
    fun privateReplayIsRemovedOnBothBackupFaces() {
        val raw = """[{"type":"text","value":"公开 hello"},{"type":"anthropicReplayV1","value":{"signature":"SIG_SYNTH_D05","data":"DATA_SYNTH_D05"}},{"type":"toolUse","value":{"toolUseId":"c","name":"file_read","input":"{}"}},{"type":"toolResult","value":{"toolUseId":"c","output":"ok","success":true}},{"type":"futurePart","value":"keep"}]"""
        for (out in listOf(ConfigBackup.sanitizeChatParts(raw)!!, ConfigBackup.sanitizeIncomingParts(raw))) {
            assertTrue(!out.contains("SIG_SYNTH_D05") && !out.contains("DATA_SYNTH_D05"))
            val parts = JSONArray(out)
            assertEquals(4, parts.length())
            assertEquals("公开 hello", parts.getJSONObject(0).getString("value"))
            assertEquals("toolUse", parts.getJSONObject(1).getString("type"))
            assertEquals("ok", parts.getJSONObject(2).getJSONObject("value").getString("output"))
            assertEquals("futurePart", parts.getJSONObject(3).getString("type"))
        }
    }

    @Test
    fun malformedReplayCannotRideImportRawFallback() {
        val raw = """[{"type":"anthropicReplayV1","value":{"data":"DATA_SYNTH_D05"}"""
        assertNull(ConfigBackup.sanitizeChatParts(raw))
        assertEquals("", ConfigBackup.sanitizeIncomingParts(raw))
        assertEquals("ordinary broken [", ConfigBackup.sanitizeIncomingParts("ordinary broken ["))
        assertEquals("", ConfigBackup.sanitizeIncomingParts("""[{"type":"anthropicReplayV1","value":{}}]"""))
    }

    @Test
    fun importStillKeepsLargePublicTextAfterDroppingReplay() {
        val text = "日".repeat(160_000)
        val raw = JSONArray().put(JSONObject().put("type", "text").put("value", text))
            .put(JSONObject().put("type", "anthropicReplayV1").put("value", JSONObject().put("data", "DATA_SYNTH_D05"))).toString()
        val imported = ConfigBackup.sanitizeIncomingParts(raw)
        assertEquals(text, JSONArray(imported).getJSONObject(0).getString("value"))
        assertTrue(!imported.contains("DATA_SYNTH_D05"))
    }

    // ── chatTruncated visibility (payload shape import reads) ───────────

    @Test
    fun `chatTruncated block carries the drop counters`() {
        val tr = JSONObject()
            .put("sessionsDropped", 3)
            .put("messagesDropped", 412)
            .put("budgetBytes", ConfigBackup.MAX_PAYLOAD_BYTES)
        val doc = JSONObject().put("chatTruncated", tr)
        val parsed = JSONObject(doc.toString())
        assertEquals(3, parsed.getJSONObject("chatTruncated").optInt("sessionsDropped"))
        assertEquals(412, parsed.getJSONObject("chatTruncated").optInt("messagesDropped"))
    }

    @Test
    fun `legacy payload without chatTruncated still parses as absent`() {
        val doc = JSONObject().put("chatSessions", JSONArray()).put("chatMessages", JSONArray())
        val parsed = JSONObject(doc.toString())
        assertNull(parsed.optJSONObject("chatTruncated"))
    }
}
