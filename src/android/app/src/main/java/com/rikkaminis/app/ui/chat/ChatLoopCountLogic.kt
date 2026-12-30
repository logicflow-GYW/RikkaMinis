package com.rikkaminis.app.ui.chat

/**
 * Presentation only: the caller supplies the durable execution ledger count.
 * Missing coverage with no events is unknown, whereas a new empty session has
 * explicit complete coverage and displays zero. Transcript blocks never infer
 * or supplement this value.
 */
internal fun recordedModelInteractionRounds(recordedRounds: Long, complete: Boolean): Long? =
    recordedRounds.takeIf { complete || it > 0L }
