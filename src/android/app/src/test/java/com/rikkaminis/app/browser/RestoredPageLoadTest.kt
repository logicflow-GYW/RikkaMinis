package com.rikkaminis.app.browser

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestoredPageLoadTest {
    private val death = CompletableDeferred<Unit>()
    private val load = RestoredPageLoad()

    @Test fun readsWaitForCompletionButRoutingAndNewNavigationDoNot() = runBlocking {
        assertTrue(BrowserAction.GET_TEXT.needsRestoredDocument())
        assertTrue(BrowserAction.CLICK.needsRestoredDocument())
        assertTrue(BrowserAction.FETCH.needsRestoredDocument())
        assertTrue(BrowserAction.SET_COOKIES.needsRestoredDocument())
        assertFalse(BrowserAction.LIST_TABS.needsRestoredDocument())
        assertFalse(BrowserAction.CLOSE_TAB.needsRestoredDocument())
        assertFalse(BrowserAction.NAVIGATE.needsRestoredDocument())
        val reading = async(start = CoroutineStart.UNDISPATCHED) { load.awaitReady(death, 5000) }
        assertFalse(reading.isCompleted)
        assertTrue(load.finish())
        assertTrue(reading.await())
    }

    @Test fun errorPageFinishCannotTurnFailureIntoSuccess() = runBlocking {
        load.fail()
        assertTrue(load.failed)
        assertFalse(load.finish())
        assertFalse(load.awaitReady(death, 5000))
    }

    @Test fun errorDocumentCompletionCannotReleaseTheOwnersGate() = runBlocking {
        var releases = 0
        val reading = async(start = CoroutineStart.UNDISPATCHED) { load.awaitReady(death, 5000) }
        load.fail()
        assertFalse(load.finish { releases++ })
        assertFalse(reading.await())
        assertEquals(0, releases)
        // A tool dispatched after the error page finishes must also see failure.
        assertFalse(load.awaitReady(death, 5000))
    }

    @Test fun successfulDocumentReleasesTheOwnersGateExactlyOnce() = runBlocking {
        var releases = 0
        assertTrue(load.finish { releases++ })
        assertFalse(load.finish { releases++ })
        assertEquals(1, releases)
        assertTrue(load.awaitReady(death, 5000))
    }

    @Test fun timeoutAndCancellationDoNotPoisonRetry() = runBlocking {
        assertFalse(load.awaitReady(death, 5))
        val reading = async(start = CoroutineStart.UNDISPATCHED) { load.awaitReady(death, 5000) }
        reading.cancelAndJoin()
        assertTrue(reading.isCancelled)
        assertTrue(load.finish())
        assertTrue(load.awaitReady(death, 5000))
    }

    @Test fun destructionReleasesPendingRead() = runBlocking {
        val reading = async(start = CoroutineStart.UNDISPATCHED) { load.awaitReady(death, 5000) }
        death.complete(Unit)
        assertFalse(reading.await())
    }
}
