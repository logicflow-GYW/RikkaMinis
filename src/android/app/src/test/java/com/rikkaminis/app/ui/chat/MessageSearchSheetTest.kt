package com.rikkaminis.app.ui.chat

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class MessageSearchSheetTest {
    @Test fun pickerMidnightIsACalendarDayInTheDeviceZone() {
        val utc = Instant.parse("2026-12-30T00:00:00Z").toEpochMilli()
        val dates = MessageSearchDates(utc, utc + 86_400_000)
        val bounds = dates.bounds(ZoneId.of("Asia/Shanghai"))
        assertEquals(Instant.parse("2026-12-29T16:00:00Z").toEpochMilli(), bounds.first)
        assertEquals(Instant.parse("2026-12-31T15:59:59.999Z").toEpochMilli(), bounds.last)
    }

    @Test fun dayLengthFollowsDaylightSavingChanges() {
        val zone = ZoneId.of("America/New_York")
        for ((day, hours) in listOf("2026-03-08" to 23L, "2026-11-01" to 25L)) {
            val utc = Instant.parse("${day}T00:00:00Z").toEpochMilli()
            val bounds = MessageSearchDates(utc, utc).bounds(zone)
            assertEquals(hours * 3_600_000, bounds.last - bounds.first + 1)
        }
    }

    @Test fun liveAndRestoredAssistantRowsResolveToTheirOwnBubble() {
        val messages = listOf(
            ChatMessage("restored", "assistant", "one", sourceDbIds = listOf("db1", "db2")),
            ChatMessage("user", "user", "two"),
            ChatMessage("runtime", "assistant", "three"),
        )
        // Same-VM transcript reload replaced the old bubble with a merged row.
        val live = mapOf("old-runtime" to listOf("db2"), "runtime" to listOf("db3", "db4"))
        val rows = buildAggregateChatItems(messages)
        for ((id, expected) in listOf("db2" to 0, "user" to 1, "db4" to 2, "missing" to -1)) {
            val target = focusBubbleId(id, live, messages)
            assertEquals(expected, focusRowIndex(rows, target))
            if (expected >= 0) assertEquals(messages.size - expected, focusTailSize(messages, target))
        }
    }
}
