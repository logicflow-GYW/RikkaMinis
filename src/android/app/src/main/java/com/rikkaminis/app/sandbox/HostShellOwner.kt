package com.rikkaminis.app.sandbox

/** Captured from kernel peer credentials at socket acceptance, before reading guest input. */
class HostShellOwner internal constructor(
    val sessionId: String,
    val runId: String?,
    private val current: () -> Boolean,
) {
    fun isCurrent(): Boolean = current()
}
