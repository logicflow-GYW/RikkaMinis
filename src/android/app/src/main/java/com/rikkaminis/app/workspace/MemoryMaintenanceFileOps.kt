package com.rikkaminis.app.workspace

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** Fail-closed whole-file writes for the private maintenance state/ledger. */
internal object MemoryMaintenanceFileOps {
    fun replace(file: File, content: String) {
        val dir = file.parentFile ?: throw IOException("no parent directory")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("cannot create maintenance directory")
        val tmp = File.createTempFile(".maintenance-", ".tmp", dir)
        try {
            tmp.writeText(content)
            Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }
}
