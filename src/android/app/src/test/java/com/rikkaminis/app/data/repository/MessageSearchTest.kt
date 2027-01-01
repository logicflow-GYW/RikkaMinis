package com.rikkaminis.app.data.repository

import android.content.ContextWrapper
import androidx.sqlite.db.SupportSQLiteProgram
import androidx.sqlite.db.SupportSQLiteQuery
import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.MessageEntity
import com.rikkaminis.app.data.db.MessageSearchRow
import com.rikkaminis.app.sandbox.NativeOffloadRequest
import com.rikkaminis.app.sandbox.offload.SessionsOffloadHandler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageSearchTest {
    private fun text(value: String) = JSONObject().put("type", "text").put("value", value)

    private fun row(
        id: String,
        body: String,
        time: Long = 100,
        session: String = "s",
        role: String = "user",
    ) = MessageSearchRow(session, id, role, time, JSONArray().put(text(body)).toString())

    @Test fun matchesAllLiteralTermsInTheSameMessage() = runBlocking {
        val needle = "项目 100% alpha_beta \"A\"\nB c:\\tmp"
        val terms = messageSearchKeywords("  $needle  项目  ")
        assertEquals(listOf("项目", "100%", "alpha_beta", "\"A\"\nB", "c:\\tmp"), terms)
        val dao = SearchDao(listOf(
            row("right", needle.lowercase()),
            row("percent", needle.replace("100%", "1000")),
            row("underscore", needle.replace('_', 'X')),
            row("newline", needle.replace("\n", "\\n")),
            row("quotes", needle.replace("\"", "")),
            row("partial", "项目 100% alpha_beta"),
        ))
        val hits = ChatRepository(dao).searchMessages(null, terms, 10, null, null)
        assertEquals(listOf("right"), hits.map { it.messageId })
        assertEquals(needle.lowercase(), hits.single().snippet)
    }

    @Test fun excludesMetadataAndInvisibleText() {
        val mixed = JSONArray()
            .put(text("public <system-reminder>private</system-reminder> text"))
            .put(text("<user-attached-files>secret</user-attached-files>"))
            .put(JSONObject().put("type", "toolUse").put("value", JSONObject().put("name", "hidden")))
            .put(JSONObject().put("type", "anthropicReplayV1").put("value", "replay"))
        val r = row("a", "").copy(partsJson = mixed.toString())
        assertEquals("publictext", r.visibleSearchSnippet(listOf("PUBLIC", "text")))
        for (absent in listOf("private", "secret", "hidden", "replay", "type", "value", "toolUse")) {
            assertNull(r.visibleSearchSnippet(listOf("public", absent)))
        }
        assertNull(row("normal", "hello").visibleSearchSnippet(listOf("text")))
        assertNull(r.copy(partsJson = "[{\"type\":\"text\"").visibleSearchSnippet(listOf("type")))
        assertNull(r.copy(partsJson = """[{"type":"toolResult","value":{"output":"abc"}}]""")
            .visibleSearchSnippet(listOf("abc")))
    }

    @Test fun cliPreservesLiteralNewlinesInAKeyword() {
        val dao = SearchDao(listOf(row("joined", "abc def"), row("split", "abc\ndef")))
        val result = SessionsOffloadHandler(ChatRepository(dao), ContextWrapper(null)).handle(
            NativeOffloadRequest(
                0, listOf("minis-sessions-cli", "search", "--keywords", "abc\ndef", "-q", "--compact"),
                emptyMap(), "/", "s",
            ),
        )
        assertEquals(0, result.exitCode)
        val messages = JSONObject(result.output).getJSONArray("messages")
        assertEquals(1, messages.length())
        assertEquals("split", messages.getJSONObject(0).getString("message_id"))
    }

    @Test fun searchesDecodedAndConcatenatedTextAndKeepsUnicodeOffsets() {
        val r = row("a", "").copy(partsJson =
            """[{"type":"text","value":"\u9879"},{"type":"text","value":"目\n示例"}]""")
        assertEquals("项目\n示例", r.visibleSearchSnippet(listOf("项目\n示例")))
        val long = row("b", "İ".repeat(1300) + "Über" + "x".repeat(1200))
        val snippet = long.visibleSearchSnippet(listOf("über"))!!
        assertTrue(snippet.contains("Über"))
        assertTrue(snippet.length <= ChatRepository.SNIPPET_MAX + 2)
    }

    @Test fun hidesAssistantArtifactsWithoutRemovingUserCode() {
        val closer = row("1", "</thinking>hello")
        assertNull(closer.copy(role = "assistant").visibleSearchSnippet(listOf("</thinking>")))
        assertEquals("</thinking>hello", closer.visibleSearchSnippet(listOf("</thinking>")))
        val bridge = row("2", "(Interrupted mid-task to handle your new message. Will return to the prior task after.)")
        assertNull(bridge.copy(role = "assistant").visibleSearchSnippet(listOf("Interrupted")))
    }

    @Test fun fillsAfterSeveralRejectedPagesAndUsesIdToBreakDateTies() = runBlocking {
        val noise = List(MessageSearchPage.SIZE * 2 + 5) {
            row("z$it", "abc <system-reminder>needle</system-reminder>")
        }
        val dao = SearchDao(noise + listOf(row("a", "needle"), row("c", "needle"), row("b", "needle")))
        val repo = ChatRepository(dao)
        val first = repo.searchMessages(null, listOf("needle"), 2, null, null)
        assertEquals(listOf("c", "b"), first.map { it.messageId })
        assertEquals(3, dao.calls)
        val next = repo.searchMessages(null, listOf("needle"), 2, null, null, before = first.last())
        assertEquals(listOf("a"), next.map { it.messageId })
    }

    @Test fun scopedMissSortsReferencesInWindowsAndPreservesTiesAcrossBatches() = runBlocking {
        val size = MessageSearchPage.SIZE
        val window = MessageSearchPage.REF_WINDOW
        val hitIds = listOf(window + 2, window + 1, 3, 2, 1, 0)
        fun id(i: Int) = i.toString().padStart(4, '0')
        val rows = List(size + window + 3) { i ->
            row(id(i), if (i in hitIds) "xÜber项目" else "noise")
        }
        val dao = SearchDao(rows + listOf(
            row("z", "Über项", session = "other"), row("y", "Über项", role = "assistant"),
        ))
        val repo = ChatRepository(dao)
        val hits = repo.searchMessages(listOf("s"), listOf("über项"), 5, 100, 100, "user")
        assertEquals(hitIds.take(5).map(::id), hits.map { it.messageId })
        // One direct page, one full window and a partial window. The bodies
        // always come back in pages of at most SIZE (checked by SearchDao).
        assertEquals(3, dao.orderedQueries)
        val next = repo.searchMessages(listOf("s"), listOf("über项"), 5, 100, 100, "user", hits.last())
        assertEquals(listOf(id(0)), next.map { it.messageId })
    }

    @Test fun scopedDenseHitsStayOnTheDirectPath() = runBlocking {
        val limit = MessageSearchPage.SIZE + 1
        val dao = SearchDao(List(limit * 2) { row("id$it", "match") })
        val hits = ChatRepository(dao).searchMessages(listOf("s"), listOf("match"), limit, null, null)
        assertEquals(limit, hits.size)
        assertEquals(2, dao.calls)
    }

    @Test fun deletedOrReplacedReferencesCannotLeakTextOrChangeTheCursor() = runBlocking {
        val refs = List(5) { row("id$it", "").copy(partsJson = "") }
        val unchanged = row("id4", "ok")
        val dao = SearchDao(listOf(
            row("id1", "moved", session = "other"), row("id2", "new role", role = "assistant"),
            row("id3", "new date", time = 200), unchanged,
        ))
        assertEquals(refs.take(4) + unchanged, dao.loadMessageSearchBodies(refs))
    }

    @Test fun boundsAreInclusiveAndScopeAndRoleAreBoundBeforePaging() = runBlocking {
        val dao = SearchDao(listOf(
            row("before", "ok", 9), row("lower", "ok", 10),
            row("upper", "ok", 20, session = "s'2"), row("after", "ok", 21),
            row("unrelated", "ok", 15, session = "s3"),
            row("assistant", "ok", 15, role = "assistant"), row("hidden", "ok", 15, role = "system"),
        ))
        val repo = ChatRepository(dao)
        val hits = repo.searchMessages(listOf("s", "s'2"), listOf("ok"), 5, 10, 20, "user")
        assertEquals(listOf("upper", "lower"), hits.map { it.messageId })
        assertEquals(listOf("assistant"), repo.searchMessages(null, listOf("ok"), 5, 15, 15, "assistant")
            .map { it.messageId })
        assertEquals(2, repo.searchMessages(null, listOf("ok"), 5, 15, 15).size)
    }

    @Test fun cursorFailureStillAdvancesPastAnEntireUnreadablePage() = runBlocking {
        val dao = SearchDao(List(MessageSearchPage.SIZE) { row("z$it", "needle") } + row("a", "needle"),
            failFirstPage = true)
        val hits = ChatRepository(dao).searchMessages(null, listOf("needle"), 1, null, null)
        assertEquals(listOf("a"), hits.map { it.messageId })
    }

    @Test fun unreadableBodyBatchReusesItsReferencesButCancellationEscapes() = runBlocking {
        val rows = List(MessageSearchPage.SIZE) { row("z$it", "noise") } +
            List(MessageSearchPage.SIZE) { row("y$it", "needle") } + row("a", "needle")
        suspend fun search(dao: SearchDao) =
            ChatRepository(dao).searchMessages(listOf("s"), listOf("needle"), 1, null, null)

        val dao = SearchDao(rows, firstBodyFailure = IllegalStateException("CursorWindow too small"))
        assertEquals(listOf("a"), search(dao).map { it.messageId })
        assertEquals(2, dao.orderedQueries)

        val cancelled = SearchDao(rows, firstBodyFailure = CancellationException("CursorWindow"))
        val failure = runCatching { search(cancelled) }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(3, cancelled.calls)
    }

    @Test fun emptyRequestNeverReadsHistory() = runBlocking {
        val dao = SearchDao(emptyList())
        val repo = ChatRepository(dao)
        assertTrue(repo.searchMessages(null, emptyList(), 1, null, null).isEmpty())
        assertTrue(repo.searchMessages(null, listOf(""), 1, null, null).isEmpty())
        assertTrue(repo.searchMessages(null, listOf("ok"), 0, null, null).isEmpty())
        assertEquals(0, dao.calls)
    }

    /** Execute the production SQL and bound arguments with Python's SQLite
     * like ProviderConfigDaoSqliteTest. No Android runtime or JDBC dependency. */
    private class SearchDao(
        val rows: List<MessageSearchRow>,
        val failFirstPage: Boolean = false,
        var firstBodyFailure: Exception? = null,
    ) : ChatDao by ChatRepositoryCreateSessionTest.RecordingDao() {
        var calls = 0
        var orderedQueries = 0
        override suspend fun getMessage(id: String): MessageEntity? = error("CursorWindow too small")

        override suspend fun runMessageSearchQuery(query: SupportSQLiteQuery): List<MessageSearchRow> {
            calls++
            check(calls < 24) { "Search failed to advance" }
            if (failFirstPage && calls == 1) error("CursorWindow too small")
            if ("ORDER BY" in query.sql) orderedQueries++ else firstBodyFailure?.let {
                firstBodyFailure = null
                throw it
            }
            val args = JSONArray()
            query.bindTo(object : SupportSQLiteProgram {
                override fun bindLong(index: Int, value: Long) { args.put(index - 1, value) }
                override fun bindString(index: Int, value: String) { args.put(index - 1, value) }
                override fun bindNull(index: Int) = error("unexpected null")
                override fun bindDouble(index: Int, value: Double) = error("unexpected double")
                override fun bindBlob(index: Int, value: ByteArray) = error("unexpected blob")
                override fun clearBindings() = Unit
                override fun close() = Unit
            })
            val data = JSONArray(rows.map { listOf(it.sessionId, it.id, it.role, it.createdAt, it.partsJson) })
            val driver = """
                import json, sqlite3, sys
                rows, sql, args = json.load(sys.stdin)
                db = sqlite3.connect(":memory:")
                db.execute("CREATE TABLE messages(session_id TEXT, id TEXT PRIMARY KEY, role TEXT, created_at INTEGER, parts_json TEXT, sort_order INTEGER)")
                db.execute("CREATE UNIQUE INDEX by_session ON messages(session_id, sort_order)")
                db.execute("CREATE INDEX by_date ON messages(created_at)")
                db.executemany("INSERT INTO messages VALUES(?,?,?,?,?,?)", (r + [i] for i, r in enumerate(rows)))
                print(json.dumps(db.execute(sql, args).fetchall()))
            """.trimIndent()
            val process = ProcessBuilder("python3", "-c", driver).redirectErrorStream(true).start()
            process.outputStream.bufferedWriter().use { it.write(JSONArray().put(data).put(query.sql).put(args).toString()) }
            val stdout = process.inputStream.bufferedReader().use { it.readText() }
            check(process.waitFor() == 0) { stdout }
            val result = JSONArray(stdout)
            val page = List(result.length()) { i ->
                val r = result.getJSONArray(i)
                MessageSearchRow(r.getString(0), r.getString(1), r.getString(2), r.getLong(3), r.getString(4))
            }
            check(page.size <= MessageSearchPage.SIZE || page.all { it.partsJson.isEmpty() })
            return page
        }
    }
}
