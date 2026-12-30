package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Replaces the former transcript approximation tests: tool/thinking blocks and
 * assistant bubbles cannot represent dispatched rounds (parallel tools overcount
 * and same-bubble continuations undercount). The UI now only presents the ledger.
 */
class ChatLoopCountLogicTest {
    @Test fun newEmptySessionDisplaysZero() {
        assertEquals(0L, recordedModelInteractionRounds(0, complete = true))
    }

    @Test fun legacyHistoryWithoutRecordsRemainsUnknown() {
        assertNull(recordedModelInteractionRounds(0, complete = false))
    }

    @Test fun legacyHistoryWithRecordsShowsOnlyRecordedRounds() {
        assertEquals(2L, recordedModelInteractionRounds(2, complete = false))
    }

    @Test fun completeLedgerIsNotEstimatedFromVisibleHistory() {
        assertEquals(3L, recordedModelInteractionRounds(3, complete = true))
        assertEquals(2_147_483_648L, recordedModelInteractionRounds(2_147_483_648, complete = true))
    }
}
