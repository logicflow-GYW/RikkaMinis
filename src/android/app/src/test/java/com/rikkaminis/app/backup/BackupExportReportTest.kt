package com.rikkaminis.app.backup

import com.rikkaminis.app.data.repository.ChatExecutionRepository
import com.rikkaminis.app.data.repository.FakeChatExecutionDao
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BackupExportReportTest {
    private fun header(id: String) = JSONObject().put("id", id).put(
        ChatExecutionBackup.KEY,
        JSONObject().put("version", 1).put("complete", true).put("dispatches", JSONArray()),
    )

    private fun longMessage(id: String, n: Int) = BudgetChatMessage(
        id = "$id-$n", sessionId = id, role = "user",
        partsJson = JSONArray().put(JSONObject().put("type", "text").put("value", "a".repeat(4001))).toString(),
        createdAt = n.toLong(), sortOrder = n, reasoningContent = "r".repeat(2001),
    )

    @Test fun byteFrontierCountsTheWholeSuffixAndNeverReportsRejectedTextAsShortened() = runBlocking {
        val headers = listOf(header("x"), header("y"))
        val accounting = ChatExportAccounting()
        val packed = packChatHistoryWithBudgetLazily(
            0, ConfigBackup.utf8Length(headers.first().toString()), headers,
            messagesAt = { index ->
                assertEquals(0, index)
                (3 downTo 1).map { longMessage("x", it) }
            },
            sanitize = accounting::sanitize, capReasoning = ConfigBackup::capReasoningContent,
            onMessageKept = accounting::onMessageKept,
        )
        val issues = accounting.finish(headers, packed)
        assertEquals(3, issues.first().overByteBudget)
        assertEquals(0, issues.first().shortenedMessages)
        assertTrue(issues.last().sessionOmitted)
        val summary = requireNotNull(ChatExportAccounting.truncation(issues, 200))
        assertEquals(3, summary.getInt("messagesDropped"))
        assertEquals(1, summary.getInt("sessionsDropped"))
        assertFalse(headers.first().getJSONObject(ChatExecutionBackup.KEY).getBoolean("complete"))
    }

    @Test fun textAndReasoningShorteningCountOnceWithoutDowngradingRoundCoverage() = runBlocking {
        val headers = listOf(header("s"))
        val accounting = ChatExportAccounting()
        val packed = packChatHistoryWithBudgetLazily(
            0, 90000, headers, messagesAt = { listOf(longMessage("s", 0)) },
            sanitize = accounting::sanitize, capReasoning = ConfigBackup::capReasoningContent,
            onMessageKept = accounting::onMessageKept,
        )
        val issues = accounting.finish(headers, packed)
        assertEquals(1, issues.single().shortenedMessages)
        assertTrue(headers.first().getJSONObject(ChatExecutionBackup.KEY).getBoolean("complete"))
        assertNull(ChatExportAccounting.truncation(issues, 90000))
    }

    @Test fun unreadableRowsAndUnreadableSessionsAreDifferentAndDoNotAffectOthers() {
        val headers = listOf(header("a"), header("b"), header("c"))
        val accounting = ChatExportAccounting()
        accounting.recordRead("a", null)
        accounting.recordRead("b", BackupMessageTail(emptyList<String>(), unreadableRows = 2, limitDropped = 0))
        val issues = accounting.finish(headers, BudgetPackResult(headers, emptyList(), 0, 0))
        val summary = requireNotNull(ChatExportAccounting.truncation(issues, 90000))
        assertEquals(2, issues.size)
        assertEquals(2, summary.getInt("messagesUnreadable"))
        assertEquals(1, summary.getInt("sessionsUnreadable"))
        assertEquals(2, ConfigBackup.chatTruncationNotes(summary).size)
        assertTrue(headers.last().getJSONObject(ChatExecutionBackup.KEY).getBoolean("complete"))
        assertFalse(ChatExportAccounting.requiresGlobalDowngrade(summary))
        assertTrue(ChatExportAccounting.requiresGlobalDowngrade(summary.put("shardsMissing", 1)))
        assertTrue(ChatExportAccounting.requiresGlobalDowngrade(JSONObject().put("messagesDropped", 1)))
        assertTrue(ChatExportAccounting.requiresGlobalDowngrade(JSONObject().put("coverageScope", "unsupported")))
        assertFalse(ChatExportAccounting.requiresGlobalDowngrade(null))
    }

    @Test fun newEventCapAndExistingCoverageLossAreVisibleIndependently() = runBlocking {
        val source = ChatExecutionRepository(FakeChatExecutionDao())
        source.initializeSession("cap")
        repeat(257) { source.recordDispatch("cap", "round", "try-$it", "run", "m") }
        val ledger = ChatExecutionBackup.export(source, "cap", ChatExecutionBackup.MAX_EVENTS_TOTAL)
        assertEquals(256, ledger.getJSONArray("dispatches").length())
        val headers = listOf(
            header("cap").put(ChatExecutionBackup.KEY, ledger),
            header("old").put(ChatExecutionBackup.KEY, ChatExecutionBackup.export(source, "old", 20)),
            header("noneLeft").put(ChatExecutionBackup.KEY, ChatExecutionBackup.export(source, "cap", 0)),
        )
        val issues = ChatExportAccounting().finish(headers, BudgetPackResult(headers, emptyList(), 0, 0))
        assertEquals(listOf(true, false, true), issues.map { it.eventLimitReached })
        assertEquals(listOf(false, true, false), issues.map { it.priorCoverageIncomplete })
        assertTrue(BackupExportReport(0, 3, 0, issues).needsAttention)
        assertNull(ChatExportAccounting.truncation(issues, 90000))
    }
}
