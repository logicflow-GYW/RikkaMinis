package com.rikkaminis.app.crash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashFrequencyEvidenceTest {
    @Test
    fun `one native crash and its system companion still count as one crash`() {
        val files = listOf(
            "native-crash-2027-01-02T01-46-05Z.log",
            "native-crash-exit-1798854365000-14623.log",
            "native-crash-exit-1798854365000-14623.pb",
        )
        assertEquals(1, files.count(::countsTowardCrashFrequency))
    }

    @Test
    fun `two independent crashes still reach the burst threshold`() {
        val files = listOf(
            "native-crash-2027-01-02T01-46-05Z.log",
            "native-crash-exit-1798854365000-14623.log",
            "crash-2027-01-02_01-47-05.log",
        )
        assertEquals(2, files.count(::countsTowardCrashFrequency))
    }

    @Test
    fun `partial and unrelated logs cannot become crash events`() {
        assertTrue(countsTowardCrashFrequency("crash-2027-01-02_01-47-05.log"))
        assertTrue(countsTowardCrashFrequency("native-crash-2027-01-02T01-46-05Z.log"))
        assertFalse(countsTowardCrashFrequency("native-crash-exit-1798854365000-14623.log"))
        assertFalse(countsTowardCrashFrequency("native-crash-2027-01-02T01-46-05Z.log.part"))
        assertFalse(countsTowardCrashFrequency("minis-2027-01-02.log"))
    }
}
