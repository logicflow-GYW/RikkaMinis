package com.rikkaminis.app.browser

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

internal fun BrowserAction.needsRestoredDocument(): Boolean = when (this) {
    BrowserAction.NEW_TAB, BrowserAction.LIST_TABS, BrowserAction.CLOSE_TAB,
    BrowserAction.NAVIGATE, BrowserAction.SET_VIEWPORT, BrowserAction.SET_USER_AGENT -> false
    // FETCH executes JavaScript in this document; cookie setters use its host.
    else -> true
}

/** WebView can finish its own error page after reporting a main-frame error.
 * Only a successful first completion may release the restored-document gate. */
internal class RestoredPageLoad {
    private val ready = CompletableDeferred<Boolean>()
    @Volatile var failed = false
        private set

    // WebView callbacks are Main-confined. Only awaitReady runs on workers.
    fun fail() {
        failed = true
        ready.complete(false)
    }

    fun finish(): Boolean = ready.complete(true)

    suspend fun awaitReady(tabDeath: CompletableDeferred<Unit>, timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) {
            select<Boolean> {
                tabDeath.onAwait { false }
                ready.onAwait { it }
            }
        } ?: false
}
