package com.rikkaminis.app.backup

import kotlinx.coroutines.CancellationException
import java.io.IOException

/** Required sources may be empty, but read failures cannot be exported as empty. */
internal suspend fun <T> readRequiredBackupSource(name: String, read: suspend () -> T): T = try {
    read()
} catch (t: Exception) {
    if (t is CancellationException) throw t
    throw IOException("Cannot back up $name because it could not be read", t)
}
