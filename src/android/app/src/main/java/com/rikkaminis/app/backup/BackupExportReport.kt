package com.rikkaminis.app.backup

import org.json.JSONObject

/** Manual exports keep the details in memory until dismissed. No message bodies or titles in notifications. */
data class BackupExportReport(
    val readFailures: Int,
    val sessionCount: Int,
    val messageCount: Int,
    val issues: List<SessionIssue>,
) {
    data class SessionIssue(
        val sessionId: String,
        val title: String?,
        val sessionOmitted: Boolean = false,
        val overMessageLimit: Int = 0,
        val overByteBudget: Int = 0,
        val unreadableMessages: Int = 0,
        val sessionReadFailed: Boolean = false,
        val shortenedMessages: Int = 0,
        val eventLimitReached: Boolean = false,
        val priorCoverageIncomplete: Boolean = false,
    ) {
        internal val historyIncomplete get() = sessionOmitted || sessionReadFailed ||
            overMessageLimit > 0 || overByteBudget > 0 || unreadableMessages > 0
    }

    val needsAttention get() = readFailures > 0 || issues.isNotEmpty()
}

/**
 * Paired with a single sequential pack. The byte frontier can reject the last
 * sanitized message, so only commit shortening after the message is accepted.
 */
internal class ChatExportAccounting {
    private data class Loss(
        var limitDropped: Int = 0,
        var unreadable: Int = 0,
        var readFailed: Boolean = false,
        var shortened: Int = 0,
    )

    private val byId = mutableMapOf<String, Loss>()
    private var shortened = false

    fun recordRead(sessionId: String, tail: BackupMessageTail<*>?) {
        if (tail == null) byId.getOrPut(sessionId) { Loss() }.readFailed = true
        else if (tail.unreadableRows > 0 || tail.limitDropped > 0) {
            byId.getOrPut(sessionId) { Loss() }.apply {
                unreadable = tail.unreadableRows
                limitDropped = tail.limitDropped
            }
        }
    }

    fun sanitize(parts: String): String? {
        shortened = false
        return ConfigBackup.sanitizeChatParts(parts, onShortened = { shortened = true })
    }

    fun onMessageKept(message: BudgetChatMessage) {
        val reasoning = message.reasoningContent
        if (shortened || (!reasoning.isNullOrBlank() && reasoning.length > ConfigBackup.MAX_BACKUP_REASONING_CHARS)) {
            byId.getOrPut(message.sessionId) { Loss() }.shortened++
        }
    }

    fun finish(headers: List<JSONObject>, packed: BudgetPackResult): List<BackupExportReport.SessionIssue> =
        headers.mapIndexedNotNull { index, header ->
            val id = header.getString("id")
            val title = header.optString("title").take(96).takeIf { it.isNotBlank() }
            if (index >= packed.sessions.size) {
                // Metadata did not fit. Preparation may have read a bounded tail, but
                // nothing was packed; report the whole omitted session, not guessed row counts.
                return@mapIndexedNotNull BackupExportReport.SessionIssue(id, title, sessionOmitted = true)
            }
            val loss = byId[id]
            val ledger = header.optJSONObject(ChatExecutionBackup.KEY)
            val eventLimit = ledger?.optBoolean("eventLimitReached") == true
            val issue = BackupExportReport.SessionIssue(
                sessionId = id,
                title = title,
                overMessageLimit = loss?.limitDropped ?: 0,
                // The packer stops permanently at the first message that did not fit.
                overByteBudget = if (index == packed.sessions.lastIndex) packed.messagesDropped else 0,
                unreadableMessages = loss?.unreadable ?: 0,
                sessionReadFailed = loss?.readFailed == true,
                shortenedMessages = loss?.shortened ?: 0,
                eventLimitReached = eventLimit,
                priorCoverageIncomplete = !eventLimit && ledger?.optBoolean("complete") != true,
            )
            if (issue.historyIncomplete) {
                ledger?.put("complete", false)?.put("reason", "incomplete_export")
            }
            issue.takeIf {
                it.historyIncomplete || it.shortenedMessages > 0 || it.eventLimitReached || it.priorCoverageIncomplete
            }
        }

    companion object {
        private const val SCOPE = "session-v1"

        /** Missing or unfamiliar attribution, including legacy shard loss, remains conservative. */
        fun requiresGlobalDowngrade(truncation: JSONObject?): Boolean =
            truncation != null && (truncation.optString("coverageScope") != SCOPE ||
                truncation.optInt("shardsMissing") > 0 || truncation.optInt("unparsableLines") > 0)

        fun truncation(issues: List<BackupExportReport.SessionIssue>, budgetBytes: Long): JSONObject? {
            if (issues.none { it.historyIncomplete }) return null
            return JSONObject().apply {
                put("coverageScope", SCOPE)
                put("sessionsDropped", issues.count { it.sessionOmitted })
                put("messagesDropped", issues.sumOf { it.overByteBudget })
                put("messagesLimitDropped", issues.sumOf { it.overMessageLimit })
                put("messagesUnreadable", issues.sumOf { it.unreadableMessages })
                put("sessionsUnreadable", issues.count { it.sessionReadFailed })
                put("budgetBytes", budgetBytes)
            }
        }
    }
}
