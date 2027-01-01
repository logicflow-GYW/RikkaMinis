package com.rikkaminis.app.sandbox

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.diagnostics.MemorySpikeRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * A long-running PRoot shell process that persists across commands.
 * Agent commands are sent via stdin and output is captured using unique
 * end-of-command markers, similar to iOS ISHKernel.executeCommandAndWait.
 *
 * This ensures that environment variables, working directory, installed
 * packages, and running services all persist between commands within the
 * same session.
 */
/** Result of a single command executed in the persistent shell. */
data class CommandResult(
    val output: String,
    val exitCode: Int,
    val truncated: Boolean = false,
)

class PersistentShell(
    private val context: Context,
    private val sessionId: String,
    private val sessionBindMounts: Map<String, String>,  // linuxPath -> hostPath
) {

    companion object {
        private const val TAG = "PersistentShell"
        // [P2-proot-native-leak] Poll cadence for the in-command PRoot child
        // RSS monitor. Cheap /proc read; every poll catches a mid-run OOM at
        // this granularity and lets ExecutionCoordinator recycle pre-crash.
        private const val PROOT_MEM_POLL_MS = 1_000L

        /**
         * [WAVE-1118 R3-F01] How long the daemon reaper waits for the killed
         * process tree to actually disappear before calling it a survivor.
         *
         * 2 s, unchanged from the value the old (unobserved) wait used: SIGKILL
         * on a live tracer completes in milliseconds, so any process still
         * present after 2 s is D-state, ptrace-stopped, or reparented away from
         * us — waiting longer does not make it exit, it only delays the report.
         * It must NOT be shortened to "check faster": a single wait is cheaper
         * than polling, and the reaper is a daemon thread either way.
         */
        internal const val REAP_WAIT_MS = 2_000L

        // Hard cap on command output before truncation to guard against
        // runaway commands flooding the agent context window and app memory.
        // Mirrors RikkaHub's WorkspaceShellRunner.MAX_OUTPUT_CHARS, but
        // [feat/chat-tuning-panel-b] now user-tunable via
        // AgentRuntimeLimitsPrefs.shellOutputKb() (default 128 KB).
    }

    @Volatile
    private var process: Process? = null

    /** Kernel SO_PEERCRED identifies the tracer that owns native-offload sockets. */
    internal fun captureOffloadProcess(peerPid: Int): Any? {
        val captured = process ?: return null
        return captured.takeIf { it.isAlive && processPid(it) == peerPid }
    }
    internal val offloadProcessIdentity: Any? get() = process?.takeIf { it.isAlive }
    @Volatile internal var commandAgentRunId: String? = null

    @Volatile
    private var stdinWriter: BufferedWriter? = null

    /**
     * [audit-0917] Serializes raw writes to [stdinWriter]. A command write
     * ([executeCommand]) and an env broadcast ([applyEnvironment], e.g. a
     * proxy/TZ change) can run concurrently on Dispatchers.IO; interleaved
     * bytes at the PTY boundary would splice an `export` line into the middle
     * of a wrapped command body and corrupt it.
     */
    private val writerLock = Any()

    private val isStarting = AtomicBoolean(false)

    /** Pending command callback — only one command at a time. */
    @Volatile
    private var pendingCallback: CommandCallback? = null

    /**
     * [audit-1015 BUG-07] Staging slot for env broadcasts that land while a
     * command is mid-flight on this shell. Flushed — one atomic write under
     * [writerLock] — right before the next command body in [executeCommand].
     */
    private val pendingEnvironment = PendingEnvironmentUpdate()

    /**
     * [fix/audit-s4h3] True while a command is mid-flight on this shell
     * (callback pending). ExecutionCoordinator's idle recycler uses this to
     * avoid reaping a shell whose `lastActiveMs` is stale only because the
     * timestamp updates on command COMPLETION, not start.
     */
    val isBusy: Boolean
        get() = pendingCallback != null

    val isAlive: Boolean
        get() = process?.isAlive == true

    /**
     * [P2-app-native-oom] Number of commands executed on this shell instance.
     * Reset to 0 by [stop]. ExecutionCoordinator uses this to recycle the
     * shell after a dense tool-call sequence (e.g. 20+ git/shell commands
     * in 2.5 minutes) to prevent app-process native heap pressure from
     * accumulating past Scudo's limit.
     */
    @Volatile
    var commandCount: Int = 0
        private set

    /**
     * [shell-generation-scheduler] Monotonic shell generation. Incremented
     * by [stop] every time the process is torn down (recycle, idle sweep,
     * user cancel). An in-flight command snapshots the generation before it
     * starts and compares after it completes — if the shell was recycled
     * mid-command, the continuation's result came from a dead/restarted
     * tracer and is discarded (reported as -1 so the coordinator retries on
     * the fresh shell).
     */
    @Volatile
    var generation: Int = 0
        private set

    /**
     * [P2-proot-native-leak] Resident set size (MB) of the live PRoot child
     * process, read from /proc/<pid>/status VmRSS. This is the authoritative
     * signal for the PRoot tracer's native leak — NOT Debug.getNativeHeap-
     * AllocatedSize(), which reports the *app* process heap and never sees
     * the leaked memory held by the forked PRoot tracer (via the PTY master
     * fd). Returns 0 when no process is alive or the file is unreadable.
     */
    fun nativeRssMB(): Long {
        val proc = process ?: return 0L
        val pid = processPid(proc)
        if (pid <= 0) return 0L
        return try {
            val status = File("/proc/$pid/status").readText()
            val m = Regex("""VmRSS:\s+(\d+) kB""").find(status) ?: return 0L
            m.groupValues[1].toLongOrNull()?.let { it / 1024L } ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }

    /**
     * [fix/memory-hardening-stall] Snapshot of every process's
     * `(ppid, utime+stime)` from /proc. One scan serves both the CPU-progress
     * check and the "which processes belong to the command" walk.
     */
    private fun readAllProcStats(): Map<Int, ProcCpu> {
        val stats = HashMap<Int, ProcCpu>(256)
        try {
            File("/proc").listFiles()?.forEach { f ->
                val p = f.name.toIntOrNull() ?: return@forEach
                val text = try {
                    File(f, "stat").readText()
                } catch (_: Throwable) {
                    return@forEach
                }
                internalParseProcStat(text)?.let { stats[p] = it }
            }
        } catch (_: Throwable) {
            return emptyMap()
        }
        return stats
    }

    /**
     * [fix/memory-hardening-stall] Sum utime+stime (jiffies) over the live
     * PRoot tracer and every transitive descendant. PRoot's tracer performs
     * only the syscall half of a child's work — a busy child (compiler, grep
     * scan, checksum loop) burns its own CPU — so sampling the tracer alone
     * would read "no progress" on a perfectly healthy command and trip the
     * stall guard. Returns 0 when nothing can be read (caller treats 0 as
     * "unknown", which never counts as progress).
     */
    private fun sampleTreeCpuJiffies(): Long {
        val proc = process ?: return 0L
        val pid = processPid(proc)
        if (pid <= 0) return 0L
        return internalSumTreeCpuJiffies(pid, readAllProcStats())
    }

    /**
     * [fix/memory-hardening-stall] Stage-1 interrupt: send [signal] to the
     * command's own processes (the tracer's grandchildren and deeper), i.e. the
     * analogue of a terminal's Ctrl-C to the foreground process group. The
     * persistent shell survives. Returns how many processes were signalled.
     */
    private fun signalCommandProcesses(signal: Int): Int {
        val proc = process ?: return 0
        val pid = processPid(proc)
        if (pid <= 0) return 0
        val targets = internalDescendantPidsAtDepth(pid, readAllProcStats(), minDepth = 2)
        var sent = 0
        for (t in targets) {
            val ok = runCatching { android.os.Process.sendSignal(t, signal) }.isSuccess
            if (ok) sent++
        }
        return sent
    }

    /**
     * [P2-proot-native-leak] Resolve the PID of a [ProcessBuilder]-spawned
     * child process on Android. `java.lang.Process.pid()` (Java 9+) is NOT
     * on the Android compile classpath, so we read the private `pid` field
     * that every concrete Process impl keeps. Returns 0 if it can't be
     * resolved (caller then treats the shell as "no process to monitor").
     */
    private fun processPid(proc: Process): Int {
        return try {
            val f = proc.javaClass.declaredFields.firstOrNull { it.name == "pid" }
                ?: proc.javaClass.superclass?.declaredFields?.firstOrNull { it.name == "pid" }
            if (f == null) return 0
            f.isAccessible = true
            (f.get(proc) as? Number)?.toInt() ?: return 0
        } catch (_: Throwable) {
            0
        }
    }

    /**
     * [fix/memory-hardening-stall] Mutable state for the in-flight stall guard.
     * All fields are touched from the monitor coroutine only (plus the final
     * read on the command's own coroutine after it is joined), matching the
     * single-writer usage of [CommandCallback].
     */
    private class StallGuardState(var lastProgressMs: Long) {
        /**
         * [CommandCallback.totalCharsReceived] at the previous tick — GROWTH
         * means output progress.
         *
         * [meta-audit-1028 E3 / F-09] Deliberately NOT `output.length`: that
         * value freezes once the byte budget is exhausted, so a command still
         * streaming output past `shellOutputKb` was indistinguishable from a
         * silent one and got killed by the stall guard.
         */
        var lastReceivedChars: Long = 0L

        /** Tree CPU jiffies at the previous CPU sample. */
        var lastCpuJiffies: Long = -1L

        /** When the stage-1 SIGINT was sent (0 = not yet). */
        var intSentAtMs: Long = 0L

        /** Stage 2 ran: the shell was hard-killed and the result is a stall. */
        @Volatile
        var aborted: Boolean = false
    }

    private class CommandCallback(
        val marker: String,
        private val output: StringBuilder = StringBuilder(),
        /**
         * `(line, isPartial)` — [isPartial] means the line is the unterminated
         * tail of the current read chunk and must REPLACE the previous partial
         * in the display buffer instead of starting a new line. See
         * [splitDisplayLines] / [DisplayLineBuffer].
         */
        val lineCallback: ((String, Boolean) -> Unit)?,
        var onComplete: ((String, Int, Boolean) -> Unit)? = null,
        /** Unterminated tail carried across read chunks (see [feedLines]). */
        var pendingPartial: String = "",
        /**
         * Bounded protocol carry: an OSC `MinisOpenURL` marker split across
         * read chunks, captured BEFORE display truncation so an over-long row
         * cannot cut its payload. See [drainOscMarkers]; hard-capped by
         * [MAX_OSC_PROTOCOL_CARRY_CHARS].
         */
        var pendingOscCarry: String = "",
    ) {
        // [fix/crash-storm-double-resume] Completion can be signalled from
        // two threads racing each other: `stop()` (running on the memory-
        // monitor coroutine after it recycles the shell) and the reader
        // loop (PersistentShell-reader thread exiting after the process is
        // killed). Both used to call `onComplete` → `cont.resume` directly,
        // so when they raced the SAME continuation got resumed twice and the
        // process crashed with IllegalStateException: Already resumed.
        // `cont.isActive` is NOT a safe guard here — after one resume() it
        // turns false only after the suspension point is deregistered, which
        // happens asynchronously on the coroutine dispatcher, leaving a
        // window where a second resume still sees isActive==true. We use an
        // atomic compare-and-set so exactly one thread wins; the loser is a
        // benign no-op (the shell is gone, the command already reported).
        private val completeOnce = java.util.concurrent.atomic.AtomicBoolean(false)

        /**
         * [audit-1015 PERF-01] Incremental UTF-8 byte budget for [output].
         * Each chunk measures ONLY the incoming text; the old path recomputed
         * [TerminalSanitizer.utf8Length] over the whole buffer (as a
         * `toString()` copy) on every 4 KB read — O(N²) over a run's output.
         * The ceiling is read per append so a live `shellOutputKb` change
         * still applies mid-command, exactly as before.
         */
        private val outputLock = Any()
        val byteBudget = IncrementalUtf8Budget { AgentRuntimeLimitsPrefs.shellOutputKb() * 1024 }

        /** Whether any appended chunk was clipped or skipped. */
        val truncated: Boolean get() = synchronized(outputLock) { byteBudget.truncated }

        /**
         * [meta-audit-1028 E3 / F-09] Monotonic count of characters the reader
         * handed to this callback, INDEPENDENT of the output budget.
         *
         * [output]/[truncated] both stop moving once the command's cumulative
         * output reaches `shellOutputKb` — [internalTruncateOutputDetailed]
         * returns `appendedUtf8Bytes = 0` for every later chunk. The stall
         * guard used `output.length` as its progress signal, so a command that
         * kept streaming past the ceiling looked frozen: 180 s later it was
         * SIGINT'd (then SIGKILL'd) while the UI was still scrolling its output.
         * This counter advances for every delivered chunk, clipped or not, so
         * "bytes arrived from the child" stays observable after the capture
         * buffer is full.
         *
         * Atomic (not Int): written on the reader thread, read on the monitor
         * coroutine.
         */
        private val receivedChars = java.util.concurrent.atomic.AtomicLong(0L)

        val totalCharsReceived: Long get() = receivedChars.get()

        /**
         * Append one reader chunk to [output] (clipped to the byte budget) and
         * record it as received. Single entry point on purpose: the received
         * counter and the buffer must never disagree about what arrived.
         */
        fun appendOutput(text: String) {
            if (text.isEmpty()) return
            receivedChars.addAndGet(text.length.toLong())
            // [audit-1015 PERF-01] The byte accumulator lives in
            // [IncrementalUtf8Budget] (pure + JVM-tested) — each chunk measures
            // ONLY the incoming text, never a full recompute over [output].
            synchronized(outputLock) { byteBudget.appendTo(output, text) }
        }

        fun snapshotOutput(): String = synchronized(outputLock) {
            val captured = output.toString()
            if (byteBudget.truncated && com.rikkaminis.app.data.EnvVarPrivacyStore.isEnabled) {
                com.rikkaminis.app.data.EnvVarRedactor.hideTruncatedCaptureTail(captured)
            } else captured
        }

        /** Signal completion, but only the first caller wins. Returns whether
         *  THIS caller won (used by the stall guard: if the command completed on
         *  its own, the guard must not kill the shell out from under it). */
        fun finishOnce(output: String, exitCode: Int, truncated: Boolean): Boolean {
            if (completeOnce.compareAndSet(false, true)) {
                onComplete?.invoke(output, exitCode, truncated)
                return true
            }
            return false
        }
    }

    /**
     * Ensure the persistent shell process is running.
     * Idempotent — returns immediately if already alive.
     */
    suspend fun ensureStarted() {
        if (isAlive) return
        if (!isStarting.compareAndSet(false, true)) {
            // Another coroutine is already starting — wait for it
            while (isStarting.get() && !isAlive) {
                kotlinx.coroutines.delay(50)
            }
            return
        }

        try {
            withContext(Dispatchers.IO) { startProcess() }
        } finally {
            isStarting.set(false)
        }
    }

    private fun startProcess() {
        Log.i(TAG, "Starting persistent shell process")

        val rootfsManager = RootfsManager.getInstance(context)

        val cmd = mutableListOf<String>()
        cmd.add(rootfsManager.prootBinary.absolutePath)
        cmd.add("-0")
        // T141: see PRootKernel.buildProotCommand for rationale — translates
        // hardlinks to symlinks so apk install of binutils/gcc works.
        cmd.add("--link2symlink")
        cmd.add("-r")
        cmd.add(rootfsManager.rootfsDir.absolutePath)
        cmd.add("-b"); cmd.add("/dev")
        cmd.add("-b"); cmd.add("/proc")
        cmd.add("-b"); cmd.add("/sys")
        cmd.add("-w"); cmd.add("/root")

        // [P2-proot-resource-hygiene] Same --kill-on-exit as buildProotCommand:
        // guarantees the PRoot tracer exits when this persistent /bin/sh is
        // destroyForcibly'd (oversize recycle, idle recycle, session end). The
        // /bin/sh stays alive for the whole session so this does not shorten
        // the persistent shell's lifetime — it only ensures a clean exit of
        // the tracer (which otherwise leaks native memory at ~6GB scale).
        cmd.add("--kill-on-exit")

        // Apply this session's bind mounts (session-specific, not global)
        for ((linuxPath, hostPath) in sessionBindMounts) {
            cmd.add("-b")
            cmd.add("$hostPath:$linuxPath")
        }

        val handlers = OffloadHandlerCatalog.allHandlerNames
        if (handlers.isNotEmpty()) {
            cmd.add("--native-offload=${NativeOffloadServer.socketName}:${handlers.joinToString(",")}")
        }

        cmd.add("/bin/sh")

        val debugOffload = com.rikkaminis.app.BuildConfig.DEBUG

        val processBuilder = ProcessBuilder(cmd)
        // In debug builds we want proot's native_offload stderr logs in
        // logcat, not merged into shell stdout (which would break the
        // __MINIS_DONE__ marker detection). Release keeps the original
        // merged behavior so no stderr output is lost silently.
        processBuilder.redirectErrorStream(!debugOffload)

        val env = processBuilder.environment()
        env["PROOT_TMP_DIR"] = PRootKernel.getProotTmpDir(context).absolutePath
        // [fix/l2s-backed-dir-1115] Keep the files behind faked hard links
        // out of the guest directories -- see getL2sBackingDir().
        env["PROOT_L2S_DIR"] = PRootKernel.getL2sBackingDir(context).absolutePath
        // [feat/storage-budget-loop L0] TMPDIR/TMP must be a GUEST path.
        //
        // PROOT_TMP_DIR above is correct as a host path: proot itself runs on
        // the host and needs a real directory. TMPDIR is NOT — it is read by
        // the tools INSIDE the rootfs (python tempfile, mktemp, gcc, pip …).
        // Inherited from the app process it resolved to
        // `/data/user/0/<pkg>/cache`, which inside the rootfs happens to be a
        // real (empty, app-created) directory tree — so every temp-write landed
        // INSIDE `files/alpine-rootfs` as permanent junk instead of in the
        // swept guest /tmp. Measured 2026-10-27: 17,213 stale fixture dirs /
        // 3.26 GiB under `<rootfs>/data/user/0/<pkg>/cache`, i.e. ~25% of the
        // app's whole "user data" footprint, invisible to the /tmp sweeper.
        // The guest /tmp is tmpfs + age-swept (60 min, `.minis-keep` sentinel),
        // which is exactly the lifecycle temp files want.
        //
        // [meta-audit-1028 E3 / F-14] The two assignments themselves live at the
        // END of this function, after the `customEnvironment` merge — the
        // ordering is the whole point (a per-instance invariant must be the
        // final word), and the interactive PTY pins the same pair in
        // TerminalSession.buildTermuxEnv, which cannot inherit this one.
        if (PRootKernel.nativeLibDir.isNotEmpty()) {
            env["LD_LIBRARY_PATH"] = PRootKernel.nativeLibDir
        }
        if (PRootKernel.prootLoaderPath.isNotEmpty()) {
            env["PROOT_LOADER"] = PRootKernel.prootLoaderPath
        }
        if (PRootKernel.prootLoader32Path.isNotEmpty()) {
            env["PROOT_LOADER_32"] = PRootKernel.prootLoader32Path
        }
        env["TERM"] = "dumb"
        env["PS1"] = ""  // Suppress prompt to avoid polluting output
        // Timezone: customEnvironment["TZ"] is seeded at PRootKernel.boot(),
        // but refresh it here in case the system timezone changed between boot
        // and now.
        env["TZ"] = PRootKernel.posixTz()
        if (debugOffload) env["MINIS_NOFF_DEBUG"] = "1"
        for ((key, value) in PRootKernel.customEnvironment) {
            env[key] = value
        }

        // [T340] forward the chat session id to native_offload handlers via
        // proot env. NativeOffloadServer reads this off `request.env` and
        // hands it to OffloadPermissionManager so ASK_ONCE grants/denials
        // are scoped per chat session, not globally.
        //
        // [meta-audit-1028 E3 / F-14] Set AFTER the process-global
        // [PRootKernel.customEnvironment] merge: "last write wins" is the
        // convention the other PRoot entry points already document (see
        // TerminalSession.buildTermuxEnv: the session id is applied last so a
        // process-global map can never point two sessions at one chat). The
        // same ordering argument is why the guest-tmp pin below is here too —
        // a per-instance invariant must be the final word, not the first.
        env["MINIS_CHAT_SESSION_ID"] = sessionId

        // [F-14] Guest temp dir, applied LAST: `TMPDIR`/`TMP` are read by the
        // tools INSIDE the rootfs (python tempfile, mktemp, gcc, pip …) and must
        // therefore be a GUEST path. Inherited from the app process they point
        // at `/data/user/0/<pkg>/cache`, which inside the rootfs is a real,
        // unswept directory tree — measured 2026-10-27 as 17 213 stale fixture
        // dirs / 3.26 GiB under `<rootfs>/data/user/0/<pkg>/cache`, ~25 % of the
        // app's user-data footprint and invisible to the guest /tmp sweeper.
        // Sitting after the [PRootKernel.customEnvironment] merge makes the
        // invariant the final word: a process-global `TMPDIR` added there later
        // cannot silently re-point guest temp writes at a host path.
        //
        // [meta-audit-1028 E3 / F-14] The interactive PTY pins the SAME pair in
        // TerminalSession.buildTermuxEnv (it cannot inherit this one — Termux
        // execs with an explicit env array). Both must stay in sync; the
        // remaining PRoot entry points (RootfsManager's host-side `apk`
        // children, the deprecated ShellExecutor) are registered as residuals
        // rather than changed here.
        env["TMPDIR"] = "/tmp"
        env["TMP"] = "/tmp"

        val p = processBuilder.start()
        process = p
        stdinWriter = BufferedWriter(OutputStreamWriter(p.outputStream, StandardCharsets.UTF_8))

        // Start background reader thread
        Thread({
            readLoop(p)
        }, "PersistentShell-reader").apply {
            isDaemon = true
            start()
        }

        // In debug, drain stderr separately into logcat.
        if (debugOffload) {
            Thread({
                val br = p.errorStream.bufferedReader(StandardCharsets.UTF_8)
                try {
                    for (line in br.lineSequence()) Log.d("PRootStderr",
                        com.rikkaminis.app.data.EnvVarRedactor.redactForDiagnostics(line).text)
                } catch (_: Exception) {}
            }, "PersistentShell-stderr").apply {
                isDaemon = true
                start()
            }
        }

        // Wait briefly for shell to initialize
        try {
            Thread.sleep(200)
        } catch (_: InterruptedException) {}

        Log.i(TAG, "Persistent shell started")
    }

    private fun readLoop(p: Process) {
        // [fix/marker-chunk-boundary] Cross-chunk tail buffer. A single
        // read() can split the __MINIS_DONE_ marker across two chunks;
        // the old per-chunk indexOf never sees a split marker, so the
        // command hung until the 600s timeout. Keep the trailing
        // (markerPattern.length - 1) chars of unmatched output and
        // re-scan them combined with the next chunk.
        var tail: String = ""
        try {
            // [verify-1015 BUG-01] Decode through a Reader, NOT
            // `String(bytes, 0, n, UTF_8)` per chunk. The chunked form decodes
            // every read() independently, so a multi-byte character that
            // straddles a read boundary becomes TWO U+FFFD — and this is not a
            // rare edge: 4096 % 3 == 1, so for 3-byte CJK text the alignment
            // advances one byte per read and EVERY boundary splits a character.
            // Reproduced on-device 2026-10-15: 12 KB of Chinese written by a
            // shell command came back with `中文测试中���测试`, i.e. the agent's
            // own file/log reading path was corrupted, not just the terminal UI.
            // InputStreamReader carries the decoder's leftover bytes across
            // reads, so a split character is reassembled instead of mangled.
            // Buffer is 4096 chars now (was 4096 bytes) — both far exceed the
            // marker length, and the tail window below is unchanged.
            val buffer = CharArray(4096)
            val reader = InputStreamReader(p.inputStream, StandardCharsets.UTF_8)
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                val text = String(buffer, 0, n)

                // [audit-0917] Only the CURRENT process's reader may consume
                // output: stop() + restart leaves this thread draining a dead
                // PTY, and its late bytes would otherwise be scanned into the
                // new shell's pending command (marker mismatch → wrong result).
                if (process !== p) break

                val cb = pendingCallback
                if (cb != null) {
                    val scan = internalScanMarker(tail, text, cb.marker)
                    cb.appendOutput(scan.beforeMarker)
                    if (cb.lineCallback != null) {
                        feedLines(scan.beforeMarker, cb)
                    }
                    if (scan.hit) {
                        // Signal completion with truncated flag
                        cb.finishOnce(cb.snapshotOutput(), scan.exitCode, cb.truncated)
                        pendingCallback = null
                        tail = ""
                    } else {
                        // Keep the trailing window — the marker (or its
                        // start, or an `_EXIT_<n>__` split by the chunk
                        // boundary — [fix/da1017-marker-boundary]) may be
                        // split across this chunk boundary.
                        tail = scan.keptTail
                    }
                } else {
                    // No pending callback — discard (shell prompt noise) and
                    // reset the tail so no stale bytes leak into the next cmd.
                    tail = ""
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Reader loop ended: ${e.message}")
        }

        // Process exited
        val cb = pendingCallback
        if (cb != null) {
            // EOF with no marker means the shell died — flush any withheld
            // tail (potential split-marker prefix) so the last bytes of the
            // command output aren't lost.
            if (tail.isNotEmpty()) cb.appendOutput(tail)
            cb.finishOnce(cb.snapshotOutput(), -1, cb.truncated)
            pendingCallback = null
        }

        // [audit-0917] Guard against the stop()-then-restart race: if `process`
        // no longer points at OUR process, a newer shell already took over the
        // fields — nulling them here would strip the live shell's writer and
        // make the next executeCommand report "[Shell not running]" against a
        // perfectly healthy process.
        if (process === p) {
            process = null
            stdinWriter = null
            Log.i(TAG, "Persistent shell process exited")
        } else {
            Log.d(TAG, "Reader loop for a superseded process ended")
        }
    }

    /**
     * Feed one raw output chunk to the display callback, split into lines.
     *
     * A read chunk can end in the middle of a line — [internalScanMarker]
     * withholds the trailing `markerPattern.length - 1` characters of every
     * chunk so a marker split across reads is still found, which guarantees the
     * fed text stops mid-line. The unterminated tail is therefore carried in
     * [CommandCallback.pendingPartial] and reported with `isPartial = true`;
     * the display layer replaces it when its completed form arrives instead of
     * starting a new line. Emitting it as a complete line (the old behaviour)
     * injected a phantom line break at every chunk boundary.
     */
    private fun feedLines(text: String, cb: CommandCallback) {
        if (text.isEmpty()) return
        val callback = cb.lineCallback ?: return
        // Protocol first: capture OSC MinisOpenURL payloads from the RAW chunk,
        // before display truncation can cut a marker that sits in the middle of
        // an over-long row. Complete markers are replayed as marker-only lines
        // through the same callback (which offers the URL and drops the line);
        // the visible text fed to the display path has them removed, so a
        // marker is never offered twice and no raw escape reaches a Text.
        val osc = drainOscMarkers(cb.pendingOscCarry, text)
        cb.pendingOscCarry = osc.carry
        for (url in osc.urls) callback(OSC_MINIS_OPEN_URL_START + url + "\u0007", false)
        val chunk = splitDisplayLines(cb.pendingPartial, osc.visible)
        cb.pendingPartial = chunk.pendingPartial
        for (line in chunk.complete) {
            val cleaned = line.replace("\r", "")
            if (cleaned.isNotEmpty()) callback(cleaned, false)
        }
        // Live tail: still pushed for real-time updates, but flagged partial so
        // the consumer overwrites the previous fragment rather than appending.
        val partial = chunk.pendingPartial.replace("\r", "")
        if (partial.isNotEmpty()) callback(partial, true)
    }

    /**
     * Append [text] to [output], capping at [maxBytes] UTF-8 bytes. Returns
     * `true` when truncation occurred (the append was clipped or skipped
     * entirely). Delegates to the top-level [internalTruncateOutput] for JVM
     * testability.
     *
     * [audit-0919 F-215] The ceiling comes from the user's `shellOutputKb`
     * knob (KB → bytes) and is enforced in BYTES — the same unit the knob is
     * named in and the same one [TerminalSanitizer.truncateIfNeeded] applies
     * afterwards. Counting `String.length` here made a 128 KB setting hold
     * 384 KB of CJK.
     */
    /**
     * Execute a command in the persistent shell and wait for completion.
     *
     * The command body runs inside an isolated subshell with a unique
     * completion marker (see [internalBuildShellCommand]):
     *   ( <command> ); echo "__MINIS_DONE_{marker}_EXIT_$?__"
     *
     * @return Pair of (output, exitCode)
     */
    suspend fun executeCommand(
        command: String,
        // [feat/chat-tuning-panel-b] Default is user-tunable (60..1800 s).
        timeout: Long = AgentRuntimeLimitsPrefs.shellTimeoutSec() * 1000L,
        /** `(line, isPartial)` — see [CommandCallback.lineCallback]. */
        lineCallback: ((String, Boolean) -> Unit)? = null,
        memoryMonitor: ((Long) -> Unit)? = null,
        /**
         * [fix/memory-hardening-stall] Abort the command when it shows no
         * progress (no output AND no CPU in its process tree) for this long.
         * <= 0 disables the guard. See [stallNoProgressMs].
         */
        stallAfterMs: Long = stallNoProgressMs(),
    ): CommandResult {
        ensureStarted()

        val writer = stdinWriter
        if (writer == null || !isAlive) {
            return CommandResult("[Shell not running]", -1)
        }

        // [P2-app-native-oom] Track command count for dense-call recycling.
        commandCount++
        // [shell-generation-scheduler] Snapshot the shell generation so a
        // mid-command recycle (memory monitor, idle sweep, user cancel) can
        // be detected — the continuation's result then belongs to a dead
        // tracer and must not be trusted.
        val genAtStart = generation

        val marker = UUID.randomUUID().toString().take(8)

        // [T-termux-terminal-engine] Pass command via heredoc with a quoted
        // delimiter so the shell performs ZERO expansion on the command body.
        // Single quotes, double quotes, backslashes, dollar signs, backticks
        // all pass through literally — no escape nesting, no quoting hell.
        // [fix/sweep1014-shell] The wrapping itself (subshell isolation +
        // EXIT-trap cwd persistence) lives in the pure function
        // [internalBuildShellCommand] so it is JVM-testable.
        val wrappedCommand = internalBuildShellCommand(command, marker)

        return withContext(Dispatchers.IO) {
            val cb = CommandCallback(marker = marker, lineCallback = lineCallback)
            // [fix/memory-hardening-stall] Stall-guard state. `lastProgressMs`
            // advances on ANY output or process-tree CPU movement; a command
            // that does neither for [stallAfterMs] gets SIGINT, then a hard kill.
            val stall = StallGuardState(lastProgressMs = SystemClock.elapsedRealtime())
            // [P2-proot-native-leak] In-flight memory monitor: poll the real
            // PRoot child RSS while the command runs and surface it to the
            // coordinator so a crossing of the high-water mark can recycle
            // the shell BEFORE the child OOMs. Cheap — a /proc read per tick.
            // [fix/memory-hardening-stall] The same loop also runs the stall
            // guard, so a hung command is torn down at the process level
            // instead of holding the agent's turn until the 900s timeout.
            val watchEnabled = memoryMonitor != null || stallAfterMs > 0L
            val monitorJob = if (watchEnabled) {
                launch {
                    var tick = 0L
                    while (isActive) {
                        delay(PROOT_MEM_POLL_MS)
                        tick++
                        val now = SystemClock.elapsedRealtime()
                        if (memoryMonitor != null) {
                            val rss = nativeRssMB()
                            if (rss > 0L) memoryMonitor(rss)
                        }
                        if (stallAfterMs <= 0L || stall.aborted) continue
                        // The command already completed on its own (readLoop
                        // cleared the pending callback) — never signal or kill a
                        // shell that is simply between commands.
                        if (pendingCallback !== cb) continue
                        // Output progress: the callback counts EVERY chunk the
                        // reader delivered (including partials, including
                        // chunks the byte budget clipped), so growth here means
                        // bytes really arrived — see [CommandCallback.totalCharsReceived]
                        // for why `output.length` could not be used ([F-09]).
                        val received = cb.totalCharsReceived
                        if (received != stall.lastReceivedChars) {
                            stall.lastReceivedChars = received
                            stall.lastProgressMs = now
                        }
                        // CPU progress, sampled less often (the scan is the
                        // expensive half; a /proc read per second is not).
                        if (tick % STALL_CPU_POLL_EVERY_TICKS == 0L) {
                            val cpu = sampleTreeCpuJiffies()
                            if (cpu > stall.lastCpuJiffies) {
                                stall.lastCpuJiffies = cpu
                                stall.lastProgressMs = now
                            }
                        }
                        if (!internalIsStalled(now, stall.lastProgressMs, stallAfterMs)) continue

                        // Stage 1 — SIGINT the command's own processes (the
                        // tracer's grandchildren and below), which is what a
                        // terminal's Ctrl-C does to the foreground process
                        // group: the command dies, the persistent shell (and its
                        // cwd/env) survives, and the wrapped command's trailing
                        // `RET=$?; echo __MINIS_DONE__` still runs.
                        if (stall.intSentAtMs == 0L) {
                            stall.intSentAtMs = now
                            val signalled = runCatching { signalCommandProcesses(SIGNAL_INT) }
                                .getOrDefault(0)
                            Log.w(
                                TAG,
                                "[$sessionId] command stalled: no output/CPU for ${stallAfterMs}ms " +
                                    "— SIGINT sent to $signalled command process(es)"
                            )
                            MemorySpikeRecorder.onEvent(
                                "stall:sigint",
                                "session=$sessionId idle=${now - stall.lastProgressMs}ms targets=$signalled"
                            )
                            continue
                        }
                        // Stage 2 — it ignored SIGINT. Kill at the process level:
                        // SIGKILL the PRoot tracer (--kill-on-exit takes the whole
                        // tree with it) and report a distinct exit code.
                        if (now - stall.intSentAtMs < STALL_INT_GRACE_MS) continue
                        Log.w(TAG, "[$sessionId] command ignored SIGINT for ${STALL_INT_GRACE_MS}ms — killing shell")
                        MemorySpikeRecorder.onEvent(
                            "stall:kill",
                            "session=$sessionId idle=${now - stall.lastProgressMs}ms"
                        )
                        // Only claim the result (and tear the shell down) if we
                        // actually won the completion race — if the command
                        // finished in this same tick, its own result stands and
                        // the shell stays alive.
                        val won = cb.finishOnce(
                            cb.snapshotOutput() + stallMessage(stallAfterMs),
                            STALL_EXIT_CODE,
                            cb.truncated,
                        )
                        stall.aborted = won
                        if (won) {
                            stop()
                            break
                        }
                    }
                }
            } else null

            val result: CommandResult? = withTimeoutOrNull(timeout) {
                suspendCancellableCoroutine { cont ->
                    cb.onComplete = { output, exitCode, truncated ->
                        if (cont.isActive) {
                            cont.resume(CommandResult(output, exitCode, truncated))
                        }
                    }
                    pendingCallback = cb

                    cont.invokeOnCancellation { cause ->
                        // [fix/memory-hardening-stall] A cancelled command used
                        // to be left RUNNING inside the PTY (only the callback
                        // was nulled), so an interrupted long-running tool kept
                        // burning CPU and its late output polluted the next
                        // command on this shell. Tear the tracer down instead —
                        // the same teardown the timeout path already uses.
                        pendingCallback = null
                        // The timeout path cancels this same continuation: it
                        // must keep its own semantics (return 124 and let the
                        // coordinator reclaim the shell), otherwise a timeout
                        // would masquerade as "shell died" and be auto-retried.
                        if (cause !is kotlinx.coroutines.TimeoutCancellationException) {
                            runCatching { stop() }
                        }
                    }

                    try {
                        // [audit-0917] Under writerLock: see its KDoc — an env
                        // broadcast must not interleave with the command body.
                        synchronized(writerLock) {
                            // [audit-1015 BUG-07] Flush any env update staged
                            // while the PREVIOUS command was mid-flight, BEFORE
                            // the new command body: the shell is back at top
                            // level here, so top-level `export` lines are safe
                            // (a mid-flight write would be read by the running
                            // child as stdin). One atomic write, then the body.
                            val stagedScript = internalBuildEnvironmentScript(pendingEnvironment.drain())
                            if (stagedScript.isNotEmpty()) {
                                writer.write(stagedScript)
                                writer.flush()
                            }
                            writer.write(wrappedCommand)
                            writer.flush()
                        }
                    } catch (e: Exception) {
                        pendingCallback = null
                        if (cont.isActive) {
                            cont.resume(CommandResult("[Write error: ${e.message}]", -1))
                        }
                    }
                }
            }

            monitorJob?.cancel()

            // [fix/memory-hardening-stall] Report the stall BEFORE the
            // generation check below: the guard's `stop()` bumps the generation,
            // and letting that turn the result into a generic -1 would send the
            // coordinator into an automatic retry of the very command that hung.
            if (stall.aborted) {
                return@withContext CommandResult(
                    result?.output ?: stallMessage(stallAfterMs),
                    STALL_EXIT_CODE,
                    result?.truncated ?: false,
                )
            }

            // [shell-generation-scheduler] The shell was recycled while this
            // command was in flight (memory-monitor recycle, idle sweep, user
            // cancel). Its output came from a dead tracer — report the death
            // (exitCode -1) so the coordinator's retry logic rebuilds the
            // shell and re-runs instead of trusting stale output.
            if (genAtStart != generation) {
                return@withContext CommandResult(
                    result?.output.orEmpty(),
                    -1,
                    result?.truncated ?: false,
                )
            }

            if (result == null) {
                // Timeout — cancel pending, but don't kill the shell
                pendingCallback = null
                // [meta-audit-1028 E3 / F-10] Keep what the command already
                // printed. This branch used to return the bare notice, so a
                // build/log command that hung after dumping its last 50 lines
                // came back as ONE line: the user (and the model) lost every
                // clue about where it stopped. The stall branch above has
                // always appended its notice to the captured output; a timeout
                // is the same situation (we simply stopped waiting, the PTY
                // produced no completion marker).
                CommandResult(
                    internalTimeoutOutput(cb.snapshotOutput(), timeout),
                    TIMEOUT_EXIT_CODE,
                    cb.truncated,
                )
            } else if (stall.intSentAtMs != 0L && stallAfterMs > 0L && result.exitCode != STALL_EXIT_CODE) {
                // Stage 1 succeeded: the SIGINT killed the command and the wrapped
                // trailing lines produced a normal completion. Tell the agent why
                // its command came back interrupted.
                result.copy(output = result.output + stallMessage(stallAfterMs))
            } else {
                result
            }
        }
    }

    /**
     * Apply environment variables to the running shell.
     *
     * The shell is long-lived and reused across commands, so a stale `export`
     * from a previous turn lingers until something overwrites it. Caller can
     * supply [previousKeys] — the set of variable names injected on the prior
     * call — so any name absent from the new [envVars] is `unset` first. That
     * gives whole-snapshot semantics matching the per-command isolation iOS
     * gets for free with one `/bin/sh` process per command.
     *
     * Empty default for [previousKeys] preserves the original behaviour for
     * system broadcasts (TZ, proxy) that are only meant to overlay specific
     * keys, never wipe the user's env-var snapshot.
     */
    suspend fun applyEnvironment(
        envVars: Map<String, String>,
        previousKeys: Set<String> = emptySet(),
    ) {
        if (!isAlive) return
        val writer = stdinWriter ?: return
        withContext(Dispatchers.IO) {
            try {
                // [audit-0917] One atomic block: the unset+export sequence must
                // reach the PTY intact (see writerLock), otherwise a half-applied
                // snapshot can leave the shell with a mix of old and new vars.
                // [audit-1015 BUG-07] A broadcast that lands while a command is
                // mid-flight (pendingCallback != null) used to write top-level
                // `export` lines into the PTY input stream BENEATH the running
                // command: the foreground child read them as its own stdin and
                // the PTY ECHOed them into the command's captured output. Stage
                // instead — executeCommand flushes the staged update right
                // before the next command body, when the shell is back at top
                // level.
                synchronized(writerLock) {
                    if (pendingCallback != null) {
                        pendingEnvironment.merge(envVars, previousKeys)
                        Log.i(TAG, "Command in flight — staged env broadcast (${envVars.size} key(s)) for the next command")
                    } else {
                        val entries = LinkedHashMap<String, String?>()
                        for (key in previousKeys - envVars.keys) entries[key] = null
                        for ((key, value) in envVars) entries[key] = value
                        writer.write(internalBuildEnvironmentScript(entries))
                        writer.flush()
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to apply env vars: ${e.message}")
            }
        }
    }

    /**
     * Stop the persistent shell.
     */
    fun stop() {
        generation++
        val proc = process
        val writer = stdinWriter
        process = null
        stdinWriter = null
        if (proc != null) {
            // Keep stdin open until the owned tree has been snapshotted and
            // signalled: EOF could let the shell exit and reparent its children.
            val rootPid = processPid(proc)
            val processSnapshot = if (runCatching { proc.isAlive }.getOrDefault(false)) {
                readAllProcStats()
            } else emptyMap()
            val signalled = internalKillProcessTree(
                rootPid = rootPid,
                procs = processSnapshot,
                currentProcess = { pid ->
                    runCatching { internalParseProcStat(File("/proc/$pid/stat").readText()) }.getOrNull()
                },
                rootIsAlive = { proc.isAlive },
            ) { pid -> android.os.Process.sendSignal(pid, android.os.Process.SIGNAL_KILL) }
            Log.i(TAG, "Stopping shell pid=$rootPid with explicit SIGKILL (targets=$signalled)")
            // [P2-pipe-leak] Close the captured generation's streams only.
            try { writer?.close() } catch (_: Exception) {}
            try { proc.inputStream.close() } catch (_: Exception) {}
            try { proc.outputStream.close() } catch (_: Exception) {}
            try { proc.errorStream.close() } catch (_: Exception) {}
            // Keep Java's teardown as a fallback, not the source of the kill
            // guarantee: it emitted SIGTERM on the verified Android runtime.
            // Preserve [fix/stop-lag]: never wait for exit on the UI thread;
            // the daemon reaper below owns the bounded wait.
            runCatching { proc.destroyForcibly() }
            val reaper = Thread({
                // [WAVE-1118 R3-F01] This wait used to be a bare statement whose
                // boolean was thrown away: the reaper could time out with the
                // tracer (or a D-state child) still resident and NOTHING said so,
                // while `isAlive` had already been forced false by
                // `process = null` above. That is an open EFFECT edge — the loop
                // acted, never read the result back. Now the outcome is measured
                // and, when the tree outlived SIGKILL + the wait, it is logged
                // with the pid so a leaked tracer is attributable.
                val gone = internalAwaitProcessGone(proc, REAP_WAIT_MS)
                if (!gone) {
                    Log.e(
                        TAG,
                        "Shell pid=$rootPid survived SIGKILL + ${REAP_WAIT_MS}ms " +
                            "(D-state child, ptrace-stopped tracer or reparented tree) — " +
                            "shell reported stopped while the process is still resident",
                    )
                }
            }, "PersistentShell-reaper")
            reaper.isDaemon = true
            reaper.start()
        } else {
            try { writer?.close() } catch (_: Exception) {}
        }
        pendingCallback?.let {
            it.finishOnce(it.snapshotOutput(), -1, it.truncated)
        }
        pendingCallback = null
        commandCount = 0
        Log.i(TAG, "Persistent shell stopped")
    }
}

/**
 * [WAVE-1118 R3-F01] True when [proc] is CONFIRMED gone within [timeoutMs].
 *
 * `Process.waitFor(timeout, unit)` answers "did it terminate inside the window";
 * `isAlive` then confirms the process object is not still considered live (a
 * process that exited between the two reads is still gone). Either signal alone
 * is weaker than the pair: `waitFor` returning true is the only way to learn
 * "it exited", and a reactor that is zombie-but-present inside Android's
 * process table still reports `isAlive == true`.
 *
 * Extracted so the reaper's EFFECT edge is testable with a fake [Process]
 * (`stop()` itself needs a Context and a live PRoot tree): the defect was a bare
 * `waitFor(...)` whose boolean nobody read, and a test can only pin "the answer
 * is consumed" if the answer is a value here.
 */
internal fun internalAwaitProcessGone(proc: java.lang.Process, timeoutMs: Long): Boolean {
    val exited = runCatching {
        proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }.getOrDefault(false)
    if (!exited) return false
    return !runCatching { proc.isAlive }.getOrDefault(false)
}

/**
 * Pure function: build the `unset`/`export` lines for an environment update.
 * A `null` value means `unset [key]`. Values containing single quotes are
 * escaped with the POSIX end-quote idiom (`'` → `'\''`), byte-identical to
 * the format the direct broadcast path has always written.
 *
 * [audit-1015 BUG-07] Shared by the direct broadcast path
 * ([PersistentShell.applyEnvironment]) and the staged update drained before
 * the next command body — one format for both, so a staged flush is
 * indistinguishable from an immediate apply.
 *
 * Extracted as a top-level function so both paths and their tests are
 * JVM-testable without loading [PersistentShell].
 */
internal fun internalBuildEnvironmentScript(entries: Map<String, String?>): String = buildString {
    for ((key, value) in entries) {
        if (value == null) {
            append("unset $key\n")
        } else {
            append("export $key='")
            append(internalPosixSingleQuote(value))
            append("'\n")
        }
    }
}

/**
 * [meta-audit-1028 E3 / F-13] The POSIX single-quote idiom, as ONE function.
 *
 * Inside `'…'` every byte is literal, so the only character that can end the
 * string early is `'` itself; closing the quote, emitting an escaped quote and
 * re-opening (`'\''`) is the portable escape. Extracted because there are now
 * two writers of `export KEY='…'` — this file (agent shell, `\n`-terminated)
 * and [TerminalSession] (interactive PTY, `\r`-terminated). Their line
 * endings differ by contract, their quoting must not.
 */
internal fun internalPosixSingleQuote(value: String): String = value.replace("'", "'\\''")

/**
 * [meta-audit-1028 E3 / F-10] Text for a timed-out command: everything the
 * command printed, then the timeout notice as its own final line.
 *
 * The notice stays byte-identical to the historical single-line result when no
 * output was captured, so callers that recognise the timeout by its text (the
 * coordinator deliberately adds no `(exit code: N)` trailer for 124) keep
 * working; when there IS captured output the notice is appended rather than
 * substituted, which is the whole point of the fix.
 *
 * Pure + JVM-testable.
 */
internal fun internalTimeoutOutput(captured: String, timeoutMs: Long): String {
    val notice = "[Command timed out after ${timeoutMs / 1000}s]"
    if (captured.isEmpty()) return notice
    return if (captured.endsWith("\n")) captured + notice else captured + "\n" + notice
}

/**
 * [audit-1015 BUG-07] Staging slot for environment broadcasts that land while
 * a command is mid-flight on the shell. A broadcast must NOT write top-level
 * `export` lines into the PTY while a foreground child owns stdin — the child
 * reads them as its own input and the PTY echoes them into the command's
 * captured output. Staged updates merge PER KEY (a later broadcast overrides
 * an earlier one for the same key; a `null` entry means `unset` — per-key
 * last-write-wins is exactly the sequential-application semantics) and are
 * drained in one atomic [internalBuildEnvironmentScript] write right before
 * the next command body, when the shell is back at top level.
 *
 * Pure + JVM-testable (no Android dependencies).
 */
internal class PendingEnvironmentUpdate {
    private val pending = LinkedHashMap<String, String?>()

    /** Merge [envVars] (with [previousKeys] unsets) into the staged update. */
    @Synchronized
    fun merge(envVars: Map<String, String>, previousKeys: Set<String>) {
        for (key in previousKeys - envVars.keys) pending[key] = null
        for ((key, value) in envVars) pending[key] = value
    }

    /** Remove and return all staged entries (key -> value; null = unset). */
    @Synchronized
    fun drain(): Map<String, String?> {
        if (pending.isEmpty()) return emptyMap()
        val out = LinkedHashMap(pending)
        pending.clear()
        return out
    }

    /** Whether any update is currently staged. */
    @Synchronized
    fun isEmpty(): Boolean = pending.isEmpty()
}

/**
 * Pure function: build the command line sent to the persistent shell's stdin
 * for [command], using [marker] for the completion marker.
 *
 * Shape (validated against BusyBox ash, see sweep-1014 FIX-1):
 * ```
 * __MINIS_CWD='/tmp/.minis_cwd_{marker}'
 * ( trap 'pwd > "$__MINIS_CWD"' EXIT
 * eval "$(cat <<'ENDOFMINISCMD_{marker}'
 * {command}
 * ENDOFMINISCMD_{marker}
 * )" )
 * RET=$?
 * set +e
 * [ -f "$__MINIS_CWD" ] && cd "$(cat "$__MINIS_CWD")" 2>/dev/null
 * rm -f "$__MINIS_CWD"
 * echo "__MINIS_DONE_{marker}_EXIT_${RET}__"
 * ```
 *
 * [fix/sweep1014-shell] The body runs inside a SUBSHELL. `eval` is a POSIX
 * Special Built-in, so a body that calls `exit`, hits a syntax error, or arms
 * `set -e` used to kill the WHOLE persistent shell at top level — the marker
 * echo never ran, and ExecutionCoordinator misread the dead shell as
 * "OOM/后台被杀" and auto-retried the command (non-idempotent side effects ×2).
 * The subshell contains all three failure modes; the parent's `RET=$?` /
 * `set +e` / marker lines are always reached.
 *
 * [fix/sweep1014-shell] Because a subshell would also contain `cd`, the
 * EXIT trap records the body's final working directory to a marker-named
 * file and the parent `cd`s back into it — preserving the cross-command cwd
 * persistence that top-level execution used to provide for free. If the
 * subshell is killed before the trap runs (SIGKILL/OOM), the file is absent
 * and the parent keeps its current cwd — matching the "shell died and was
 * recycled" semantics. A body that installs its own EXIT trap replaces ours
 * and cwd persistence falls back the same way.
 *
 * The env broadcast ([PersistentShell.applyEnvironment]) writes top-level
 * `export` lines directly and does NOT go through this wrapper — exports must
 * persist in the parent shell, a subshell's would be discarded.
 */
internal fun internalBuildShellCommand(command: String, marker: String): String {
    val heredocDelimiter = "ENDOFMINISCMD_${marker}"
    val cwdFile = "/tmp/.minis_cwd_${marker}"
    return buildString {
        append("__MINIS_CWD='$cwdFile'\n")
        append("( trap 'pwd > \"\$__MINIS_CWD\"' EXIT\n")
        append("eval \"\$(cat <<'$heredocDelimiter'\n")
        append(command)
        if (!command.endsWith('\n')) append('\n')
        append("$heredocDelimiter\n")
        append(")\" )\n")
        append("RET=\$?\n")
        append("set +e\n")
        append("[ -f \"\$__MINIS_CWD\" ] && cd \"\$(cat \"\$__MINIS_CWD\")\" 2>/dev/null\n")
        append("rm -f \"\$__MINIS_CWD\"\n")
        append("echo \"__MINIS_DONE_${marker}_EXIT_\${RET}__\"\n")
    }
}

/**
 * Pure function: parse the exit code from a `__MINIS_DONE_{marker}_EXIT_{code}__`
 * marker string. Returns -1 when no valid code is found.
 *
 * Extracted as a top-level function so it can be JVM-tested without loading
 * [PersistentShell] (which depends on `android.content.Context`).
 */
internal fun internalParseMinisExitCode(text: String, marker: String): Int {
    val regex = Regex("__MINIS_DONE_${Regex.escape(marker)}_EXIT_(\\d+)__")
    val match = regex.find(text)
    return match?.groupValues?.get(1)?.toIntOrNull() ?: -1
}

/**
 * Pure function: append [text] to [output], capping at [maxChars]. Returns
 * `true` when truncation occurred (the append was clipped or skipped entirely).
 * The process should continue reading (to avoid pipe back-pressure), but no
 * further text is accumulated.
 *
 * Extracted as a top-level function so it can be JVM-tested without loading
 * [PersistentShell] (which depends on `android.content.Context`).
 */
/**
 * Append [text] to [output] as long as the running total stays within
 * [maxBytes] UTF-8 BYTES ([audit-0919 F-215]: the budget is a KB knob, so the
 * unit has to be bytes — see [TerminalSanitizer.utf8Length]). Returns true when
 * the append was clipped or skipped.
 *
 * A chunk that would cross the ceiling is truncated at the last code-point
 * boundary that fits, so the buffer can never end on a lone surrogate.
 *
 * [audit-1015 PERF-01] Production callers pass [currentUtf8Bytes] — the
 * incrementally-maintained byte total of [output] (see
 * [PersistentShell.appendOutput]) — so no full recompute runs per chunk. The
 * legacy 3-arg form keeps the old behaviour for callers/tests without an
 * accumulator.
 */
internal fun internalTruncateOutput(output: StringBuilder, text: String, maxBytes: Int): Boolean =
    internalTruncateOutputDetailed(output, text, maxBytes, TerminalSanitizer.utf8Length(output)).truncated

internal data class TruncateResult(
    val truncated: Boolean,
    /** UTF-8 bytes actually appended to [output] by this call. */
    val appendedUtf8Bytes: Int,
)

internal fun internalTruncateOutputDetailed(
    output: StringBuilder,
    text: String,
    maxBytes: Int,
    currentUtf8Bytes: Int,
): TruncateResult {
    val remaining = maxBytes - currentUtf8Bytes
    if (remaining <= 0) return TruncateResult(truncated = true, appendedUtf8Bytes = 0)
    val fitted = TerminalSanitizer.byteSafePrefixLength(text, remaining)
    if (fitted < text.length) {
        output.append(text, 0, fitted)
        return TruncateResult(
            truncated = true,
            appendedUtf8Bytes = TerminalSanitizer.utf8Length(text.subSequence(0, fitted)),
        )
    }
    output.append(text)
    return TruncateResult(truncated = false, appendedUtf8Bytes = TerminalSanitizer.utf8Length(text))
}

/**
 * [audit-1015 PERF-01] Incremental UTF-8 byte budget for a growing output
 * buffer (the shell's per-command capture). Replaces the old per-chunk
 * `utf8Length(output.toString())` recompute, which copied + scanned the whole
 * accumulated output on every 4 KB read → O(N²) over a run's total output.
 *
 * The accumulator is advanced by the number of bytes [internalTruncateOutputDetailed]
 * ACTUALLY appended (not by the incoming chunk's length), so a clipped or
 * skipped chunk cannot drift the total.
 *
 * Pure + JVM-testable (no Android dependencies); the ceiling is supplied by a
 * provider so a live `shellOutputKb` change applies mid-command.
 */
internal class IncrementalUtf8Budget(private val maxBytesProvider: () -> Int) {

    /** Running UTF-8 byte total. Invariant: equals the buffer's encoded size. */
    var byteLength: Int = 0
        private set

    /** Set once any chunk was clipped or skipped entirely. */
    var truncated: Boolean = false
        private set

    /** Append [text] to [output], clipped to the remaining byte budget. */
    fun appendTo(output: StringBuilder, text: String) {
        val result = internalTruncateOutputDetailed(output, text, maxBytesProvider(), byteLength)
        if (result.truncated) truncated = true
        byteLength += result.appendedUtf8Bytes
    }
}

/**
 * [fix/da1017-marker-boundary] Upper bound on the pending-marker window that
 * may be withheld across reads once a `__MINIS_DONE_<marker>_EXIT_` prefix has
 * been seen without its closing `__`.
 *
 * A legitimately split marker is at most the 27-char prefix (13 chars of
 * `__MINIS_DONE_` + the 8-char marker + 6 chars of `_EXIT_`) plus a few
 * exit-code digits plus `__`, so 64 leaves roughly 2x headroom for any real
 * marker — the marker is a fresh random token per command, so a stream that
 * keeps the prefix open for 64+ chars is garbled or hostile output. Dropping
 * the window there keeps the reader's memory bounded (the withheld tail is
 * never counted against the output budget, which is capped separately) and the
 * command still converges through the existing stall-guard / timeout / EOF
 * paths in [PersistentShell.readLoop].
 */
internal const val MAX_PENDING_MARKER_CHARS = 64

/**
 * Cross-chunk scan for the completion marker. `text` is the latest chunk
 * read from the shell's stdout; `tail` is the trailing window withheld from
 * the PREVIOUS chunk (it may hold the start of a marker that got split).
 *
 * Hit  → [MarkerScanResult.beforeMarker] = all output before the marker,
 *        [MarkerScanResult.exitCode] = parsed exit code, `keptTail` empty.
 *        A hit requires the FULL `_EXIT_<n>__` to have arrived: the prefix
 *        alone is not a completion.
 * Miss → [MarkerScanResult.beforeMarker] = output safe to flush now,
 *        [MarkerScanResult.keptTail] = last (markerPattern.length - 1)
 *        chars that could be a split marker prefix (must be re-scanned with
 *        the next chunk), or — [fix/da1017-marker-boundary] — the whole
 *        pending marker (prefix + partial exit code) when the read boundary
 *        fell between `_EXIT_` and the closing `__`, capped by
 *        [MAX_PENDING_MARKER_CHARS].
 *
 * Extracted as a pure function so the split-marker behaviour is JVM-testable
 * without Android deps (see [internalParseMinisExitCode]).
 */
internal data class MarkerScanResult(
    val hit: Boolean,
    val beforeMarker: String,
    val exitCode: Int,
    val keptTail: String,
)

internal fun internalScanMarker(tail: String, text: String, marker: String): MarkerScanResult {
    val markerPattern = "__MINIS_DONE_${marker}_EXIT_"
    val combined = if (tail.isEmpty()) text else tail + text
    val idx = combined.indexOf(markerPattern)
    if (idx >= 0) {
        val exitCode = internalParseMinisExitCode(combined.substring(idx), marker)
        if (exitCode >= 0) {
            return MarkerScanResult(
                hit = true,
                beforeMarker = combined.substring(0, idx),
                exitCode = exitCode,
                keptTail = "",
            )
        }
        // [fix/da1017-marker-boundary] Prefix present, closing `_EXIT_<n>__`
        // not (yet): the read boundary fell inside the marker line. Reporting a
        // hit here (the old behaviour) declared the command complete with
        // `exitCode = -1` — the "shell died" code, which makes
        // ExecutionCoordinator rebuild the shell and RE-RUN the command — and
        // discarded every byte of the marker line that had not arrived yet.
        // Flush what is safely output and carry the rest for the next chunk.
        val pending = combined.substring(idx)
        if (pending.length <= MAX_PENDING_MARKER_CHARS) {
            return MarkerScanResult(
                hit = false,
                beforeMarker = combined.substring(0, idx),
                exitCode = -1,
                keptTail = pending,
            )
        }
        // Too long to be a real split marker (see [MAX_PENDING_MARKER_CHARS]):
        // fall through and treat it as ordinary output, i.e. flush all but the
        // usual trailing window. Nothing is lost, and a complete marker that
        // arrives in a later chunk is still found by the scan above.
    }
    val keepLen = (markerPattern.length - 1).coerceAtMost(combined.length)
    val flushEnd = combined.length - keepLen
    return MarkerScanResult(
        hit = false,
        beforeMarker = combined.substring(0, flushEnd),
        exitCode = -1,
        keptTail = combined.substring(flushEnd),
    )
}
