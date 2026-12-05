package com.rikkaminis.app.sandbox

import android.content.Context
import com.rikkaminis.app.data.storage.SessionHistoryFiles
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Removes one session's owned trees through a DEDICATED PRoot process.
 *
 * Why not the caller's shell: the caller is another chat session; running this
 * there would reuse that session's bind table, its mutex and a global
 * concurrency slot (self-deadlock / wrong session), and `ChatRepository`'s host
 * `Files.delete` never decrements PRoot's link2symlink reference count — the
 * backing file would survive as an orphan.
 *
 * So the launcher builds its own argv: explicit rootfs, `/dev`+`/proc`+`/sys`,
 * and ONE bind of `filesDir` at `/__minis_history`. `PROOT_L2S_DIR` is the same
 * directory the chat shells get, so an unlink of a faked hard link decrements
 * the same counted chain the guest created.
 *
 * Honesty: this shape has NOT been executed on a device in this task (PRoot
 * cannot run nested in the PRoot sandbox and no install was authorised). What
 * IS enforced is that an unusable launcher refuses the target BEFORE the DB
 * transaction ([healthy]), so the failure mode is "nothing deleted", never
 * "messages gone, files orphaned".
 */
class SessionHistoryFileDelegate(private val context: Context) {
    private val manager = RootfsManager.getInstance(context)
    private val filesRoot = context.filesDir.canonicalFile
    private val backing get() = File(manager.rootfsDir, ".l2s-backing").canonicalFile
    private val files get() = SessionHistoryFiles(filesRoot, backing)

    /**
     * Non-destructive preflight on the EXACT argv/env [delete] uses, run once
     * per request before any DB transaction. Proves the launcher executes here;
     * it does NOT prove a particular L2S unlink will.
     */
    fun healthy(): Boolean =
        runCatching { prepareProot() }.getOrDefault(false) && run("/bin/busybox true") == 0

    fun prepare(id: String): SessionHistoryFiles.Plan {
        prepareProot()
        return files.plan(id)
    }

    fun delete(plan: SessionHistoryFiles.Plan): Boolean {
        // Re-derived right before the mutation. This narrows ordinary I/O
        // changes only; the per-sid admission lease — not this scan — is the
        // lifecycle exclusion proof (see SessionHistoryGate).
        val current = prepare(plan.sessionId)
        return run(files.guestCommand(current)) == 0 && files.gone(current)
    }

    private fun prepareProot() {
        check(PRootKernel.isBooted) { "PRoot not booted" }
        check(manager.prootBinary.isFile && manager.prootBinary.canExecute()) { "PRoot binary unusable" }
        check(!Files.isSymbolicLink(manager.rootfsDir.toPath())) { "Rootfs is a link" }
        check(File(manager.rootfsDir, "bin/busybox").canRead()) { "Rootfs busybox unreadable" }
        check(backing.isDirectory && !Files.isSymbolicLink(backing.toPath())) { "L2S root unavailable" }
    }

    /** One dedicated PRoot run; returns the exit status, or -1 when it never ran/finished. */
    private fun run(shellCommand: String): Int {
        val argv = listOf(
            manager.prootBinary.absolutePath, "-0", "--link2symlink", "--kill-on-exit",
            "-r", manager.rootfsDir.canonicalPath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${filesRoot.absolutePath}:/__minis_history",
            "-w", "/", "/bin/sh", "-c", shellCommand,
        )
        val process = ProcessBuilder(argv).redirectErrorStream(true).apply {
            environment().clear()
            environment().putAll(
                mapOf(
                    "PATH" to "/bin:/usr/bin",
                    "HOME" to "/",
                    "PROOT_TMP_DIR" to PRootKernel.getProotTmpDir(context).absolutePath,
                    "PROOT_L2S_DIR" to backing.absolutePath,
                ),
            )
            if (PRootKernel.nativeLibDir.isNotEmpty()) environment()["LD_LIBRARY_PATH"] = PRootKernel.nativeLibDir
            if (PRootKernel.prootLoaderPath.isNotEmpty()) environment()["PROOT_LOADER"] = PRootKernel.prootLoaderPath
            if (PRootKernel.prootLoader32Path.isNotEmpty()) environment()["PROOT_LOADER_32"] = PRootKernel.prootLoader32Path
        }.start()
        // Bounded drain: stderr is merged into stdout and may quote filenames, so
        // it is discarded as it arrives instead of accumulated.
        val drain = Thread({
            runCatching {
                process.inputStream.use { input ->
                    val buf = ByteArray(4096)
                    while (input.read(buf) >= 0) { /* discard */ }
                }
            }
        }, "history-delete-drain").apply { isDaemon = true; start() }
        val finished = runCatching { process.waitFor(60, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!finished) {
            runCatching { process.destroyForcibly() }
            runCatching { process.waitFor(5, TimeUnit.SECONDS) }
        }
        runCatching { drain.join(2_000) }
        return if (!finished) -1 else runCatching { process.exitValue() }.getOrDefault(-1)
    }
}