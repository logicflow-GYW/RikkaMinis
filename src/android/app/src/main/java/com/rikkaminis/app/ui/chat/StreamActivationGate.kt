package com.rikkaminis.app.ui.chat

/**
 * Activation and Stop share one monitor. In particular, a job that just won a
 * concurrency slot must not reactivate the tracker after Stop settled its
 * queued dispatch. Evaluate the live claim inside the monitor, immediately
 * before the activation side effect.
 */
internal fun activateStreamClaim(
    lock: Any,
    claimStillOwned: () -> Boolean,
    activate: () -> Unit,
): Boolean = synchronized(lock) {
    if (!claimStillOwned()) false else {
        activate()
        true
    }
}
