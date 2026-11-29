package com.rikkaminis.app.sandbox.offload

import android.content.Context
import android.content.Intent
import android.util.Log
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.offload.StreamOversizePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

/**
 * Direction A: offload chat streaming to the [ModelExecutionService] process.
 *
 * Writes a streaming request.json, starts [ModelExecutionService], then incrementally
 * polls the service's stream.jsonl (append-only JSON Lines) and re-emits each decoded
 * [LLMStreamChunk] downstream as it arrives.
 *
 * Hardening notes (Tier 1):
 *  - failure propagation: an `error` line in the stream throws so the caller falls
 *    back to in-process (never a fabricated Finished).
 *  - cancellation propagation: cancelling the flow writes the cancel marker file so the
 *    service aborts its stream collection promptly.
 *  - incremental reads: we keep a byte offset and re-open/seek, never re-read whole file.
 */
object ChatStreamOffloadHandler {
    private const val TAG = "ChatStreamOffload"
    private const val POLL_INTERVAL_MS = 160L

    /** Bytes of a dropped frame read back for the diagnostic summary. */
    private const val FRAME_HEAD_BYTES = 48

    /**
     * [FULLSCAN-1119 F-09] Longest single streaming JSONL line this protocol
     * can legitimately produce.
     *
     * Derived from the protocol's own budget instead of being a fresh number:
     * [PayloadSizePolicy.MAX_INLINE_BINARY_BYTES] is the largest binary this
     * protocol may inline, Base64-inflated by the same policy's [base64Size].
     *
     * Why the old value was wrong: the reader's built-in ceiling was a bare
     * 256 KiB — *smaller* than the 512 KiB inline budget declared a few files
     * away — so a legal `{"t":"media","b64":…}` chunk (an image the user
     * attached, a screenshot the agent took) was "oversized" by construction and
     * dropped with no trace. The picture silently vanished from the conversation
     * and an oversized `tu_done` left the tool call never converging.
     *
     * Why NOT [PayloadSizePolicy.MAX_POLL_READ_BYTES] (= the read window): at
     * exactly one window the reader's "no newline AND got > maxLineBytes" test
     * can never fire, so an over-window line would sit in Partial forever. The
     * ceiling must stay strictly below the window; Base64(512 KiB) ≈ 683 KiB
     * leaves ~349 KiB of headroom.
     *
     * Memory: raising the DROP threshold costs nothing — the reader still pulls
     * at most one window per poll and never buffers across polls.
     */
    private val maxStreamLineBytes: Int =
        PayloadSizePolicy.base64Size(PayloadSizePolicy.MAX_INLINE_BINARY_BYTES).toInt()

    /** First chunk arrived, then the stream went completely silent (no EOF,
     * no keep-alive, no new bytes) for this long — the classic "provider sent
     * the first chunk then the connection half-opened" hang. After the first
     * chunk, the worker-death liveness beat only detects worker PROCESS crash;
     * it does NOT cover a worker that is alive but stuck waiting on a silent
     * upstream socket. This dedicated line-idle watchdog bounds that case so a
     * half-open post-first-chunk stream doesn't hang the UI for the whole
     * 30-minute generation backstop. */
    private const val STREAM_IDLE_STALL_MS = 5 * 60 * 1000L
    private const val CANCEL_ACK_TIMEOUT_MS = 5_000L
    private const val CANCEL_ACK_POLL_MS = 100L
    /**
     * [surgery-1120 A-01] How long the terminal cleanup waits for the engine's
     * transcript commit before giving the spool back to cold-start recovery.
     * The engine persists immediately after collecting this flow; a long Room
     * write is the only legitimate reason to wait longer. Timing out is NOT a
     * failure to surface to the user — it deliberately leaves no `client.ack`
     * and no transcript marker, so the dir is recoverable rather than skipped.
     */
    private const val TRANSCRIPT_COMMIT_TIMEOUT_MS = 60_000L
    /**
     * How long the stream file may stay frozen before we RE-EXAMINE worker
     * liveness. This is NOT a "no output → dead" verdict: the worker is only
     * classified [ModelExecutionRunDir.WorkerLiveness.DEAD] when BOTH this
     * grace has elapsed AND the three-state probe confirms the pid referenced
     * by THIS run dir is gone. A slow first chunk (> this grace, worker alive)
     * is NOT a death — the flow keeps polling.
     *
     * TF-G: raised from 2s to 5s. A streaming worker now holds an unacked
     * response + writes its terminal barrier before self-reaping; a 5s window
     * keeps us from classifying a perfectly-healthy-but-just-finished worker
     * as dead on the hair between DONE and pid-exit, while still surfacing a
     * genuinely crashed worker promptly.
     */
    private const val WORKER_DIED_GRACE_MS = 5_000L
    /**
     * TF-I P0-B: how long an identity-mismatch must persist before the client
     * treats it as a confirmed death. This MUST exceed the executionMutex
     * serialization upper bound (the worker's streaming ACK barrier is up to
     * STREAM_CLIENT_ACK_TIMEOUT_MS = 15s) so a request thread starved behind
     * the mutex (TF-H gap 11-13s) is never killed as a false positive — the
     * flow simply re-probes until the worker either reaches HTTP (stream
     * grows, so this branch stops) or the pid genuinely goes MISSING.
     */
    private const val MISMATCH_GRACE_MS = 20_000L
    /** Bounded wait after terminal for the worker process to disappear before deleting. */
    private const val WORKER_EXIT_WAIT_MS = 6_000L
    private const val WORKER_EXIT_POLL_MS = 60L

