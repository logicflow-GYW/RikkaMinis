package com.rikkaminis.app.ui.components

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay

/**
 * Sample while the composition's host is at least STARTED.
 *
 * Return immediately on becoming visible again, then resume the cadence.
 * Suspending work runs in the caller's coroutine so cancellation still owns
 * the lifecycle and the polling scope.
 */
internal suspend fun Lifecycle.pollWhileStarted(
    intervalMillis: Long = 1000L,
    refresh: suspend () -> Unit,
) {
    require(intervalMillis > 0L)
    repeatOnLifecycle(Lifecycle.State.STARTED) {
        while (true) {
            refresh()
            delay(intervalMillis)
        }
    }
}
