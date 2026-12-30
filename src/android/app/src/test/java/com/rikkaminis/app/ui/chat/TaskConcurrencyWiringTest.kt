package com.rikkaminis.app.ui.chat

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskConcurrencyWiringTest {
    private val sheet = ChatSourceSlices.source("TaskManagerSheet.kt")

    @Test fun summaryStaysOutsideTheFilterAndPollsGlobalRunSlotsOnlyWhileVisible() {
        val list = sheet.substringAfter("private fun TaskList(").substringBefore("\n@Composable")
        val summary = list.indexOf("TaskConcurrencySummary()")
        assertTrue(summary in 0 until list.indexOf("horizontalScroll("))
        assertTrue(summary in 0 until list.indexOf("LazyColumn("))

        // Session lists can deduplicate two runs and filters can hide both.
        val body = sheet.substringAfter("private fun TaskConcurrencySummary()")
            .substringBefore("\n@Composable").filterNot(Char::isWhitespace)
        assertTrue(body.contains("lifecycle.pollWhileStarted{occupancy=SessionConcurrencyManager.occupancy()}"))
        assertTrue(body.contains("vallimit=SessionConcurrencyManager.effectiveMax"))
        for (label in listOf("usage_run_sessions", "settings_max_concurrent_subtitle")) {
            assertTrue(body.contains("R.string.$label,limit,occupancy.active,occupancy.waiting"))
        }
        assertTrue(body.contains("stateDescription=counts"))
    }

    @Test fun allLocalesFormatRunningLimitAndQueueForDisplayAndSpeech() {
        for (dir in listOf("values", "values-de", "values-ja", "values-ko", "values-ru", "values-zh", "values-zh-rTW")) {
            val xml = ChatSourceSlices.anySource("app/src/main/res/$dir/strings.xml")
            fun render(key: String): String {
                val pattern = Regex("""<string name="$key">([^<]+)</string>""")
                val value = pattern.find(xml)?.groupValues?.get(1) ?: error("$dir missing $key")
                return String.format(Locale.ROOT, value, 4, 2, 1)
            }
            val visible = render("usage_run_sessions")
            assertTrue(dir, visible.contains("2 / 4"))
            assertEquals(dir, "241", visible.filter(Char::isDigit))
            assertEquals(dir, "421", render("settings_max_concurrent_subtitle").filter(Char::isDigit))
        }
    }
}