    /**
     * [direction-A / B2] Global count of in-flight streaming runs (this process).
     * Incremented at the start of [stream], decremented in its finally.
     *
     * [FIX-FW-DEAD-SHUTDOWN-LEVER] Its only production reader was
     * `ExecutionCoordinator.maybeReclaimModelService`, which skipped a
     * :modelservice shutdown while a stream was active — and that whole lever
     * was a no-op (the worker's state machine never read the marker it wrote),
     * so it was deleted. This counter now has NO production reader: it is kept
     * as a process-wide gauge only. Deleting it outright would touch every
     * stream entry/exit path for zero behavioural gain, so that is a separate
     * P2, not part of the lever removal. Anything that starts reading it again
     * must answer "which branch does the value change?" first.
     *
     * [deep-audit-1018 ISSUE-04] Atomicity is enforced by the TYPE: the counter is
     * an AtomicInteger, so concurrent stream coroutines can no longer lose an
     * increment (the previous read-modify-write pair could — and a lost increment
     * either skipped or blocked model-service reclamation). Any future reader in
     * another execution context must go through get().
     */
    val activeStreams = java.util.concurrent.atomic.AtomicInteger(0)

    /**
     * Execute a streaming request and expose decoded chunks as a [Flow].
     * The flow completes when the service writes the done marker; throws when it writes an error line.
     * Cancelling the flow writes the cancel marker so the service aborts promptly.
     *
     * @param thinkingEnabled historically widened the total-stream ceiling for
     *   reasoning runs. 2026-08-26 (fix/long-generation-timeouts): the ceiling
     *   is now the generous generation backstop for ALL streams, because a long
     *   non-thinking generation (a large deliverable, a big-context late turn)
     *   legitimately streams for many minutes and must not be cut at the old
     *   6-minute wall. The parameter is retained for caller compatibility but
     *   no longer changes the ceiling.
     */
    fun stream(
        context: Context,
        requestJson: String,
        thinkingEnabled: Boolean = false,
        // [fix/partial-stream-recovery] Owning session id, stamped into the run
        // dir's meta.json so a killed run's partial stream.jsonl can be
        // recovered into the right session at cold start. Sub-agent streams
        // have no session — they pass null (default) and stay unattributable.
        sessionId: String? = null,
        // [T-worker-key-intent-handoff] Current stored key for this instance,
        // resolved by the caller (see WorkerKeyHandoff.keyFor). Empty ⇒ the
        // worker keeps its legacy prefs read + freshness abort.
        apiKey: String = "",
        // [surgery-1120 A-01] Stable identity for THIS streamed attempt. It is
        // stamped into meta.json and used by the engine for the tapped row id,
        // so a crash between the Room insert and the commit marker cannot
        // duplicate the recovered answer.
        turnId: String? = null,
        // [surgery-1120 A-01] Rendezvous the ENGINE completes after its
        // transcript row is durable. Created by the caller (not here) so the
        // engine can register it on the loop state before collection starts.
        transcriptCommit: TranscriptCommitHandle? = null,
    ): Flow<LLMStreamChunk> = flow {
        // [fix/audit-s2h4] activeStreams was incremented BEFORE the staging try.
        // If root.mkdirs()/d.mkdir() threw ("stream staging failed"), the flow
        // failed without ever reaching the terminal finally's activeStreams--,
        // so the counter leaked +1 forever (its reader back then skipped the
        // :modelservice shutdown while activeStreams > 0, so a few staging
        // failures permanently disabled model-service reclamation). That reader
        // is gone [FIX-FW-DEAD-SHUTDOWN-LEVER], but a gauge that silently drifts
        // +1 per failure is still wrong: keep incrementing tracked with its own
        // try/finally so EVERY exit path pairs ++ with --.
        activeStreams.getAndIncrement()
        // [surgery-1120 A-01 review] Declared OUTSIDE the staging try so the
        // outer finally can end the ownership lease even when staging itself
        // threw after the dir was registered.
        var ownedDir: File? = null
        try {
        val dir = try {
            val root = File(context.cacheDir, StreamOwnership.STAGING_ROOT)
            root.mkdirs()
            val d = File(root, "run-${UUID.randomUUID()}")
            if (!d.mkdir()) throw IllegalStateException("cannot create run dir")
            d
        } catch (e: Exception) {
            throw RuntimeException("stream staging failed", e)
        }
        // [surgery-1120 A-01] The engine's handle (null for callers without a
        // transcript, e.g. sub-agent streams): the terminal cleanup uses it to
        // distinguish "transcript row durable" from "worker merely finished".
        val commitHandle = transcriptCommit
        // [surgery-1120 A-01 review] Publish ownership BEFORE anything can read
        // the staging root: a startup/late recovery scan in this process must
        // never treat a dir its own collector is driving as abandoned.
        StreamOwnership.register(dir)
        ownedDir = dir
        if (!sessionId.isNullOrBlank()) {
            PartialStreamRecovery.writeMeta(
                dir,
                sessionId,
                turnId,
                attempt = commitHandle?.attempt ?: 0,
                // [surgery-1120 A-01 review] Which assistant row of the bubble
                // this attempt's text belongs to. Stamped into meta.json so a
                // recovery in another process writes the spool into the row
                // the live path would have used instead of always row 0 — a
                // tool-turn bubble persists row 0 before its tools run and
                // row 1 after them. The handle is created by the engine before
                // the stream, so it is the one source of this value.
                rowIndex = commitHandle?.rowIndex,
            )
        }
        commitHandle?.attachDir(dir)

        val cancelFile = File(dir, ModelExecutionService.CANCEL_FILE)
        // [TF-F] Declared OUTSIDE the try so the finally block can read/write
        // them (a `finally` cannot reference locals declared inside the try's
        // nested scope). These drive the terminal-and-exit delete decision.
        var lastRead = 0L
        var emittedChunks = false
        var terminalSeen = false
        // [surgery-1120 A-01] DONE (not an error line) is the only shape whose
        // content the engine commits into the transcript. Errors keep the old
        // cleanup: no row is expected, so waiting for a commit would only pin
        // the dir.
        var doneSeen = false
        // [LOOP-1030 R2 M2] True only when the exit was the worker-DEATH throw.
        // The terminal finally uses it to write `cancel.death` (recoverable
        // content) instead of a plain user-stop `cancel` (discard by design).
        // Declared here for the same reason as the vars above: the finally
        // reads it, the throw site (inside withTimeoutOrNull) sets it.
        var deathCleanup = false
        var acceptExpired = false
        val acceptBudget = ModelServiceAcceptance.snapshot()
        val runId = ModelExecutionDispatcher.runIdOf(dir)
        var lastGrowAtMs = System.currentTimeMillis()
        // [generation-total-timeout] The client-side total-stream ceiling is the
        // generous generation backstop for EVERY stream (2026-08-26,
        // fix/long-generation-timeouts): a long NON-thinking generation — a
        // large deliverable, a big-context late turn — legitimately streams for
        // many minutes and must not be cut at the old 6-minute wall. The former
        // split (6-min for non-thinking, 30-min for thinking) exposed every
        // non-thinking long generation to a hard wall. A genuinely wedged
        // upstream is still surfaced promptly by the provider's TTFB / first-data
        // watchdogs and the worker-liveness beat, so this ceiling is a final
        // backstop that bounds the worst case, not the primary liveness signal.
        val streamTimeoutMs =
            com.rikkaminis.app.sandbox.offload.FirstChunkTimeoutPolicy.decideGenerationTimeoutSec(null) * 1000L
        // [feat/provider-exec-concurrency] Queue-wait extension: under the
        // slot pool, this request may spend up to MAX_QUEUED (worst-case
        // handoff latency) waiting for a slot BEFORE its 30-min generation
        // budget even starts. The hard wall must cover queue wait +
        // generation, not generation alone — otherwise a legitimately queued
        // request is killed by the client while the worker still has it
        // queued/starting (the worker's queue frames + fresh heartbeat prove
        // liveness; only this wall would fire). Extension = one full extra
        // generation budget (bounded: 2× total, no unbounded growth).
        val queueExtensionMs =
            if (com.rikkaminis.app.sandbox.offload.ProviderExecSlotPolicy.liveProviderSlots() > 1) streamTimeoutMs
            else 0L
        // (TF-J2: death is now driven by the worker liveness beat file; see the
        // poll-loop decision. No /proc identity-mismatch window is needed.)
        try {
            val requestFile = File(dir, "request.json")
            val streamFile = File(dir, ModelExecutionService.STREAM_FILE)
            val resultFile = File(dir, ModelExecutionMailbox.FILE_RESULT)
            // [T-chat-stream-line-reader-unify] Reuse the bounded reader instead of
            // the ad-hoc readAppendedChunks below. Single source of truth for
            // max-read / max-line / oversized-line handling; the old implementation
            // had neither and risked pulling a multi-MB single line into memory or
            // splitting a UTF-8 char across poll windows.
            val lineReader = BoundedLineReader(maxLineBytes = maxStreamLineBytes)
            try { streamFile.createNewFile() } catch (e: Exception) {
                throw RuntimeException("cannot create stream file", e)
            }

            try {
                requestFile.writeText(requestJson)
            } catch (e: Exception) {
                throw RuntimeException("write stream request failed", e)
            }

            val intent = Intent(context, ModelExecutionService::class.java).apply {
                putExtra(ModelExecutionService.EXTRA_REQUEST_DIR, dir.absolutePath)
                WorkerKeyHandoff.attachKey(this, apiKey)
            }
            try {
                ModelServiceAcceptance.publish(context, dir, intent, acceptBudget, recovery = false)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                Log.w(TAG, "start not accepted runId=$runId type=${e.javaClass.simpleName}")
            }

            val timedOut = withTimeoutOrNull(streamTimeoutMs + queueExtensionMs) {
                var frameResampledAtExpiry = false
                while (true) {
                    ensureActive()
                    val newLen = streamFile.length()
                    if (newLen > lastRead) {
                        when (val result = lineReader.readAppended(streamFile, lastRead, newLen)) {
                            is BoundedLineReader.ReadResult.Lines -> {
                                lastGrowAtMs = System.currentTimeMillis()
                                lastRead = result.newOffset
                                // [FULLSCAN-1119 F-09] A line dropped INSIDE this
                                // window used to be reported only in the result and
                                // then ignored. It is not a curiosity: the dropped
                                // frame can be the image the user attached or the
                                // tu_done that ends a tool call.
                                for (dropped in result.oversizedLines) {
                                    reportDroppedFrame(streamFile, dropped, emittedChunks)
                                }
                                for (line in result.lines) {
                                    if (line.isBlank()) continue
                                    if (ChatStreamJsonl.isDone(line)) {
                                        terminalSeen = true
                                        doneSeen = true
                                        return@withTimeoutOrNull true
                                    }
                                    if (ChatStreamJsonl.isError(line)) {
                                        // [TF-F] an error LINE is a stream-terminal
                                        // event (the worker will also write result +
                                        // terminal marker in finishRequest). Mark it so
                                        // the finally never blind-deletes a live worker.
                                        terminalSeen = true
                                        val kind = ChatStreamJsonl.errorKind(line)
                                        if (kind == ModelServiceAcceptance.ERROR) {
                                            acceptExpired = true
                                            runCatching { ModelExecutionMailbox.writeClientAck(dir) }
                                            throw ModelServiceAcceptance.failure(context, acceptBudget, runId ?: dir.name)
                                        }
                                        throw ModelStreamErrorException(
                                            ChatStreamJsonl.errorMessage(line),
                                            hadChunks = emittedChunks,
                                            // [fix/stream-error-silent-recovery] carry the
                                            // worker's machine-readable kind through so
                                            // the engine can auto-retry transient
                                            // failures; null for legacy untyped lines.
                                            kind = kind,
                                        )
                                    }
                                    ChatStreamJsonl.decode(line)?.let { chunk ->
                                        // [feat/provider-exec-concurrency] A
                                        // QueueStatus frame is NOT model
                                        // output: it must not flip
                                        // emittedChunks (which gates the
                                        // 0-chunk auto-retry semantics and
                                        // the idle-stall watchdog's
                                        // hadChunks classification).
                                        if (chunk !is LLMStreamChunk.QueueStatus) {
                                            emittedChunks = true
                                        }
                                        emit(chunk)
                                    }
                                }
                            }
                            is BoundedLineReader.ReadResult.OversizedLine -> {
                                // A single JSONL line exceeded the protocol's
                                // per-line ceiling. Skip it and advance past it so we
                                // don't re-read the same giant line forever — but
                                // never silently (see reportDroppedFrame).
                                lastGrowAtMs = System.currentTimeMillis()
                                lastRead = result.lineStartOffset + result.lineByteLength
                                reportDroppedFrame(streamFile, result, emittedChunks)
                            }
                            BoundedLineReader.ReadResult.Partial -> {
                                // No complete line yet — keep polling; lastRead unchanged.
                            }
                        }
                    }
                    val awaitingAcceptance = acceptBudget.needsAcceptance(dir.name)
                    if (awaitingAcceptance && resultFile.isFile &&
                        ModelExecutionRetryPolicy.errorCodeOf(runCatching { resultFile.readText() }.getOrNull()) == ModelServiceAcceptance.ERROR
                    ) {
                        terminalSeen = true
                        acceptExpired = true
                        runCatching { ModelExecutionMailbox.writeClientAck(dir) }
                        throw ModelServiceAcceptance.failure(context, acceptBudget, runId ?: dir.name)
                    }
                    val acceptAction = acceptBudget.decide(
                        dir.name,
                        finished = terminalSeen || ModelExecutionHandoff.finished(dir),
                        accepted = awaitingAcceptance && ModelExecutionHandoff.accepted(dir),
                        hasOutput = emittedChunks,
                    )
                    when (acceptAction) {
                        ModelServiceAcceptBudget.Action.EXPIRED -> {
                            // Only resample concurrent growth once. A partial line left
                            // by a stopped process is neither output nor a fresh ACK.
                            if (ModelExecutionHandoff.finished(dir) || ModelExecutionHandoff.accepted(dir)) continue
                            if (!frameResampledAtExpiry && streamFile.length() > newLen) {
                                frameResampledAtExpiry = true
                                continue
                            }
                            ensureActive()
                            ModelExecutionMailbox.writeCancel(dir)
                            acceptExpired = true
                            Log.w(TAG, "accept expired runId=$runId elapsed=${acceptBudget.elapsedMs()}ms redispatch=${acceptBudget.redispatches()}")
                            throw ModelServiceAcceptance.failure(context, acceptBudget, runId ?: dir.name)
                        }
                        ModelServiceAcceptBudget.Action.REDISPATCH -> {
                            try {
                                val sent = ModelServiceAcceptance.publish(context, dir, intent, acceptBudget, recovery = true)
                                Log.i(TAG, "accept recovery runId=$runId elapsed=${acceptBudget.elapsedMs()}ms sent=$sent redispatch=1")
                            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                            catch (e: Exception) { Log.w(TAG, "accept recovery refused runId=$runId type=${e.javaClass.simpleName}") }
                        }
                        ModelServiceAcceptBudget.Action.ACCEPTED -> if (awaitingAcceptance) {
                            Log.i(TAG, "accepted runId=$runId elapsed=${acceptBudget.elapsedMs()}ms redispatch=${acceptBudget.redispatches()}")
                        }
                        else -> Unit
                    }
                    // [P1-1 stream-idle-stall] First chunk arrived, then the
                    // stream went completely silent. The worker-death check
                    // below only fires on a stale liveness BEAT (worker process
                    // crash); it does NOT cover a worker that is alive but
                    // stuck waiting on a silent upstream socket. Bound that
                    // case with a dedicated line-idle watchdog.
                    // hadChunks=true → fatal path, no auto-resend.
                    if (emittedChunks &&
                        !terminalSeen &&
                        newLen == lastRead &&
                        System.currentTimeMillis() - lastGrowAtMs > STREAM_IDLE_STALL_MS
                    ) {
                        throw ModelStreamErrorException(
                            "stream stalled after first chunk: no data for ${STREAM_IDLE_STALL_MS}ms",
                            hadChunks = true,
                        )
                    }
                    // [TF-F crash recovery] Detect worker death THREE-STATE:
                    // only a CONFIRMED dead pid (probe returns DEAD for THIS
                    // run's pid ref) after a no-growth grace is worker_died.
                    // UNKNOWN (no valid pid ref / ambiguous / recycle-race) is
                    // never classified as death — we keep polling. A slow first
                    // chunk (>WORKER_DIED_GRACE_MS, worker ALIVE) is NOT death.
                    // A terminal result/marker present means the worker finished
                    // NORMALLY (it self-reaps right after) — NOT a crash.
                    //
                    // TF-J2: death probe is driven by the worker liveness BEAT
                    // file (shared same-uid filesystem), NOT by /proc.
                    //
                    // The classic probes here — probeLiveness / probeDeathEvidence —
                    // read `/proc/<worker-pid>`. On this device /proc is mounted
                    // `hidepid=invisible` (gid=3009); an app process can ONLY see
                    // its OWN pid, so the main process ALWAYS reads "proc_missing"
                    // for a perfectly alive worker → TF-A…TF-J spurious
                    // "worker died before any output" retry loops.
                    //
                    // New decision: the streaming worker rewrites
                    // `run-<uuid>/liveness.beat` every ~2s for the whole stream.
                    //  - beat fresh  (younger than LIVENESS_STALE_MS=4s) ⇒ worker
                    //    provably alive → keep polling, even if no chunk yet.
                    //  - beat present but STALE (and no terminal/result) ⇒ worker
                    //    was alive then stopped beating with no output ⇒ real death.
                    //  - no matching acceptance yet ⇒ use the local deadline above,
                    //    not the generation hard wall or the old zero-chunk death retry.
                    if (acceptAction == ModelServiceAcceptBudget.Action.ACCEPTED &&
                        newLen == lastRead &&
                        System.currentTimeMillis() - lastGrowAtMs > WORKER_DIED_GRACE_MS
                    ) {
                        val terminalOrResult = ModelExecutionRunDir.terminalPresent(dir) ||
                            File(dir, ModelExecutionMailbox.FILE_RESULT).exists()
                        val beatPresent = File(dir, ModelExecutionRunDir.FILE_LIVENESS_BEAT).isFile
                        val beatExistingButStale = beatPresent &&
                            ModelExecutionRunDir.beatStale(dir)
                        // A beat that went stale with no terminal data is decisive:
                        // the worker was alive (it beat) and has now stopped without
                        // ever producing output.
                        var decisive = false
                        if (beatExistingButStale && !terminalOrResult) decisive = true
                        // Reset any trailing suspicion only when we see a FRESH beat
                        // (worker manifestly alive) or no beat at all (still starting).
                        // (mis-…grace window is no longer meaningful without /proc.)
                        if (beatPresent && !beatExistingButStale) {
                            // fresh beat ⇒ alive; nothing to decide.
                            decisive = false
                        }
                        if (decisive &&
                            !ModelExecutionRunDir.terminalPresent(dir) &&
                            !File(dir, ModelExecutionMailbox.FILE_RESULT).exists()
                        ) {
                            // TF-G P0-3: classify WHY the worker appears dead so
                            // the caller can weigh retry (0-chunk) vs fatal, and
                            // diagnostics get the run-log tail as evidence.
                            val reason = classifyWorkerDeath(dir, emittedChunks)
                            val phase = ModelExecutionRunLog.tailSummary(dir)
                            Log.w(
                                TAG,
                                "worker died (${reason.name}) runId=$runId emittedChunks=$emittedChunks phase=$phase beat_stale_without_terminal dir=${dir.name}",
                            )
                            // [LOOP-1030 R2 M2] Hopeless: mark the cleanup as
                            // death-driven BEFORE throwing, so the terminal
                            // finally writes `cancel.death` — the content in
                            // stream.jsonl is real model output the client
                            // never appended (hadChunks=true → no retry, no
                            // fallback), and cold-start recovery must not skip
                            // it as a user discard.
                            deathCleanup = true
                            throw ModelWorkerDiedException(
                                hadChunks = emittedChunks,
                                reason = reason,
                                runId = runId,
                                phaseSummary = phase,
                            )
                        }
                    }
                    delay(POLL_INTERVAL_MS)
                }
            } == null
            if (timedOut) {
                throw RuntimeException("stream timed out after ${streamTimeoutMs + queueExtensionMs}ms (incl. queue wait)")
            }
        } finally {
            // [B2] A stream is no longer in flight regardless of how we exited
            // (timeout / external cancel / normal close).
            // [fix/audit-s2h4] the decrement moved to the OUTER finally (paired
            // with the increment's own try/finally) so staging failures also
            // decrement. Keeping it here too would double-decrement.
            // [TF-F] Unified terminal-and-exit protocol: never delete a run dir
            // while the worker might still be writing to it. Only when
            //   - a terminal marker exists (worker's LAST write), AND
            //   - the worker's pid is confirmed gone (or there is no valid ref)
            // do we delete. `result.json`/`cancel.ack` alone are NOT enough —
            // the worker may still be inside finishRequest() writing state.json
            // (the exact P0 race). Timeout → leave the dir as an orphan and
            // let the orphan reaper reclaim later.
            try {
                // [WAVE-1118 D3-F02] This finally MUST survive cancellation.
                // The user's "stop" cancels this flow, and the wait below is a
                // `delay`-driven poll: called bare, it threw
                // CancellationException on the first delay and the swallowed
                // exception skipped BOTH the `client.ack` and the dir delete, so
                // the worker waited out its ack timeout + drain (~45 s) holding
                // its native heap for a stream nobody was reading. See
                // [internalRunCancelCleanup].
                // [surgery-1120 A-01] A user stop is not a transcript commit:
                // the old cleanup (cancel → bounded wait → delete) must stay.
                // A normal DONE is different — the engine writes the Room row
                // after this collector returns, so the ACK/delete must wait
                // for its explicit commit. Captured here because the
                // NonCancellable cleanup cannot ask the job afterwards.
                val userCancelled = !currentCoroutineContext().isActive
                internalRunCancelCleanup(
                    writeCancel = {
                        // Signal a cancel ONLY if we have not yet seen a terminal
                        // state (normal DONE / error must NOT get a cancel shoved
                        // at it).
                        if (!terminalSeen) {
                            if (deathCleanup) {
                                // [LOOP-1030 R2 M2] This cancel was written by the
                                // death cleanup, not by the user. `cancel.death`
                                // marks it so recovery treats stream.jsonl as
                                // RECOVERABLE (the half answer must survive a
                                // restart) and the orphan reaper must not reclaim
                                // it as "discarded by design". The plain `cancel`
                                // still goes out first: a frozen worker that thaws
                                // must abort exactly as before.
                                ModelExecutionMailbox.writeCancelDeath(cancelFile.parentFile!!)
                            } else {
                                ModelExecutionMailbox.writeCancel(cancelFile.parentFile!!)
                            }
                        }
                    },
                    cleanup = {
                        // Unaccepted runs have no ACK barrier to wait for. Keep their cancel
                        // tombstone for a late intent; do not append cleanup time to the budget.
                        if (!acceptExpired) awaitTerminalAndWorkerExitThenDelete(
                            context, dir, runId,
                            requireTranscriptCommit = doneSeen && !userCancelled &&
                                commitHandle != null,
                            commitHandle = commitHandle,
                        )
                    },
                )
            } catch (_: Exception) {}
        }
        } finally {
            // [fix/audit-s2h4] Pairs the outer increment (moved inside a
            // dedicated try/finally in 2026-09-02): staging failures previously
            // skipped this decrement entirely.
            // [deep-audit-1018 ISSUE-04] Atomic decrement with a floor: no
            // read-modify-write can be lost, and the counter never goes negative.
            // [surgery-1120 A-01 review] The ownership lease ends with the
            // collector. A dir kept for recovery is no longer ours — the next
            // start's scan must be able to see it.
            ownedDir?.let { runCatching { StreamOwnership.release(it) } }
            activeStreams.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * [TF-F] Wait for (a) this run's terminal marker, then (b) the worker's
     * process to disappear, and only then delete the run dir. Any timeout or
     * ambiguity keeps the dir as an orphan (never delete under a live worker).
     */
    private suspend fun awaitTerminalAndWorkerExitThenDelete(
        context: Context,
        dir: File,
        runId: String?,
        requireTranscriptCommit: Boolean = false,
        commitHandle: TranscriptCommitHandle? = null,
    ) {
        // The deferred finalize outlives this flow, so it must run on the
        // app-lifetime scope (never a per-call scope that could be dropped).
        // Null (a non-MinisApp context, i.e. a unit test) falls back to the
        // legacy inline ack below — never a silent no-op.
        val scope = (context.applicationContext as? com.rikkaminis.app.MinisApp)?.applicationScope
        // (a) terminal marker. A DONE/error line usually precedes it by a
        // hair (finishRequest writes state + terminal right after the result),
        // so give it a bounded window.
        val termDeadline = System.currentTimeMillis() + CANCEL_ACK_TIMEOUT_MS
        var terminalSeen = ModelExecutionRunDir.terminalPresent(dir)
        while (!terminalSeen && System.currentTimeMillis() < termDeadline) {
            terminalSeen = ModelExecutionRunDir.terminalPresent(dir)
                || File(dir, ModelExecutionMailbox.FILE_RESULT).exists()
                || File(dir, ModelExecutionMailbox.FILE_CANCEL_ACK).exists()
            if (!terminalSeen) kotlinx.coroutines.delay(CANCEL_ACK_POLL_MS)
        }
        // If the terminal marker itself never appeared but we DID see a result /
        // cancel ack, the worker is done with run-dir writes and will write
        // terminal (or already self-reaped). Treat result/ack as the terminal
        // barrier for deletion — the actual deletion still requires the pid gone.
        val writeBarrierSeen = terminalSeen ||
            File(dir, ModelExecutionMailbox.FILE_RESULT).exists() ||
            File(dir, ModelExecutionMailbox.FILE_CANCEL_ACK).exists()

        // TF-G: client-ACK — the other half of the self-reap barrier. Once the
        // client has seen the terminal barrier (it has read every emitted chunk
        // by this point, since the loop consumed stream.jsonl as it grew), it
        // MUST tell the worker "consumed" so the worker can stop holding an
        // unacked response and self-reap promptly. Without this the streaming
        // worker holds unacked>0 and (with the TF-G barrier) refuses to reap
        // until its ack timeout + controlled drain — pinning the process for up
        // to 45s and leaving the run dir as an orphan. The Dispatcher (non-
        // streaming) already acks; streaming now does too.
        if (writeBarrierSeen) {
            if (requireTranscriptCommit && commitHandle != null && scope != null) {
                // [surgery-1120 A-01] DONE is before the engine's DB persist.
                // Register a process-lifetime waiter and RETURN from this
                // finally: the flow must finish collecting before the engine can
                // insert. The engine writes the durable marker + ACK only after
                // its Room row lands. Process death before that leaves no marker
                // or ack and cold-start recovery sees the terminal spool.
                scope.launch {
                    when (commitHandle.awaitOutcome(TRANSCRIPT_COMMIT_TIMEOUT_MS)) {
                        is TranscriptCommitHandle.Outcome.Committed -> {
                            if (!TranscriptCommit.isCommitted(dir)) {
                                Log.w(TAG, "transcript marker absent; keeping run dir=${dir.name}")
                                return@launch
                            }
                            try { ModelExecutionMailbox.writeClientAck(dir) } catch (_: Exception) {}
                            if (awaitWorkerExit(dir, runId, WORKER_EXIT_WAIT_MS)) {
                                runCatching { dir.deleteRecursively() }
                            } else {
                                Log.w(TAG, "committed stream run dir kept as orphan: ${dir.name}")
                            }
                        }
                        TranscriptCommitHandle.Outcome.Abandoned, null -> {
                            Log.w(TAG, "transcript not committed; keeping terminal spool for recovery dir=${dir.name}")
                        }
                    }
                }
                return
            }
            try { ModelExecutionMailbox.writeClientAck(dir) } catch (_: Exception) {}
        }

        // (b) worker process gone. Reuse the dispatcher's bounded wait logic.
        if (writeBarrierSeen && awaitWorkerExit(dir, runId, WORKER_EXIT_WAIT_MS)) {
            try { dir.deleteRecursively() } catch (_: Exception) {}
        } else {
            Log.w(
                TAG,
                "stream run dir kept as orphan (terminal=$writeBarrierSeen dir=${dir.name})",
            )
        }
    }

    /**
     * [TF-J2] Bounded wait until this run's worker has DRAINED the run dir —
     * see [ModelExecutionRunDir.workerDrained]. On a healthy finish the worker
     * reads our ack, writes terminal and stops beating; on a crash the beat
     * simply goes silent. Either way the decision rests on WORKER-owned
     * evidence only.
     *
     * [TF-G-ack-evidence] This used to also accept `client.ack` — and, worse,
     * bare `result.json` while the beat was still fresh — as "worker gone".
     * Both fire the moment the client has finished consuming, which is BEFORE
     * the worker has polled our ack: the dir was deleted under a live worker
     * still sitting in its 15s ack barrier, which then tripped
     * `protocol_violation=run_dir_missing` when writing terminal. The wait now
     * matches the non-streaming path's rule, so the TF-G intent (worker reads
     * the ack promptly and self-reaps instead of pinning the process for 45s)
     * can actually happen.
     *
     * NOTE: the old /proc-based probeLiveness is unreliable here because /proc
     * is hidepid=invisible on this device (an app process can only see itself),
     * so the main process ALWAYS saw the worker pid as "missing" — which both
     * false-killed live workers (above) and would have kept this wait from ever
     * confirming a real exit. The heartbeat file, on the shared same-uid
     * filesystem, is the source of truth instead.
     */
    private suspend fun awaitWorkerExit(dir: File, runId: String?, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ModelExecutionRunDir.workerDrained(dir)) return true
            delay(WORKER_EXIT_POLL_MS)
        }
        return ModelExecutionRunDir.workerDrained(dir)
    }

    /**
     * [FULLSCAN-1119 F-09] A streaming frame was dropped for exceeding the
     * protocol's per-line ceiling. Record it LOUDLY and, when nothing has been
     * delivered yet, fail the stream — see [StreamOversizePolicy] for why the
     * two cases differ.
     *
     * The dropped frame is read back from disk in a bounded head slice only, so
     * the diagnostic itself cannot become the OOM the ceiling exists to prevent.
     */
    private fun reportDroppedFrame(
        streamFile: File,
        dropped: BoundedLineReader.ReadResult.OversizedLine,
        emittedChunks: Boolean,
    ) {
        val ceiling = maxStreamLineBytes
        val head = readFrameHead(streamFile, dropped.lineStartOffset)
        val summary = StreamOversizePolicy.summary(head)
        val message = StreamOversizePolicy.message(dropped.lineByteLength, ceiling, dropped.lineStartOffset)
        Log.e(TAG, "$message | head=[$summary] hadChunks=$emittedChunks")
        AppLogger.warning(TAG, "$message | head=[$summary] hadChunks=$emittedChunks")
        if (StreamOversizePolicy.decide(emittedChunks) == StreamOversizePolicy.Action.FAIL_BEFORE_OUTPUT) {
            // Nothing was emitted, so a resend cannot duplicate anything; the
            // caller may retry / fall back. Reporting a silent success here
            // would hand the user an answer built on a lost frame.
            throw ModelStreamErrorException(message, hadChunks = false)
        }
    }

    /** Read at most [FRAME_HEAD_BYTES] of the dropped frame (diagnostics only). */
    private fun readFrameHead(file: File, offset: Long): ByteArray {
        return try {
            java.io.RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset)
                val buf = ByteArray(FRAME_HEAD_BYTES)
                val n = raf.read(buf, 0, buf.size)
                if (n <= 0) ByteArray(0) else buf.copyOf(n)
            }
        } catch (e: Exception) {
            ByteArray(0)
        }
    }

    /**
     * TF-H: stage-aware classification of WHY a worker appears dead, from
     * THIS run dir's evidence + the run-log tail. The stream is only known to
     * have reached "ready" once the request thread opened stream.jsonl; a
     * worker that died with no run-log at all is more likely "never reached
     * the request thread" than "ready-then-died".
     */
    private fun classifyWorkerDeath(dir: File, emittedChunks: Boolean): WorkerDeathReason {
        val runId = ModelExecutionDispatcher.runIdOf(dir)
        val hasPidRef = ModelExecutionRunDir.readWorkerRef(dir, runId) != null
        val ready = File(dir, ModelExecutionRunDir.FILE_READY).exists()
        val tail = ModelExecutionRunLog.readTail(dir)
        val reachedRequestThread = tail.any { it.contains(ModelExecutionRunLog.Phase.REQUEST_THREAD_START) }
            || tail.any { it.contains(ModelExecutionRunLog.Phase.REQUEST_ACCEPTED) }
        val reachedHttp = tail.any { it.contains(ModelExecutionRunLog.Phase.HTTP_STARTED) }
            || tail.any { it.contains(ModelExecutionRunLog.Phase.FIRST_CHUNK) }
        return ModelExecutionRunDir.classifyWorkerDeathStaged(
            hasPidRef = hasPidRef,
            ready = ready,
            hadChunks = emittedChunks,
            reachedRequestThread = reachedRequestThread,
            reachedHttp = reachedHttp,
        )
    }

}