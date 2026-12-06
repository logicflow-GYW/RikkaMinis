package com.rikkaminis.app.workspace

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The one writer for MEMORY-ROLLUP.md.
 *
 * Replaces what the retired automatic loop used to provide, without bringing
 * any of it back:
 *
 *  - **one process-wide lock** around "read → decide → write", so two chat
 *    sessions (or a chat session and the tool row) cannot both decide a date is
 *    undistilled and append it twice;
 *  - **sibling-temp replacement** so a kill mid-write leaves the previous
 *    document intact instead of a truncated one. The temp file sits next to the
 *    target (same filesystem), which is what makes the rename atomic; the
 *    fallback covers filesystems that refuse ATOMIC_MOVE.
 *
 * No state file, no retry policy, no spend accounting: a manual rollup is a
 * single deliberate action, and the document itself is the checkpoint.
 */
internal object MemoryRollupFileIo {

    private val lock = Any()

    /** Serialises the whole read-modify-write, not just the write. */
    fun <T> transaction(block: () -> T): T = synchronized(lock) { block() }

    fun writeText(file: File, text: String) {
        val dir = file.parentFile ?: throw java.io.IOException("no parent directory for ${file.name}")
        if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("cannot create ${dir.path}")
        val temp = File(dir, "${file.name}.tmp-${System.nanoTime()}")
        try {
            temp.writeText(text)
            try {
                Files.move(
                    temp.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
    }
}
