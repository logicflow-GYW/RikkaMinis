package com.rikkaminis.app.sandbox

import android.content.Context
import com.rikkaminis.app.data.storage.SessionHistoryFiles
import java.io.File
import java.util.concurrent.TimeUnit

/** Dedicated PRoot, no global bind table, caller shell mutex or concurrency slot. */
class SessionHistoryFileDelegate(private val context: Context) {
    private val manager = RootfsManager.getInstance(context)
    private val filesRoot = context.filesDir.canonicalFile
    private val backing get() = File(manager.rootfsDir, ".l2s-backing").canonicalFile
    private val files get() = SessionHistoryFiles(filesRoot, backing)

    fun prepare(id: String): SessionHistoryFiles.Plan {
        check(PRootKernel.isBooted && manager.prootBinary.isFile && manager.prootBinary.canExecute()) { "PRoot unavailable" }
        check(!java.nio.file.Files.isSymbolicLink(manager.rootfsDir.toPath()) &&
            File(manager.rootfsDir, "bin/busybox").canRead()) { "Rootfs unavailable" }
        check(backing.isDirectory && !java.nio.file.Files.isSymbolicLink(backing.toPath())) { "L2S root unavailable" }
        return files.plan(id)
    }

    fun delete(plan: SessionHistoryFiles.Plan): Boolean {
        // This recheck narrows ordinary I/O changes; the sid admission lease,
        // not this scan, is the lifecycle exclusion proof.
        val current = prepare(plan.sessionId)
        val command = files.guestCommand(current)
        val argv = listOf(manager.prootBinary.absolutePath, "-0", "--link2symlink", "--kill-on-exit",
            "-r", manager.rootfsDir.canonicalPath, "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${filesRoot.absolutePath}:/__minis_history", "-w", "/", "/bin/sh", "-c", command)
        val process = ProcessBuilder(argv).redirectErrorStream(true).apply {
            environment().clear()
            environment().putAll(mapOf("PATH" to "/bin:/usr/bin", "HOME" to "/",
                "PROOT_TMP_DIR" to PRootKernel.getProotTmpDir(context).absolutePath,
                "PROOT_L2S_DIR" to backing.absolutePath))
            if (PRootKernel.nativeLibDir.isNotEmpty()) environment()["LD_LIBRARY_PATH"] = PRootKernel.nativeLibDir
            if (PRootKernel.prootLoaderPath.isNotEmpty()) environment()["PROOT_LOADER"] = PRootKernel.prootLoaderPath
            if (PRootKernel.prootLoader32Path.isNotEmpty()) environment()["PROOT_LOADER_32"] = PRootKernel.prootLoader32Path
        }.start()
        // Bounded drain: never accumulate rm stderr (which could contain filenames).
        val drain = Thread({ runCatching { process.inputStream.use { input ->
            val buf = ByteArray(4096)
            while (input.read(buf) >= 0) { /* discard */ }
        } } }, "history-delete-drain").apply { isDaemon = true; start() }
        val finished = process.waitFor(60, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        drain.join(2_000)
        return finished && process.exitValue() == 0 && files.gone(current)
    }
}
