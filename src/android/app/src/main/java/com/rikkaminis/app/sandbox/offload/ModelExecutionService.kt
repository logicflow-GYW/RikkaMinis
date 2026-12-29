package com.rikkaminis.app.sandbox.offload

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Base64
import android.util.Log
import com.rikkaminis.app.data.model.LLMStreamChunk
import com.rikkaminis.app.provider.readProcessName
import com.rikkaminis.app.provider.readProcCmdlineName
import com.rikkaminis.app.provider.thinking.RequestThinkingRules
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Remote executor for [minis-model-use run]'s network call, running in a
 * separate Android process (`:modelservice`).
 *
 * Why: the LLM provider HTTP call allocates native heap (DirectByteBuffer
 * for response bodies, JSON parsing, image decoding) that GC cannot reclaim
 * (logs: Post-recycle GC freed 0MB). Running the call in this short-lived
 * process and killing it afterwards returns ALL its native memory to the OS
 * — the only reliable leak containment.
 *
 * Protocol (file-based, no Binder 1MB limit for media):
 *   Request:  [cacheDir]/model-exec-<uuid>/request.json
 *   Response: [cacheDir]/model-exec-<uuid>/result.json  (atomic via result.tmp)
 *
 * TF-B reliable lifecycle: the worker owns its own lifecycle via
 * [ModelExecutionLifecycle] + [ModelExecutionMailbox]. It writes worker.pid,
 * commits results atomically (result.tmp → flush/fsync → rename result.json),
 * waits for client.ack on non-streaming runs before self-reaping, and only
 * calls Process.killProcess (self-reap) after confirming quiescence. The main
 * process has no way to kill (or ask for a drain of) this process: the former
 * `shutdown` REQUEST marker was deleted because nothing in the state machine
 * ever read it [FIX-FW-DEAD-SHUTDOWN-LEVER] — a worker with in-flight work
 * (active/queued/unacked/unflushed stream) NEVER dies, and a quiescent one
 * reaps itself.
 *
 * The old model — `stopSelf()` as reclamation proof with a 30s idle-kill —
 * is deliberately gone: stopSelf is not process death, and an idle window can
 * sever a later concurrent stream. Here the short-lived process dies
 * immediately when quiescent and the NEXT request starts a fresh process.
 *
 * The service reads the request, reconstructs ProviderInstance + LLMModel,
 * builds the provider, injects passthrough extras, dispatches to
 * generateImage (media output ext) or sendMessage, and writes a
 * result JSON whose media attachments are base64-encoded (the caller —
 * ModelUseOffloadHandler in the main process — writes them to real paths,
 * keeping ALL output-file behaviour in one place).
 */
class ModelExecutionService : Service() {

    companion object {
        private const val TAG = "ModelExecService"
        const val EXTRA_REQUEST_DIR = "request_dir"
        const val RESULT_FILE = "result.json"
        /** Streaming-chunk log line-per-chunk file written by streaming runs. */
        const val STREAM_FILE = "stream.jsonl"
        /** Cancellation signal file: when created, a running stream aborts. */
        const val CANCEL_FILE = "cancel"
        /** Main process explicitly abandoned this non-streaming result. */
        const val ABANDON_FILE = "abandon.request"
        const val ABANDON_ACK_FILE = "abandon.ack"

        /**
         * [fix/zero-chunk-cancel] How often the in-stream cancel watcher polls
         * [CANCEL_FILE] while the provider stream is running.
         *
         * WHY a watcher at all: every other cancel check on this path only runs
         * when a chunk ARRIVES. A wedged upstream that accepted the request but
         * sends nothing (measured on-device 2026-09-21 13:51:50: a 255 KB body
         * went out, the HTTP proxy returned no response headers for 60 s, and
         * the user's tap-to-stop could not end the turn) never reaches them, so
         * the cancel stayed invisible for the full 30-minute budget.
         *
         * 250 ms: a user-perceptible "stop" should land well inside a second,
         * while 4 polls/s of a single `File.exists()` stat is negligible against
         * a network-bound worker. The directory is the one the client writes to
         * (same app data dir, shared uid), so the stat is a reliable
         * cross-process signal.
         */
        private const val CANCEL_POLL_MS = 250L
        /** Max time a non-streaming worker waits for the client's client.ack. */
        private const val CLIENT_ACK_TIMEOUT_MS = 8_000L
        private const val ACK_POLL_MS = 100L

        /**
         * TF-G: max time a STREAMING worker waits for the client to consume
         * the stream and write client.ack after the terminal barrier. On
         * timeout the worker does NOT fake quiescence (unacked stays > 0 so
         * `finishRequest` never self-reaps on its own); instead it schedules a
         * "controlled drain" reap after [STREAM_DRAIN_GRACE_MS] once the
         * terminal data barrier is confirmed — the stream/result are already
         * durable on disk, so letting the process go loses nothing and avoids
         * a leaked orphan across a crashed client.
         */
        private const val STREAM_CLIENT_ACK_TIMEOUT_MS = 15_000L
        private const val STREAM_DRAIN_GRACE_MS = 30_000L

        /**
         * [worker-first-chunk-guard] Upper bound on how long a streaming worker
         * may wait for the provider's FIRST chunk after HTTP_STARTED. If the
         * upstream takes longer (slow connect, idle relay, silent SSE hang), the
         * worker aborts the run with a first-chunk timeout instead of hanging
         * silently — the client's 5s no-growth grace would otherwise classify the
         * still-alive worker as DEAD via `proc_missing` and enter a retry loop.
         *
         * This deliberately exceeds both WORKER_DIED_GRACE_MS (5s, client-side)
         * and STREAM_CLIENT_ACK_TIMEOUT_MS (15s) so a *legitimately slow* first
         * chunk is not force-killed before the provider can respond, while a
         * genuinely wedged provider (no bytes ever) is surfaced promptly.
         *
         * Cancellation is ALSO checked on this boundary: the old `collect{}`
         * body only saw the cancel file once a chunk arrived, so a first-chunk
         * stall was uncancellable and drove the dead-worker misclassification.
         */
        // [worker-first-chunk-guard] Legacy hard-coded first-chunk timeout.
        // SUPERSEDED by FirstChunkTimeoutPolicy (2026-08-24, route-aware:
        // 30s direct / 45s proxy). Kept as documentation + a stable default
        // reference; production now reads decideGenerationTimeoutSec — the
        // generation stream budget is a uniform 30 min (GENERATION_TIMEOUT_SEC)
        // regardless of route, while the route-aware decideTimeoutSec (30s/45s)
        // is deprecated and has no production callers.
        private const val FIRST_CHUNK_TIMEOUT_MS = 30_000L

        /**
         * TF-F P0-C → feat/provider-exec-concurrency (2026-09-06): the
         * provider-call serialization point. Originally a plain Mutex (all
         * requests ONE AT A TIME — "until real evidence warrants more");
         * that evidence arrived as multi-session users watching every other
         * session freeze behind one long-thinking stream. Now a bounded
         * slot pool of [ProviderExecSlotPolicy.MAX_CONCURRENT_PROVIDER_RUNS]
         * permits: concurrent streams, queued remainder, observable queue
         * depth. See [ProviderExecSlotPolicy] for the sizing rationale —
         * the guard still covers exactly the provider network call region
         * (unsafe lifecycle + native-heap budget sharing), with a default of
         * N=6 and a user-configurable range of 1..12.
         *
         * Deliberately a java.util.concurrent.Semaphore, NOT the kotlinx
         * one: the queue-frame publisher needs TIMED tryAcquire, and
         * kotlinx.coroutines 1.9.0's Semaphore has a documented
         * permit-loss race when a queued acquire() is cancelled by
         * withTimeoutOrNull (fixed upstream only in 1.10; reproduced at
         * ~0.5-2% per timed-out acquire in sandbox probes — a permit vanishes
         * while acquire/release counts stay balanced). A lost permit in the
         * pool permanently reduces capacity; if all permits are lost, the
         * worker starves forever. The JDK Semaphore's tryAcquire(timeout)
         * has no such window and works fine inside runBlocking (it parks
         * the thread; the surrounding coroutine just blocks — acceptable
         * here because the request thread is dedicated to this run).
         */
        private val executionSlots = java.util.concurrent.Semaphore(
            // [feat/runtime-limits-panel] pool sized from the user-tunable
            // slot count (default 6). Companion init runs at worker process
            // spawn, so a change applies to the NEXT worker process.
            ProviderExecSlotPolicy.liveProviderSlots(),
            true, // fairness: FIFO waiters — queue position is honest
        )

        // Process.killProcess and executionSlots span Service recreation. Keep
        // admission, ACKs, counters and the reap decision under one process lock;
        // stopSelf/onDestroy may replace the receiver while old run threads live.
        /** Worker-side registry: number of requests currently being executed. */
        private val activeRequests = AtomicInteger(0)

        /** Worker-side lifecycle state (authoritative; main process only inspects state.json). */
        @Volatile
        private var lifecycleState = ModelExecutionWorkerState.ACTIVE

        /**
         * TF-H: lifecycle lock — guards the composite check of
         * activeRequests / queuedRequests / pending ACKs / lifecycleState and the
         * self-reap decision. The old code computed a quiescence snapshot outside
         * the lock and then called killProcess() on it, so a NEW request that
         * arrived between the snapshot and the kill could be killed by the old
         * finishing thread. Everyone who mutates the counters or decides to die
         * uses this lock.
         */
        private val lifecycleLock = Any()
        // Guarded by lifecycleLock. Refresh the authorization if another valid reap
        // request arrives while the one process-wide delay is already pending.
        private var deferredReapGeneration: Long? = null

        /** TF-H: number of requests enqueued waiting on the execution mutex. */
        private val queuedRequests = AtomicInteger(0)

        /**
         * TF-H: per-run ACK tokens, keyed by runId. A streaming worker registers
         * one token when it commits its response and releases it exactly once when
         * the client.ack for that run is observed (or on late ack / controlled
         * drain). The lifecycle only self-reaps when every token is released.
         */
        private val pendingAckTokens = ConcurrentHashMap<String, AtomicBoolean>()

        /** TF-H: request generation, incremented per run; used to invalidate
         *  stale snapshot decisions. */
        private val requestGeneration = AtomicLong(0L)

        @Volatile
        private var keyCachePoisoned = false

    }

    // A live request binds for process importance and Binder death evidence.
    // Model requests continue to use the existing run-dir/acceptance protocol.
    private val livenessBinder = android.os.Binder()
    override fun onBind(intent: Intent?): IBinder? {
        val dir = intent?.getStringExtra(EXTRA_REQUEST_DIR)?.let(::File) ?: return null
        val ref = ModelExecutionRunDir.readWorkerRef(dir, ModelExecutionDispatcher.runIdOf(dir)) ?: return null
        val pid = android.os.Process.myPid()
        val own = ModelExecutionRunDir.readProcIdentity(pid).identity ?: return null
        // A replacement process must not certify the request its predecessor
        // owned. Each run uses a distinct binding action so this check runs again.
        if (ref.pid != pid || !ModelExecutionRunDir.procIdentityMatches(ref, own)) return null
        return livenessBinder
    }

    override fun onCreate() {
        super.onCreate()
        // [T-provider-key-roulette] The worker builds providers through
        // ProviderFactory, whose create() now rotates multi-key strings. Warm the
        // LRU state from the main process's persisted file so rotation continues
        // across the process boundary instead of restarting from key #1.
        com.rikkaminis.app.data.KeyRoulette.init(cacheDir)
        // [FIX-1 / F-207] Model-directory enrichment was a no-op in THIS
        // process. ModelsDevApi.init() runs only on the main-process path
        // (MinisApp:460), while every chat request is built here — and
        // appContext is the guard on both loadBundledRegistry and
        // getCacheFile, so with it null the registry could never be loaded.
        // The consequence is not cosmetic: OpenAIProvider reads
        // `model.reasoningEffortValues` / `declaresNoEffortTiers` to decide
        // which effort tiers the vendor accepts, so in the worker both were
        // always null and ThinkingRuleResolver lost its declaration basis.
        // On-device evidence: 4,616 `[Thinking] [resolve.in] ... declared=null`
        // lines in minis-*.modelservice.log vs 2 in the main process.
        // init() only stores applicationContext — none of the heavy subsystems
        // the :modelservice early-return exists to avoid.
        com.rikkaminis.app.provider.ModelsDevApi.init(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val requestDir = intent?.getStringExtra(EXTRA_REQUEST_DIR)
            ?: run { stopSelf(startId); return START_NOT_STICKY }
        // [T-worker-key-intent-handoff] The key the main process had at dispatch
        // time. Present ⇒ this request is fresher than our cached prefs map, so
        // the freshness abort is skipped for it (see WorkerKeyHandoff). Absent
        // (older main process / callers without an instance_id) ⇒ unchanged
        // legacy path. Never logged: plaintext secret.
        val carriedApiKey = intent?.getStringExtra(WorkerKeyHandoff.EXTRA_API_KEY).orEmpty()

        val dir = File(requestDir)
        val requestFile = File(dir, "request.json")

        if (!requestFile.exists()) {
            Log.w(TAG, "request.json not found")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Atomic across duplicate intents and worker generations. Never take over a claim:
        // a dead owner may already have entered the provider before its heartbeat became visible.
        if (!ModelExecutionHandoff.tryClaim(dir, android.os.SystemClock::elapsedRealtime)) {
            Log.i(TAG, "delivery ignored: cancelled/terminal/claimed runId=${runIdOf(dir)}")
            return START_NOT_STICKY
        }
        val runId = runIdOf(dir) ?: ""
        // [feat/provider-exec-concurrency] Bounded queue admission. The slot
        // pool bounds CONCURRENT execution, but without an admission bound the
        // queue itself grows without limit (each queued request = a Thread + a
        // run dir + a client poller). Reject beyond MAX_QUEUED_REQUESTS with a
        // typed transient error line + result so the caller's auto-retry
        // re-dispatches (typically onto a fresher worker) instead of pinning
        // resources for the whole 30-min generation backstop.
        //
        // Also rejects when the worker is KEY-POISONED: a stale-key abort
        // already poisoned this process (its cached EncryptedSharedPreferences
        // map may hold the OLD API key). A NEW request landing here must not
        // read the possibly-stale key — it gets the same typed transient
        // rejection so its client retries onto a fresh worker. This is the
        // admission half of the concurrency-safe stale-key handoff (the
        // delayed drain reap in abortOnStaleKeyCache is the other half).
        val queuedNow = synchronized(lifecycleLock) {
            queuedRequests.get()
        }
        // [T-worker-key-intent-handoff] A poisoned process is still usable for a
        // request that carries its own key: the poison invalidates the CACHED
        // prefs map, and such a request never consults it. Letting the poison
        // reject those too would let one legacy (keyless) dispatch — e.g. a
        // `minis-model-use` call without an instance_id — starve every pooled
        // sibling that does supply a key.
        val poisoned = keyCachePoisoned && !WorkerKeyHandoff.carriesKey(carriedApiKey)
        // [feat/runtime-limits-panel] 准入上限读 prefs 真值（每请求读，改完对
        // 存活 worker 立即生效——比槽位数更轻量，不需要换进程）。
        if (queuedNow >= ProviderExecSlotPolicy.liveQueueAdmission() || poisoned) {
            val why = if (poisoned) "stale key cache (poisoned worker)" else "worker queue full (queued=$queuedNow)"
            Log.w(TAG, "rejecting runId=$runId: $why")
            try {
                runCatching { ModelExecutionRunDir.writeReady(dir) }
                val streamOut = File(dir, STREAM_FILE)
                runCatching {
                    java.io.FileWriter(streamOut, true).use { w ->
                        w.append(ChatStreamJsonl.errorLine(
                            "provider worker rejected: $why",
                            ChatStreamErrorPolicyKind.KIND_TRANSIENT,
                        )).append('\n')
                    }
                }
                writeResultAtomically(dir, JSONObject().apply {
                    // [meta1028-D2 F-01] The code literal lives in the retry policy
                    // (single source): it is the wire contract that decides whether
                    // the non-streaming dispatcher re-dispatches onto a fresh
                    // process, and an admission rejection never touched a provider.
                    put("error", if (poisoned) WorkerKeyFreshness.STALE_KEY_CACHE else ModelExecutionRetryPolicy.WORKER_QUEUE_FULL)
                    put("message", "provider worker rejected: $why")
                    put("exit_code", 3)
                }.toString())
                runCatching { ModelExecutionRunDir.writeTerminal(dir) }
            } catch (_: Throwable) {}
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // TF-H: register before enqueue so the completion thread always sees
        // this request when it re-checks under the lifecycle lock.

        synchronized(lifecycleLock) {
            activeRequests.incrementAndGet()
            queuedRequests.incrementAndGet()
            lifecycleState = ModelExecutionWorkerState.ACTIVE
            requestGeneration.incrementAndGet()
        }
        val generation = requestGeneration.get()
        ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.REQUEST_ACCEPTED, runId = runId)

        // Execute on a background thread; the worker then decides whether the
        // process may die (quiescent kill) — never just stopSelf as proof.
        // TF-F P0-C: serialize provider work across requests in this process.
        //
        // TF-I P0-A: publish identity BEFORE the mutex. The client's liveness
        // probe (`probeLiveness`) depends on this run's `worker.pid` ref; if we
        // register it only after acquiring the global `executionMutex`, a worker
        // whose request thread is blocked waiting for the lock (TF-H: up to
        // 11-13s behind the previous request's ack barrier) is INVISIBLE to the
        // client — probe returns UNKNOWN, and the fixed 5s client grace kills
        // the request before the thread ever reaches provider work. Registering
        // pid + thread-start immediately on thread dispatch fixes both the
        // invisibility and the false-DEAD classification (the probe can now see
        // an ALIVE pid matching this run while it waits on the lock).
        Thread {
            // TF-J2: a single per-request heartbeat beats the whole run's life —
            // from thread dispatch (before the mutex, so a queue-waiting worker is
            // still provably alive to the client) through finishRequest writing
            // the terminal marker. Stopped in the outer finally below. Both the
            // main process (read-side) and this worker share the same uid + data
            // dir, so the beat file is a reliable cross-process signal where
            // /proc (hidepid=invisible) is not.
            val heartbeat = LivenessHeartbeat(dir)
            kotlinx.coroutines.runBlocking {
                // ── TF-I: identity registration, OUTSIDE the mutex ──
                ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.REQUEST_THREAD_START, runId = runId)
                // [INCR-1113 F-09] Same resolver the runtime guard uses, so the
                // two views of "who am I" cannot disagree: API 28+ answers from
                // `Application.getProcessName()`, API 26–27 falls back to
                // `/proc/self/cmdline` (which is exactly what the identity probe
                // below reads). The old code fell back to the bare literal
                // `"modelservice"` — no package prefix — while `readProcIdentity`
                // reported `com.rikkaminis.app:modelservice`, and the mismatch
                // showed up in every "worker died?" attribution log.
                val procState = ModelExecutionRunDir.readProcIdentity(android.os.Process.myPid())
                @Suppress("NewApi")
                val processName = readProcessName(
                    getProcessName = { android.app.Application.getProcessName() },
                    readCmdline = { readProcCmdlineName() },
                ) ?: procState.identity?.processName ?: "modelservice"
                val identityWritten = ModelExecutionRunDir.writeWorkerPid(
                    dir,
                    ModelExecutionRunDir.WorkerProcessRef(
                        pid = android.os.Process.myPid(),
                        runId = runId,
                        nonce = java.util.UUID.randomUUID().toString(),
                        processName = processName,
                        startedAtMs = System.currentTimeMillis(),
                        procStartTicks = procState.identity?.procStartTicks ?: 0L,
                        uid = android.os.Process.myUid(),
                    ),
                )
                ModelExecutionRunLog.log(
                    dir,
                    android.os.Process.myPid(),
                    ModelExecutionRunLog.Phase.REQUEST_PARSED,
                    // TF-I P0-D: self-proving identity probe — logs what the
                    // client will read back, so a future "worker died" can be
                    // attributed to real death vs probe mismatch.
                    "pid registered identity=${procState.status} name=${procState.identity?.processName.orEmpty()} " +
                        "uid=${procState.identity?.uid} startTicks=${procState.identity?.procStartTicks}",
                    runId = runId,
                )
                Log.i(
                    TAG,
                    "request thread started pid=${android.os.Process.myPid()} runId=$runId " +
                        "identity=${procState.status} name=${procState.identity?.processName.orEmpty()} " +
                        "uid=${procState.identity?.uid} startTicks=${procState.identity?.procStartTicks}",
                )

                // Publish identity + first beat before the provider slot. No publication
                // means we must not enter a provider (even if a late start was claimed).
                val readyToQueue = identityWritten &&
                    ModelExecutionHandoff.canAccept(dir, android.os.SystemClock.elapsedRealtime()) &&
                    ModelExecutionRunDir.touchLivenessBeat(dir)
                if (readyToQueue) heartbeat.start()
                // [feat/provider-exec-concurrency] Queue observability (A):
                // publish the queue position BEFORE blocking on the slot, and
                // keep it fresh while waiting. A streaming client reads this
                // from stream.jsonl and can show "queued behind N" instead of
                // an indistinguishable silent wait. Non-streaming requests
                // have no stream reader mid-flight; the frame is skipped for
                // them (their client polls result.json only).
                //
                // Implementation note: the queue publisher uses the JDK
                // Semaphore's timed tryAcquire — atomic (no permit handoff
                // race like kotlinx 1.9.0's cancellable acquire), fair (FIFO
                // waiters, so the published position matches arrival order),
                // and thread-parking inside the runBlocking thread (the
                // request thread is dedicated to this run, so parking it is
                // free). On timeout publish a frame and re-enter the queue.
                // [ISSUE-12a] Read + parse the request body ONCE per run; every
                // consumer below reuses this capture. request.json is written
                // exactly once by ModelExecutionDispatcher before startService
                // and deleted only after this worker's terminal marker (which is
                // written after the ack barrier — after the last consumer), so
                // one capture is faithful to what each site would have read.
                // Per-site failure semantics are carried by CapturedRequestBody:
                // the queue-frame/ack-barrier sites degrade to false, the formal
                // read re-throws into the catch → model_use_failed below.
                val requestBody = CapturedRequestBody.capture { requestFile.readText() }
                val wantsQueueFrames = requestBody.streamingFlagOrFalse()
                val isStreaming = requestBody.streamingFlagOrFalse()
                val cancelFile = File(dir, CANCEL_FILE)
                var lastPublished = -1
                try {
                    runWithModelExecutionSlot(
                        slots = executionSlots,
                        cancelRequested = { !readyToQueue || cancelFile.isFile },
                        pollMs = QUEUE_FRAME_POLL_MS,
                        onQueuePoll = {
                            if (wantsQueueFrames) {
                                val waitingNow = synchronized(lifecycleLock) { queuedRequests.get() }
                                if (waitingNow != lastPublished) {
                                    lastPublished = waitingNow
                                    runCatching {
                                        java.io.FileWriter(File(dir, STREAM_FILE), true).use { w ->
                                            w.append(ChatStreamJsonl.encode(LLMStreamChunk.QueueStatus(waitingNow))).append('\n')
                                        }
                                    }
                                }
                            }
                        },
                        onQueueSettled = {
                            synchronized(lifecycleLock) { queuedRequests.decrementAndGet() }
                        },
                        onCancelled = { throw ModelExecutionStopException() },
                        sender = {
                            if (cancelFile.isFile) throw ModelExecutionStopException()
                            val req = requestBody.jsonOrThrow()
                            if (req.optBoolean("streaming", false)) {
                                // TF-I: streaming exec writes the result and closes
                                // the stream INSIDE the lock, but does NOT wait for
                                // the client ack — that barrier runs outside below.
                                executeStreamingRun(req, dir, carriedApiKey)
                            } else {
                                ModelExecutionRunDir.writeReady(dir)
                                // The non-streaming execution wrapper owns its
                                // run-scoped watcher and awaits provider transport.
                                executeRun(req, dir, carriedApiKey)
                                Log.i(TAG, "result written, pid=${android.os.Process.myPid()}")
                            }
                        },
                    )
                } catch (t: Throwable) {
                    val cancelled = t is ModelExecutionStopException
                    Log.w(TAG, "execution failed: ${t.message}", t)
                    if (cancelled && !readyToQueue && !cancelFile.isFile) {
                        writeUnacceptedRun(dir, isStreaming)
                    } else if (cancelled) {
                        writeCancelledRun(dir, isStreaming)
                    } else {
                        try {
                            writeResultAtomically(dir, JSONObject().apply {
                                put("error", "model_use_failed")
                                put("message", t.message ?: "unknown")
                                put("exit_code", 1)
                            }.toString())
                        } catch (_: Throwable) {}
                    }
                }

                // ── TF-I: the ACK barrier + finalize run OUTSIDE the mutex ──
                // The client must have consumed the result/stream before we
                // self-reap; a just-written result is otherwise lost when the
                // worker is reaped and the caller falls back/re-dispatches
                // (duplicating the call). Waiting here — not inside
                // executionMutex — lets a concurrent request acquire the lock
                // and start its provider work immediately. The barrier still
                // protects data (result is durable before we wait), while the
                // serialization only applies to the actual provider network
                // call, never to a sleeping ack-wait. finalize must run after
                // the barrier so its quiescence check sees the released (or
                // held-on-timeout) ACK token.
                try {
                    if (isStreaming) {
                        awaitStreamAckBarrier(dir)
                    } else {
                        waitClientAck(dir, CLIENT_ACK_TIMEOUT_MS)
                    }
                } catch (t: Throwable) {
                    // The ack barrier is best-effort; never let a failure here
                    // skip the locked finalizer (which decrements activeRequests
                    // and decides self-reap) — otherwise the worker leaks.
                    Log.w(TAG, "ack barrier failed (non-fatal): ${t.message}", t)
                } finally {
                    synchronized(lifecycleLock) { lifecycleState = finishRequestLocked(dir, generation) }
                    // TF-J2: stop beating only AFTER the terminal marker is
                    // written (finishRequestLocked writes it), so the client
                    // never sees "stale beat + no terminal" for a worker that is
                    // merely finishing. After this the process self-reaps (or a
                    // future request revives it); the beat file stays as the
                    // durable "worker finished" evidence.
                    heartbeat.stop()
                }
            }
        }.apply { isDaemon = false }.start()

        return START_NOT_STICKY
    }

    /** Extract the stable runId (the UUID embedded in the `run-<uuid>` dir name). */
    private fun runIdOf(dir: File): String? {
        val name = dir.name
        val prefix = "run-"
        return if (name.startsWith(prefix) && name.length > prefix.length) {
            name.substring(prefix.length)
        } else name
    }

    /**
     * Registry bookkeeping after a request finished: decrement the active
     * counter and run the lifecycle machine. Returns the next worker state.
     *
     * The worker only kills its own process when [ModelExecutionLifecycle]
     * decides STOPPING **and** quiescence is confirmed — the main process can
     * never kill us directly. A new request arriving after this check simply
     * revives the process (onStartCommand moves the state back to ACTIVE).
     *
     * TF-F P0-B terminal protocol (defensive):
     *   1. If the run dir is gone (client reclaimed it out from under us the
     *      moment result.json appeared — the P0 race), record a protocol
     *      violation with pid/runId/activeRequests and DO NOT attempt any
     *      further write to the dir. Only self-reap iff activeRequests==0 —
     *      a concurrent request must never be killed because ANOTHER run's
     *      dir vanished.
     *   2. Otherwise: write the final state (defensive, never throws), then
     *      create the terminal marker — the LAST file we write into the dir.
     *      Ordering guarantees: stream flushed → result.json committed →
     *      final state → terminal.json. The client deletes only after
     *      terminal AND our pid is gone ([ModelExecutionRunDir.safeToDelete]).
     */
    /**
     * TF-H: locked completion. The caller already holds [lifecycleLock]. The
     * lock guards the counter mutations and the final kill decision together —
     * the old code made the kill decision on an UNLOCKED quiescence snapshot,
     * so a new request arriving between the snapshot and killProcess() could
     * be killed. Here we re-check everything under the lock right before
     * self-reap.
     */
    private fun finishRequestLocked(dir: File, generation: Long): ModelExecutionWorkerState {
        val runId = runIdOf(dir)
        // This request is done regardless of generation: the active count must
        // always drop.
        activeRequests.decrementAndGet()
        // [feat/provider-exec-concurrency] TF-H's generation gate is a LEAK
        // under concurrent runs: with request A finishing after B already
        // bumped requestGeneration, A's early return skipped BOTH its own
        // terminal write AND the reap decision — under serialization B only
        // arrived after A finished (so the gate never fired mid-flight), but
        // with 2 slots A and B finish in any order and the non-newest
        // finisher would strand the worker alive forever (no terminal for its
        // run dir, no quiescence check from anyone). New rule: EVERY finisher
        // finalizes its OWN run dir (state + terminal); the self-reap
        // decision is re-taken by every finisher against the CURRENT
        // counters, so the LAST one out correctly reaps a drained worker.
        // The run's admission generation is not this completion snapshot's
        // generation: concurrent runs may finish in reverse order. Sample the
        // CURRENT generation under the same lifecycleLock as the counters and
        // admission, retaining maybeSelfReapLocked's snapshot re-verification.
        val reapGeneration = requestGeneration.get()
        val dirMissing = !dir.isDirectory
        if (dirMissing) {
            Log.w(
                TAG,
                "protocol_violation=run_dir_missing runId=$runId " +
                    "pid=${android.os.Process.myPid()} active=${activeRequests.get()}",
            )
            val quiescence = ModelExecutionQuiescenceInput(
                activeRequests = activeRequests.get(),
                queuedRequests = queuedRequests.get(),
                unackedResponses = pendingAckTokens.size,
                streamFileFlushed = true,
            )
            val next = ModelExecutionLifecycle.transition(
                current = lifecycleState,
                quiescence = quiescence,
            )
            lifecycleState = next
            maybeSelfReapLocked(dir, next, quiescence, runId, reapGeneration)
            return next
        }

        val quiescence = ModelExecutionQuiescenceInput(
            activeRequests = activeRequests.get(),
            queuedRequests = queuedRequests.get(),
            unackedResponses = pendingAckTokens.size,
            streamFileFlushed = true,
        )
        val next = ModelExecutionLifecycle.transition(
            current = lifecycleState,
            quiescence = quiescence,
        )
        lifecycleState = next
        // TF-H: final state + terminal are written under the lock. terminal is
        // now the LAST write of the run — it must not appear while the worker
        // may still be ack-waiting.
        // [feat/provider-exec-concurrency] EVERY finisher writes its own dir's
        // terminal (not only the killer): the client's deletion protocol waits
        // for terminal + worker-exit, and a non-newest finisher under
        // concurrency must not leave its run dir without a terminal marker.
        ModelExecutionMailbox.writeState(dir, next, activeRequests.get(), unacked = pendingAckTokens.size)
        ModelExecutionRunDir.writeTerminal(dir)
        if (ModelExecutionLifecycle.shouldKill(next, quiescence)) {
            maybeSelfReapLocked(dir, next, quiescence, runId, reapGeneration)
        } else {
            Log.i(
                TAG,
                "request finished (holding): state $next active=${activeRequests.get()} " +
                    "queued=${queuedRequests.get()} pendingAck=${pendingAckTokens.size} " +
                    "pid=${android.os.Process.myPid()}",
            )
        }
        return next
    }

    /**
     * TF-H: called while holding [lifecycleLock]. Re-checks the CURRENT
     * counters, pending ACK tokens, queued count, and terminal marker before
     * allowing self-reap. Without this, the lock-free old code killed a worker
     * right after a new request had revived it.
     *
     * [feat/provider-exec-concurrency] capturedGeneration belongs to the
     * CURRENT locked completion snapshot, not the finishing run's admission.
     * Re-verify it together with the counters (active==0 && queued==0 && acks
     * empty). Admission uses the same lock, so an older run may safely reap
     * when it is the last finisher. Delayed controlled-drain generations keep
     * their separate stale-timer protection.
     */
    private fun maybeSelfReapLocked(
        dir: File,
        state: ModelExecutionWorkerState,
        quiescence: ModelExecutionQuiescenceInput,
        runId: String?,
        capturedGeneration: Long,
    ) {
        val generationStale = capturedGeneration != requestGeneration.get()
        if (ModelExecutionLifecycle.shouldKill(state, quiescence) &&
            activeRequests.get() == 0 &&
            queuedRequests.get() == 0 &&
            pendingAckTokens.isEmpty() &&
            !generationStale
        ) {
            if (!ModelExecutionRunDir.terminalPresent(dir)) {
                Log.w(
                    TAG,
                    "reap aborted: terminal absent (dir=${dir.name}) — leaving worker alive, " +
                        "pid=${android.os.Process.myPid()} active=${activeRequests.get()} " +
                        "queued=${queuedRequests.get()} pendingAck=${pendingAckTokens.size}",
                )
                return
            }
            Log.i(TAG, "terminal written, schedule quiescent self-reap, pid=${android.os.Process.myPid()}")
            ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.SELF_REAP, "quiescent scheduled", runId = runId)
            // Leave the common next-turn window open; the delayed decision still
            // checks generation, queue counts and the cross-process handoff lock.
            scheduleDeferredReap()
        } else if (generationStale) {
            // A newer request revived the worker after this finisher captured
            // its snapshot — the reap decision belongs to that request's own
            // finisher now. Not an error; log for diagnostics.
            Log.i(TAG, "self-reap skipped (stale generation $capturedGeneration vs ${requestGeneration.get()}), runId=$runId")
        }
    }

    /**
     * TF-H: true when the request that computed this completion snapshot is
     * still the newest request in the worker. If a newer request bumped the
     * generation, an older thread must not decide to self-reap.
     */
    private fun generationMatches(capturedGeneration: Long): Boolean =
        capturedGeneration == requestGeneration.get()

    /** Wait until the client wrote client.ack, or the timeout elapsed. */
    private fun waitClientAck(dir: File, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        val ack = File(dir, ModelExecutionMailbox.FILE_CLIENT_ACK)
        while (System.currentTimeMillis() < deadline) {
            if (ack.exists()) return
            if (File(dir, ABANDON_FILE).isFile) {
                runCatching { File(dir, ABANDON_ACK_FILE).createNewFile() }
                return
            }
            try { Thread.sleep(ACK_POLL_MS) } catch (_: InterruptedException) { return }
        }
        Log.w(TAG, "client ack timeout (${timeoutMs}ms) on run ${dir.name} — proceeding anyway")
    }

    /**
     * Atomic result commit: write to result.tmp, flush + fsync, then rename
     * to result.json. The client NEVER observes a partial result file.
     */
    private fun writeResultAtomically(dir: File, content: String) {
        val tmp = File(dir, ModelExecutionMailbox.FILE_RESULT_TMP)
        val target = File(dir, RESULT_FILE)
        FileOutputStream(tmp).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.flush()
            try { fos.fd.sync() } catch (_: Throwable) {}
        }
        if (!tmp.renameTo(target)) {
            // Cross-filesystem rename can't happen here (same dir), but be
            // defensive: copy + delete instead of leaving a broken result.
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    /**
     * Publish one worker-owned cancellation result for queued or non-streaming
     * requests. The cancel ACK is only a signal that the worker observed the
     * request; directory reclamation still waits for result/terminal and worker
     * exit in the existing client protocol.
     */
    private fun writeCancelledRun(dir: File, streaming: Boolean) {
        if (streaming) {
            runCatching {
                java.io.FileWriter(File(dir, STREAM_FILE), true).use { writer ->
                    writer.append(ChatStreamJsonl.errorLine("cancelled", ChatStreamErrorPolicyKind.KIND_TRANSIENT))
                        .append('\n')
                }
            }
        }
        runCatching { ModelExecutionMailbox.writeCancelAck(dir) }
        runCatching {
            writeResultAtomically(dir, JSONObject().apply {
                put("cancelled", true)
                put("error", "model_use_cancelled")
                put("message", "The offload request was cancelled.")
                put("exit_code", 1)
            }.toString())
        }
    }

    /** Report a local admission failure without falling into the provider retry taxonomy. */
    private fun writeUnacceptedRun(dir: File, streaming: Boolean) {
        val message = "The local model service did not confirm acceptance."
        if (streaming) {
            runCatching {
                File(dir, STREAM_FILE).appendText(
                    ChatStreamJsonl.errorLine(message, ModelServiceAcceptance.ERROR) + "\n",
                )
            }
        }
        runCatching { writeResultAtomically(dir, ModelServiceAcceptance.expiredResultJson(message)) }
    }

    /** Last reap barrier covers published-but-not-yet-delivered starts, not just onStartCommand. */
    private fun selfReap() {
        check(Thread.holdsLock(lifecycleLock)) { "process reap requires the lifecycle lock" }
        // Reaping requires a real process and an attached service's cache. Never
        // turn a missing cache into a relative staging path or commit an exit.
        val pid = android.os.Process.myPid()
        if (pid <= 0) return
        val cache = cacheDir ?: return
        val root = File(cache, StreamOwnership.STAGING_ROOT)
        // A client may create the root between a missing-directory check and exit.
        // There is no unlocked kill path, including the first dispatch after a clear.
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) return
        val lease = try {
            ModelExecutionHandoff.tryLock(root)
        } catch (e: Exception) {
            Log.w(TAG, "reap deferred: handoff lock unavailable (${e.javaClass.simpleName})")
            return
        }
        if (lease == null) { scheduleDeferredReap(); return }
        val pending = try {
            ModelExecutionHandoff.hasUnacceptedRun(root, android.os.SystemClock.elapsedRealtime())
        } catch (e: Exception) {
            lease.close()
            Log.w(TAG, "reap deferred: handoff check failed (${e.javaClass.simpleName})")
            return
        }
        if (pending) {
            Log.i(TAG, "reap deferred: unaccepted published run")
            lease.close()
            scheduleDeferredReap()
            return
        }
        // After committing to exit only the OS releases the lock. Client recovery
        // still covers a stale ActivityManager ProcessRecord or an external kill.
        android.os.Process.killProcess(pid)
        kotlin.system.exitProcess(0)
    }

    /** Called under lifecycleLock; a stale timer never authorizes a later generation's exit. */
    private fun scheduleDeferredReap() {
        val alreadyScheduled = deferredReapGeneration != null
        deferredReapGeneration = requestGeneration.get()
        if (alreadyScheduled) return
        Thread {
            try { Thread.sleep(200) } catch (_: InterruptedException) {
                synchronized(lifecycleLock) { deferredReapGeneration = null }
                return@Thread
            }
            synchronized(lifecycleLock) {
                val expected = deferredReapGeneration
                deferredReapGeneration = null
                if (expected == requestGeneration.get() && activeRequests.get() == 0 &&
                    queuedRequests.get() == 0 && pendingAckTokens.isEmpty()
                ) {
                    selfReap()
                }
            }
        }.apply { isDaemon = true; name = "model-reap-handoff" }.start()
    }

    /** Max time the stale-key poison reap watchdog waits for concurrent runs to
     * drain before giving up (bounded to half the generation backstop so a
     * wedged sibling never pins a poisoned process forever). */
    private val POISON_REAP_WAIT_MS = 15 * 60_000L

    /** [feat/provider-exec-concurrency] Poll interval for the queue-position
     *  publisher while waiting on an execution slot. */
    private val QUEUE_FRAME_POLL_MS = 500L

    /**
     * [T-stale-apikey-worker-cache] Stale-secrets abort. The main process
     * rewrote `provider_secrets` after this worker was born, so our cached
     * EncryptedSharedPreferences map may hold the OLD API key. We cannot
     * re-read it in-process (SharedPreferences is a per-process singleton
     * cache; re-opening under another name would mint a fresh Tink keyset
     * that can't decrypt the existing ciphertext). Instead: log the reason,
     * flush the run log, and kill the process WITHOUT writing result.json or
     * an error line. The client then classifies this as a 0-chunk worker
     * death → transient → auto-retry re-dispatches → a NEW worker process
     * loads the fresh key on its first-ever prefs read.
     *
     * Call sites run inside the request thread while holding a slot;
     * killing the process here also bypasses the ack barrier — correct,
     * because nothing was served. The run dir is left as an orphan for the
     * reaper (no terminal marker is ever written by a killed worker).
     *
     * [feat/provider-exec-concurrency] Under N>1 slots an immediate
     * killProcess would take down CONCURRENT victims (another request may be
     * mid-stream holding a second slot — killing the process severs it with
     * no error line, no result, exactly the "stream truncated by an
     * unrelated sibling" class of bug). New protocol:
     *   - poison flag: no NEW request will read the (possibly stale) key
     *     after this point (the admission check in onStartCommand rejects
     *     with a transient error → the client's retry lands on a fresh
     *     worker that reads the new key);
     *   - THIS request emits a typed transient error line + result so its
     *     own client sees an auto-retryable failure (not a silent
     *     worker-death);
     *   - delayed self-reap: a watchdog thread waits for the OTHER slots to
     *     drain (activeRequests → 0) then kills the process, so the next
     *     dispatch births a fresh process that reads the new key on its
     *     first-ever prefs load. A retry re-dispatch may hit this same
     *     process first — the admission check rejects it (poisoned) with a
     *     transient error, and the client's NEXT retry lands on the fresh
     *     process the delayed reap created. Bounded: if a concurrent sibling
     *     streams past POISON_REAP_WAIT_MS, the watchdog gives up and the
     *     normal finishRequest lifecycle owns the eventual death.
     */

    /**
     * [T-worker-key-intent-handoff] True when this request must fall back to the
     * legacy freshness handoff: it arrived WITHOUT its own key, and the main
     * process has rewritten `provider_secrets` since this process was born.
     *
     * A request that CARRIES its key is fresher than our cached map by
     * construction — aborting (and poisoning the process) for it would only
     * punish its siblings, which is the multi-session failure this handoff
     * exists to remove. Keep the fallback for callers that cannot supply a key
     * (older main process, `minis-model-use` bundles without `instance_id`).
     */
    private fun staleKeyAbortNeeded(carriedApiKey: String): Boolean {
        if (WorkerKeyHandoff.carriesKey(carriedApiKey)) return false
        WorkerKeyFreshness.captureBaseline(getDataDir())
        return WorkerKeyFreshness.isStaleNow(getDataDir())
    }

    private fun abortOnStaleKeyCache(runId: String?, dir: File?) {
        val pid = android.os.Process.myPid()
        keyCachePoisoned = true
        Log.w(
            TAG,
            "stale_key_cache: provider_secrets.xml rewritten by the main process after this " +
                "worker started — poisoning worker pid=$pid runId=$runId (transient error now, " +
                "delayed self-reap after concurrent runs drain)",
        )
        // Log the cause so classifyWorkerDeath's tail summary can show it.
        if (dir != null) {
            ModelExecutionRunLog.log(
                dir, pid,
                ModelExecutionRunLog.Phase.SELF_REAP,
                WorkerKeyFreshness.STALE_KEY_CACHE,
                runId = runId,
            )
        }
        // Delayed self-reap: wait for concurrent runs to drain, then die so
        // the next dispatch births a fresh process. Bounded — even if a
        // concurrent stream runs to the full 30-min backstop, the watchdog
        // gives up and lets the normal finishRequest path decide.
        Thread {
            var waitedMs = 0L
            while (waitedMs < POISON_REAP_WAIT_MS) {
                try { Thread.sleep(500) } catch (_: InterruptedException) { return@Thread }
                synchronized(lifecycleLock) {
                    if (activeRequests.get() == 0 && queuedRequests.get() == 0 && pendingAckTokens.isEmpty()) {
                        Log.i(TAG, "poisoned worker self-reaping (drained), pid=$pid")
                        selfReap()
                        return@Thread
                    }
                }
                waitedMs += 500
            }
            Log.w(TAG, "poison reap watchdog expired (${POISON_REAP_WAIT_MS}ms) — leaving lifecycle to finishRequest, pid=$pid")
        }.apply { isDaemon = true }.start()
    }


    /**
     * TF-H: non-streaming runs ack like streaming ones once the client wrote
     * client.ack. Kept here so callers can release the per-run token.
     */
    private fun releaseAckToken(runId: String) {
        val removed = pendingAckTokens.remove(runId)
        if (removed != null && removed.get()) {
            removed.set(false)
        }
    }

    // Non-suspend entrypoint kept for the frozen shape gates, and the body stays
    // lexically inside it (modeluse_proto_single_source_check requires
    // `provider.sendMessage(` here). The child runBlocking owns the run-scoped
    // cancel watcher; `publish` is the single result-CAS winner.
    private fun executeRun(req: JSONObject, dir: File, carriedApiKey: String = ""): String {
        val cancelFile = File(dir, CANCEL_FILE)
        val cancelRace = ModelExecutionCancellationRace()
        return try {
            kotlinx.coroutines.runBlocking {
                withModelExecutionCancellation(
                    cancelFile = cancelFile,
                    pollMs = CANCEL_POLL_MS,
                    cancellation = { ModelExecutionStopException() },
                    race = cancelRace,
                    block = { ensureBeforeDispatch ->
        // [ISSUE-12a] `req` is pre-parsed by the caller (CapturedRequestBody) —
        // the duplicate parse of the multi-MB body is gone.
        // Decode once for this request, never publish into the process-wide UI cache.
        val requestThinkingRules = decodeThinkingRules(req)

        // ── Reconstruct ProviderInstance ──
        val instance = com.rikkaminis.app.data.model.ProviderInstance(
            id = req.optString("instance_id", "remote"),
            label = req.optString("instance_label", "remote"),
            providerType = safeEnum(
                req.optString("provider_type", "openAI"),
                com.rikkaminis.app.data.model.ProviderType.openAI,
            ),
            credentialType = safeEnum(
                req.optString("credential_type", "apiKey"),
                com.rikkaminis.app.data.model.ProviderCredential.apiKey,
            ),
            customBaseURL = req.optString("base_url", "").ifEmpty { null },
            appendV1Suffix = req.optBoolean("append_v1", true),
            customUserAgent = req.optString("user_agent", "").ifEmpty { null },
            useResponsesAPI = req.optBoolean("use_responses_api", false),
            imageEndpointMode = safeEnum(
                req.optString("image_endpoint_mode", "auto"),
                com.rikkaminis.app.data.model.ImageEndpointMode.auto,
            ),
            imageEndpointResolved = req.optString("image_endpoint_resolved", "").let {
                if (it.isNotEmpty()) safeEnumOrNull<com.rikkaminis.app.data.model.ImageEndpointMode>(it) else null
            },
            azureMode = req.optBoolean("azure_mode", false),
            pinned = false,
        )

        // ── Reconstruct LLMModel ──
        val model = com.rikkaminis.app.data.model.LLMModel(
            id = req.getString("model_id"),
            displayName = req.optString("model_display_name", req.getString("model_id")),
            provider = req.optString("model_provider", instance.providerType.name),
            inputModalities = jsonStrList(req.optJSONArray("input_modalities")),
            outputModalities = jsonStrList(req.optJSONArray("output_modalities")),
            contextWindow = req.optInt("context_window", 0).takeIf { it > 0 },
            // [P0-worker-max-output-tokens] Mirror of the write side in
            // ModelExecutionDispatcher — see the note there. Absent key keeps the
            // "no declared ceiling" semantics (null), which is what
            // effectiveMaxOutputTokens turns into the provider default.
            maxOutputTokens =
                if (req.has("max_output_tokens")) req.getInt("max_output_tokens") else null,
            // [T-worker-reasoning-metadata] Present only when the dispatcher had a
            // value; absent keeps the pre-fix "unknown" semantics (null), which is what
            // a model with no catalog entry gets. Echo-gate inputs — see the
            // write-side comment in ModelExecutionDispatcher.
            supportsReasoning =
                if (req.has("supports_reasoning")) req.getBoolean("supports_reasoning") else null,
            interleavedReasoningField =
                req.optString("interleaved_reasoning_field", "").ifEmpty { null },
            // [FIX-1 / F-198] Mirror of the write side in
            // ModelExecutionDispatcher — see the long note there. Absent key
            // keeps the "catalog never said" null semantics.
            reasoningEffortValues = req.optJSONArray("reasoning_effort_values")
                ?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it, "").ifEmpty { null } } },
            declaresNoEffortTiers =
                if (req.has("declares_no_effort_tiers")) req.getBoolean("declares_no_effort_tiers") else null,
        )

        // ── Reconstruct messages ──
        val messages = readNonStreamingMessages(req.optJSONArray("messages"))
        val systemPrompt = req.optString("system_prompt", "").ifEmpty { null }
        val maxTokens = req.optInt("max_tokens", 4096)
        val temperature = if (req.has("temperature")) {
            req.optDouble("temperature", Double.NaN).takeIf { !it.isNaN() }
        } else null
        val imageParts = jsonObjList(req.optJSONArray("image_parts")).map { obj ->
            com.rikkaminis.app.data.model.LLMMessage.ImagePart(
                // [dv21-A06] Same decode entry as the streaming path and the
                // `media_files` consumer — a wrapped (RFC 2045) payload used to be
                // accepted here and rejected there.
                data = OffloadWireBase64.decode(obj.optString("data", "")) ?: ByteArray(0),
                mimeType = obj.optString("mime_type", "image/png"),
                linuxPath = obj.optString("linux_path", "").ifEmpty { null },
            )
        }

        // ── API key: carried on the Intent, else EncryptedSharedPreferences ──
        // [T-worker-key-intent-handoff] The dispatch Intent carries the key the
        // main process had AT DISPATCH TIME (Binder/RAM, never disk), so a key
        // replaced mid-session is used by the very next request — no process
        // handoff, no poisoned window. Only when it is absent (older main
        // process, or a bundle with no instance_id) does the legacy path run:
        // [T-stale-apikey-worker-cache] detect a mid-lifetime rewrite of the
        // secrets file BEFORE reading the key, because SharedPreferences is a
        // per-process singleton cache — a key saved by the main process after
        // THIS process first loaded the prefs is invisible here and we would
        // send the OLD (quota-exhausted) key. Abort → client retries → fresh
        // process reads the new key. See WorkerKeyFreshness.
        if (staleKeyAbortNeeded(carriedApiKey)) {
            abortOnStaleKeyCache(runIdOf(dir), dir)
            // [meta1028-D2 F-01] Same envelope shape as the streaming path's
            // stale-key result (:1362): the code plus a human message, so a
            // caller whose retries are EXHAUSTED (concurrent siblings kept the
            // poisoned process alive past the retry budget) shows the user why
            // instead of a bare `stale_key_cache`. exit_code stays the default
            // 1 (runtime failure) — 2 means "invalid args" in this CLI family.
            return@withModelExecutionCancellation JSONObject().apply {
                put("error", WorkerKeyFreshness.STALE_KEY_CACHE)
                put(
                    "message",
                    "The provider API key was replaced while this worker was alive; " +
                        "retry the call so a fresh worker reads the new key.",
                )
            }.toString()
        }
        val apiKey = WorkerKeyHandoff.pickKey(carriedApiKey) {
            try {
                com.rikkaminis.app.util.EncryptedPrefsFactory.safeCreate(this@ModelExecutionService, "provider_secrets")
                    .getString("apikey_${instance.id}", null)
            } catch (_: Exception) { null }
        }
        if (apiKey.isEmpty()) {
            return@withModelExecutionCancellation JSONObject().apply {
                put("error", "missing_api_key")
                put("message", "No API key configured for ${instance.label}.")
                put("exit_code", 2)
            }.toString()
        }

        // ── Build provider ──
        ensureBeforeDispatch()
        val provider = com.rikkaminis.app.provider.ProviderFactory.create(
            instance = instance, apiKey = apiKey, model = model, context = this@ModelExecutionService,
            requestThinkingRules = requestThinkingRules,
        )
        // [FIX-1 / F-191] Same cross-process stamp as the streaming path above.
        if (req.optBoolean("enhanced_cache", false)) {
            (provider as? com.rikkaminis.app.provider.anthropic.AnthropicProvider)
                ?.enhancedCache = true
        }
        // [fix/r2-fastmode-1119 / F-19] Tri-state, non-streaming site. `has()` not
        // `optBoolean(…, false)`: an ABSENT key means an older caller, which must
        // fall back to this process's FastModePrefs cache instead of being read as
        // an explicit OFF. A present key is the main process's current answer and
        // outranks the cache.
        if (req.has("fast_mode")) {
            (provider as? com.rikkaminis.app.provider.openai.OpenAIProvider)
                ?.fastModeOverride = req.optBoolean("fast_mode")
        }

        // A stop may arrive while ProviderFactory performs synchronous setup.
        // Recheck before preparing payloads or entering any transport.
        ensureBeforeDispatch()
        // ── Passthrough extras ──
        val inputJson = req.optString("input_json", "")
        val callWarnings = mutableListOf<String>()
        val appliedExtras = JSONObject()
        if (inputJson.isNotEmpty() && provider is com.rikkaminis.app.provider.openai.OpenAIProvider) {
            val chatExtra = parseChatExtraBody(inputJson, callWarnings)
            if (chatExtra.isNotEmpty()) {
                provider.chatExtraBody = chatExtra
                appliedExtras.put("extra_body_keys", JSONArray(chatExtra.keys.sorted()))
            }
            parseExtraHeaders(inputJson, callWarnings).let { hdrs ->
                if (hdrs.isNotEmpty()) {
                    provider.chatExtraHeaders = hdrs
                    appliedExtras.put("extra_headers_keys", JSONArray(hdrs.keys.sorted()))
                }
            }
            parseCustomEndpointPath(inputJson)?.let { path ->
                provider.absoluteEndpointOverride = path
                appliedExtras.put("custom_endpoint", path)
            }
        }

        // ── Dispatch ──
        val outputExt = req.optString("output_ext", "").ifEmpty { null }
        val openAI = provider as? com.rikkaminis.app.provider.openai.OpenAIProvider
        // [fix/audit3-1015 F-10] Set by the image route (auto probe). It rides
        // along in whatever result this run returns so :app — the process that
        // owns ProviderRepository/SharedPreferences — can persist it; the
        // worker never touches prefs.
        var imageEndpointCache: com.rikkaminis.app.data.model.ImageEndpointMode? = null

        // 0) Raw passthrough route. [fix/audit3-1015 F-03] This is where the
        // HTTP call is allowed to happen: ProviderBoundary rejects provider
        // calls in :app, so the app assembles the request (shared pure body
        // builder + shared envelope parser) and ships it here. The reply is NOT
        // parsed — the raw bytes ride back to :app, which owns --output/inline
        // shaping and the session-scoped file IO.
        val passthroughReq = req.optJSONObject("passthrough_request")
        if (passthroughReq != null) {
            if (openAI == null) {
                return@withModelExecutionCancellation JSONObject().put("error", "passthrough_unsupported")
                    .put("message", "passthrough mode requires an OpenAI-compatible provider instance")
                    .toString()
            }
            return@withModelExecutionCancellation try {
                val ptBody = passthroughReq.opt("body")?.takeIf { it != JSONObject.NULL } as? JSONObject
                val ptHeaders = LinkedHashMap<String, String>()
                passthroughReq.optJSONObject("headers")?.let { h ->
                    for (k in h.keys()) {
                        val v = h.opt(k)
                        if (v is String) ptHeaders[k] = v
                    }
                }
                ensureBeforeDispatch()
                val ptResult = openAI.rawPassthroughRequest(
                    endpoint = passthroughReq.optString("endpoint", "").ifEmpty { null },
                    method = passthroughReq.optString("method", "POST"),
                    headers = ptHeaders,
                    bodyObject = ptBody,
                )
                JSONObject()
                    .put("passthrough", true)
                    .put("http_status", ptResult.status)
                    .put("content_type", ptResult.contentType ?: JSONObject.NULL)
                    .put("endpoint_url", ptResult.url)
                    .put("bytes", ptResult.data.size)
                    .put("body_b64", Base64.encodeToString(ptResult.data, Base64.NO_WRAP))
                    .toString()
            } catch (t: Throwable) {
                if (isExplicitWorkerCancellation(cancelRace)) throw t
                JSONObject().put("error", "passthrough_failed")
                    .put("message", t.message ?: "passthrough request failed")
                    .toString()
            }
        }

        // 1) Image generation route. [fix/audit3-1015 F-10] The routing DECISION
        // is shared with the CLI side (`ModelUseProtocol.decideImageRoute`)
        // rather than an `outputExt` test here: this used to be the only image
        // routing that ran, and it (a) sent a pure image generator without `-o`
        // to the chat path, which cannot serve it, (b) dropped an input image
        // into a text-to-image call instead of declining the route, and
        // (c) fell through to chat on ANY failure, hiding terminal errors.
        val imageConfig = ModelUseProtocol.parseImageGenConfig(inputJson)
        val imageRoute = ModelUseProtocol.decideImageRoute(
            displayName = model.displayName,
            outputModalities = model.outputModalities.orEmpty(),
            outputExt = outputExt,
            hasInputImages = imageParts.isNotEmpty(),
            providerType = instance.providerType,
            credentialType = instance.credentialType,
            isOpenAiCompatibleProvider = openAI != null,
            imageEndpointMode = instance.imageEndpointMode,
            imageEndpointResolved = instance.imageEndpointResolved,
            endpointOverride = imageConfig.endpointOverride,
        )
        if (imageRoute is ModelUseProtocol.ImageRoute.Reject) {
            return@withModelExecutionCancellation JSONObject().apply {
                put("error", imageRoute.error)
                put("message", imageRoute.message)
                put("exit_code", 2)
            }.toString()
        }
        if (imageRoute is ModelUseProtocol.ImageRoute.Generate && openAI != null) {
            val prompt = imageConfig.prompt
                ?: messages.lastOrNull { it.role == com.rikkaminis.app.data.model.LLMMessage.Role.USER }
                    ?.content?.takeIf { it.isNotEmpty() }
                ?: ""
            if (prompt.isNotEmpty()) {
                // Apply image passthrough extras from inputJson.
                applyImagePassthrough(openAI, inputJson, callWarnings)
                // imagesGenerations (forced/pure/cached) → a failure is terminal;
                // auto → a route-missing 4xx is a cacheable "no Images API".
                val forced = imageRoute.mode == com.rikkaminis.app.data.model.ImageEndpointMode.imagesGenerations
                try {
                    ensureBeforeDispatch()
                    val imgResult = openAI.generateImage(prompt, imageConfig.n, imageConfig.size, imageConfig.quality)
                    if (!forced) {
                        imageEndpointCache = com.rikkaminis.app.data.model.ImageEndpointMode.imagesGenerations
                    }
                    return@withModelExecutionCancellation JSONObject().apply {
                        put("model", model.id)
                        put("text", imgResult.text)
                        imgResult.usage?.let { u ->
                            put("usage", JSONObject().apply {
                                put("input_tokens", u.inputTokens)
                                put("output_tokens", u.outputTokens)
                            })
                        }
                        put("media_files", JSONArray().apply {
                            imgResult.mediaAttachments.forEach { m ->
                                put(JSONObject().apply {
                                    put("type", m.type.value)
                                    put("mime_type", m.mimeType)
                                    put("data", android.util.Base64.encodeToString(m.data, android.util.Base64.NO_WRAP))
                                })
                            }
                        })
                        if (appliedExtras.length() > 0) put("applied_extras", appliedExtras)
                        if (callWarnings.isNotEmpty()) put("warnings", JSONArray(callWarnings))
                        imageEndpointCache?.let { put("image_endpoint_resolved", it.name) }
                        put("exit_code", 0)
                    }.toString()
                } catch (t: Throwable) {
                    if (isExplicitWorkerCancellation(cancelRace)) throw t
                    val routeMissing = !forced &&
                        (t is com.rikkaminis.app.data.model.LLMError.ProviderError ||
                            t is com.rikkaminis.app.data.model.LLMError.InvalidApiKey) &&
                        ModelUseProtocol.looksLikeEndpointMissing(t.message ?: "")
                    if (routeMissing) {
                        // Cache the answer and run the chat path below.
                        Log.i(TAG, "[image-route] auto probe → route missing — caching chat_completions")
                        imageEndpointCache = com.rikkaminis.app.data.model.ImageEndpointMode.chatCompletions
                        callWarnings.add("image_route_fallback: ${t.message}")
                    } else {
                        // Forced/pure mode, or a real error (auth/moderation/
                        // network) — surface it instead of falling through.
                        Log.w(TAG, "[image-route] image generation failed: ${t.message}", t)
                        val hint = ModelUseProtocol.imageParamHint(
                            displayName = model.displayName,
                            providerType = instance.providerType,
                            outputModalities = model.outputModalities.orEmpty(),
                        )
                        val base = t.message ?: "image_generation_failed"
                        return@withModelExecutionCancellation JSONObject().apply {
                            put("error", "image_generation_failed")
                            put("message", if (hint.isEmpty()) base else "$base\n\n$hint")
                            put("exit_code", 1)
                        }.toString()
                    }
                }
            }
        }

        // 2) Standard sendMessage path
        // [dv27-A02] Read the thinking level the same way the streaming path
        // does — through the ONE shared parser. This path never read
        // `thinking_level` at all, so every non-streamed offloaded request
        // fell back to the `LLMProvider.sendMessage` default (OFF): the
        // dispatcher serialized the level, the worker dropped it, and the
        // model ran with reasoning explicitly disabled.
        val thinkingLevel = thinkingLevelFromWire(req.optString("thinking_level", ""))
        val response = try {
            ensureBeforeDispatch()
            provider.sendMessage(
                    messages = messages,
                    systemPrompt = systemPrompt,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    imageParts = imageParts,
                    // [fix/audit-s3m1] tools now parsed and forwarded, matching
                    // the streaming path (:1001) — the dispatcher serializes
                    // tools (buildRequestJson :140) but this call site dropped
                    // them, so non-streaming function-calling turns ran with
                    // an empty tool surface.
                    tools = parseToolsJson(req.optJSONArray("tools")),
                    thinkingLevel = thinkingLevel,
                )
        } catch (e: Throwable) {
            Log.w(TAG, "sendMessage failed: ${e.message}", e)
            return@withModelExecutionCancellation nonStreamingFailureResult(e, cancelRace, imageEndpointCache?.name)
        }

        return@withModelExecutionCancellation buildNonStreamingResult(
            model.id, response, appliedExtras, callWarnings, imageEndpointCache,
        )

                    },
                    publish = { completed -> writeResultAtomically(dir, completed) },
                )
            }
        } catch (t: Throwable) {
            if (isExplicitWorkerCancellation(cancelRace)) throw ModelExecutionStopException()
            throw t
        }
    }

    /**
     * Streaming execution path (direction A chat-offload primary path).
     *
     * Protocol (see ChatStreamOffloadHandler):
     *  - Reads request from [dir]/request.json with `"streaming":true`.
     *  - Calls provider.streamMessage(...) and appends every chunk to [dir]/[STREAM_FILE] as one JSON line.
     *  - On clean completion: appends [DONE_LINE] + writes result.json.
     *  - On failure: appends a `{"type":"error",...}` line + writes result.json error. Never fabricates Finished.
     *  - On cancel (main process creates [dir]/[CANCEL_FILE]): aborts the stream, writes an error line so
     *    the client's Flow terminates (hardened-3: cancellation propagation).
     */
    private fun executeStreamingRun(req: JSONObject, dir: File, carriedApiKey: String = "") {
        val streamFile = File(dir, STREAM_FILE)
        val cancelFile = File(dir, CANCEL_FILE)
        val runId = runIdOf(dir)
        var output: java.io.BufferedWriter? = null
        // NOTE: the worker liveness heartbeat (liveness.beat) is owned by the
        // caller's request-thread (see onStartCommand) and beats the whole run's
        // life — INCLUDING this streaming window. It is not restarted here.
        try {
            // TF-H: only after the stream file is successfully opened do we
            // publish `worker.ready` for this run — ready now means the request
            // thread actually started and the client can expect chunks.
            output = java.io.BufferedWriter(java.io.OutputStreamWriter(java.io.FileOutputStream(streamFile, true)))
            ModelExecutionRunDir.writeReady(dir)
            ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.REQUEST_ACCEPTED, "stream file opened", runId = runId)
            val appendLine = { line: String ->
                output!!.append(line).append('\n')
                output!!.flush()
            }
            // [ISSUE-12a] `req` arrives pre-parsed (CapturedRequestBody) — this
            // path used to re-parse the same multi-MB body a second time.
            // [T-worker-thinking-rules-restore] Same per-request snapshot as executeRun —
            // the streaming path is the main chat path, where the sensenova clamp bug
            // was observed live.
            val requestThinkingRules = decodeThinkingRules(req)

            // ── Reconstruct ProviderInstance (mirrors executeRun) ──
            val instance = com.rikkaminis.app.data.model.ProviderInstance(
                id = req.optString("instance_id", "remote"),
                label = req.optString("instance_label", "remote"),
                providerType = safeEnum(
                    req.optString("provider_type", "openAI"),
                    com.rikkaminis.app.data.model.ProviderType.openAI,
                ),
                credentialType = safeEnum(
                    req.optString("credential_type", "apiKey"),
                    com.rikkaminis.app.data.model.ProviderCredential.apiKey,
                ),
                customBaseURL = req.optString("base_url", "").ifEmpty { null },
                appendV1Suffix = req.optBoolean("append_v1", true),
                customUserAgent = req.optString("user_agent", "").ifEmpty { null },
                useResponsesAPI = req.optBoolean("use_responses_api", false),
                imageEndpointMode = safeEnum(
                    req.optString("image_endpoint_mode", "auto"),
                    com.rikkaminis.app.data.model.ImageEndpointMode.auto,
                ),
                imageEndpointResolved = req.optString("image_endpoint_resolved", "").let {
                    if (it.isNotEmpty()) safeEnumOrNull<com.rikkaminis.app.data.model.ImageEndpointMode>(it) else null
                },
                azureMode = req.optBoolean("azure_mode", false),
                pinned = false,
            )

            // ── Reconstruct LLMModel ──
            val model = com.rikkaminis.app.data.model.LLMModel(
                id = req.getString("model_id"),
                displayName = req.optString("model_display_name", req.getString("model_id")),
                provider = req.optString("model_provider", instance.providerType.name),
                inputModalities = jsonStrList(req.optJSONArray("input_modalities")),
                outputModalities = jsonStrList(req.optJSONArray("output_modalities")),
                contextWindow = req.optInt("context_window", 0).takeIf { it > 0 },
                // [P0-worker-max-output-tokens] Mirror of the write side in
                // ModelExecutionDispatcher — see the note there. Absent key keeps the
                // "no declared ceiling" semantics (null), which is what
                // effectiveMaxOutputTokens turns into the provider default.
                maxOutputTokens =
                    if (req.has("max_output_tokens")) req.getInt("max_output_tokens") else null,
                // [T-worker-reasoning-metadata] Present only when the dispatcher had a
                // value; absent keeps the pre-fix "unknown" semantics (null), which is what
                // a model with no catalog entry gets. Echo-gate inputs — see the
                // write-side comment in ModelExecutionDispatcher.
                supportsReasoning =
                    if (req.has("supports_reasoning")) req.getBoolean("supports_reasoning") else null,
                interleavedReasoningField =
                    req.optString("interleaved_reasoning_field", "").ifEmpty { null },
                // [FIX-1 / F-198] Mirror of the write side in
                // ModelExecutionDispatcher — see the long note there. Absent key
                // keeps the "catalog never said" null semantics.
                reasoningEffortValues = req.optJSONArray("reasoning_effort_values")
                    ?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it, "").ifEmpty { null } } },
                declaresNoEffortTiers =
                    if (req.has("declares_no_effort_tiers")) req.getBoolean("declares_no_effort_tiers") else null,
            )

            // ── Reconstruct messages ──
            val messages = readStreamingMessages(req.optJSONArray("messages"))
            val systemPrompt = req.optString("system_prompt", "").ifEmpty { null }
            val maxTokens = req.optInt("max_tokens", 4096)
            val temperature = if (req.has("temperature")) {
                req.optDouble("temperature", Double.NaN).takeIf { !it.isNaN() }
            } else null
            val imageParts = jsonObjList(req.optJSONArray("image_parts")).map { obj ->
                com.rikkaminis.app.data.model.LLMMessage.ImagePart(
                    // [dv21-A06] The streaming entry used the strict RFC 4648 decoder
                    // with no guard: a wrapped payload threw out of the run and a
                    // malformed one killed the whole stream.
                    data = OffloadWireBase64.decode(obj.optString("data", "")) ?: ByteArray(0),
                    mimeType = obj.optString("mime_type", "image/png"),
                    linuxPath = obj.optString("linux_path", "").ifEmpty { null },
                )
            }
            val tools = parseToolsJson(req.optJSONArray("tools"))
            // [T-thinking-off-omitted-key] thinking_level is deliberately OMITTED
            // from the request JSON when OFF (ModelExecutionDispatcher: "don't
            // serialize defaults"). optString returns "" for a missing key, and
            // the strict safeEnum (T-model-exec-strict-enum) treats "" as an
            // UNKNOWN value and throws — so a thinking-OFF turn never reached
            // HTTP and died as "unknown t0 value: " with 3 retries + failover
            // all failing the same way. The key ABSENT means OFF, exactly what
            // the default parameter expresses. A present-but-unparseable value
            // (newer enum case from a main-process-only build) still throws —
            // that strict contract is unchanged.
            val thinkingLevel = thinkingLevelFromWire(req.optString("thinking_level", ""))

            // ── API key: carried on the Intent, else EncryptedSharedPreferences ──
            // [T-worker-key-intent-handoff] Same precedence as executeRun: a
            // carried key wins verbatim and suppresses the freshness abort.
            // [T-stale-apikey-worker-cache] Fallback guard only: if the
            // main process saved a new key after this worker was born, our
            // cached prefs map is stale — abort so the client's retry spawns a
            // fresh process that reads the new key. See WorkerKeyFreshness.
            // [feat/provider-exec-concurrency] The abort is NO LONGER an
            // immediate killProcess (that would sever a concurrent sibling
            // stream holding another slot): it poisons the worker (admission
            // check rejects new requests with a typed transient error) and
            // schedules a delayed drain reap. THIS run must therefore emit
            // its own terminal evidence — transient error line + result — so
            // the client classifies it as auto-retryable and re-dispatches
            // (onto a fresh worker that reads the new key), never as a
            // silent worker death.
            if (staleKeyAbortNeeded(carriedApiKey)) {
                abortOnStaleKeyCache(runId, dir)
                appendLine(ChatStreamJsonl.errorLine(WorkerKeyFreshness.STALE_KEY_CACHE, ChatStreamErrorPolicyKind.KIND_TRANSIENT))
                writeResultAtomically(dir, JSONObject().apply {
                    put("error", WorkerKeyFreshness.STALE_KEY_CACHE)
                    put("exit_code", 2)
                }.toString())
                return
            }
            val apiKey = WorkerKeyHandoff.pickKey(carriedApiKey) {
                try {
                    com.rikkaminis.app.util.EncryptedPrefsFactory.safeCreate(this, "provider_secrets")
                        .getString("apikey_${instance.id}", null)
                } catch (_: Exception) { null }
            }
            ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.REQUEST_PARSED, "streaming=true model=${model.id}", runId = runIdOf(dir))
            if (apiKey.isEmpty()) {
                appendLine(ChatStreamJsonl.errorLine("missing_api_key", ChatStreamErrorPolicyKind.KIND_INVALID_KEY))
                writeResultAtomically(dir, JSONObject().apply {
                    put("error", "missing_api_key")
                    put("message", "No API key configured for ${instance.label}.")
                    put("exit_code", 2)
                }.toString())
                return
            }

            // ── Provider ──
            @Suppress("UNCHECKED_CAST")
            val provider = com.rikkaminis.app.provider.ProviderFactory.create(
                instance, apiKey, model, this, requestThinkingRules,
            )
            // [FIX-1 / F-191] Stamp the Enhanced Cache toggle onto the provider
            // that actually sends the request. Previously this stamp lived only
            // in AgentLoopEngine, on the MAIN-process provider object — which
            // never performs the call, because this path always offloads. So
            // `ephemeralCacheControl()` always took the 5-minute branch and the
            // `extended-cache-ttl-2025-04-11` beta header was never sent, while
            // the UI showed the toggle as on with no log and no warning.
            // Non-Anthropic providers ignore the cast (same as the main-process
            // site did).
            if (req.optBoolean("enhanced_cache", false)) {
                (provider as? com.rikkaminis.app.provider.anthropic.AnthropicProvider)
                    ?.enhancedCache = true
            }
            // [fix/r2-fastmode-1119 / F-19] Tri-state, streaming site — deliberately
            // a SECOND, independent assembly point (see the non-streaming site in
            // executeRun). Fixing only one of them leaves the other silently sending
            // the stale tier, which is exactly why the previous branch registered
            // this finding instead of half-fixing it. `has()` keeps an absent key
            // meaning "old caller → use this process's cache".
            if (req.has("fast_mode")) {
                (provider as? com.rikkaminis.app.provider.openai.OpenAIProvider)
                    ?.fastModeOverride = req.optBoolean("fast_mode")
            }
            ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.PROVIDER_BUILT, "provider=${instance.providerType}", runId = runIdOf(dir))
            kotlinx.coroutines.runBlocking {
                // [fix/zero-chunk-cancel] User-cancel watcher for the pre-chunk
                // window.
                //
                // Everything below only reacts to a chunk ARRIVING: the
                // in-collect check needs one to run at all. A wedged upstream
                // that accepted the request and sends nothing therefore left
                // the turn uncancellable for the whole 30-minute budget —
                // measured on-device 2026-09-21 13:51:50: a 255 KB body went
                // out, the HTTP proxy returned no headers for 60 s, and the
                // user's tap-to-stop did nothing (they recovered only by
                // switching proxies, which changed the TCP path).
                //
                // This watcher polls the same cancel file independently of
                // chunk arrival and cancels THIS job. Cancelling it propagates
                // to the collecting coroutine, which reaches the provider's
                // cancellation bridge and closes the socket — the only thing
                // that unblocks a wedged read. Measured with the real nesting
                // and a real wedged server: 335ms vs 60018ms without.
                //
                // Note the failure modes already ruled out by experiment:
                // cancelling the OUTER job (onStartCommand's runBlocking) does
                // not reach this nested runBlocking, and neither does cancelling
                // the inner job alone unless the provider bridge exists. Both
                // halves are required; each is useless alone.
                // Captured OUTSIDE the launch: inside it, the context's Job is
                // the watcher's own, and cancelling that would be a no-op.
                val collectJob = currentCoroutineContext()[Job]!!
                val cancelWatcher = launch {
                    while (true) {
                        if (cancelFile.exists()) {
                            ModelExecutionRunLog.log(
                                dir, android.os.Process.myPid(),
                                ModelExecutionRunLog.Phase.STREAM_ERROR,
                                "cancel observed by watcher (pre-chunk phase)", runId = runIdOf(dir),
                            )
                            collectJob.cancel(ModelExecutionCancelledException())
                            return@launch
                        }
                        delay(CANCEL_POLL_MS)
                    }
                }
                try {
                // [worker-first-chunk-guard] Wrap provider streaming in a bounded
                // first-chunk timeout. A wedged/absent upstream must not hang the
                // worker silently past the client five-second death grace (which would
                // classify the still-alive worker as DEAD and enter a retry loop).
                // Cancellation is ALSO checked at this boundary: the old in-collect
                // check alone left a pre-first-chunk stall UNcancellable (loop body
                // never ran).
                // 2026-08-25: reasoning/thinking runs get a 30-minute absolute
                // first-chunk ceiling. A thinking model legitimately stays
                // silent for many minutes before its first visible text (Codex
                // Responses sits 2:50–3:10 dead-air between reasoning and text
                // deltas; users report 10–20 min). The old 30/45s route budget
                // force-killed those at a repeatable wall-clock boundary
                // ("provider produced no first chunk within 45000ms"). The 30-min
                // budget stays finite to bound a truly wedged upstream; worker
                // liveness in the interim is proven by the liveness.beat heartbeat.
                //
                // 2026-08-26 (fix/long-generation-timeouts): the generous ceiling
                // is now the budget for ALL generation streams, thinking or not.
                // A long non-thinking generation (assembling a large deliverable,
                // a big-context late-turn call) legitimately sits silent before
                // its first chunk for the same reason a reasoning model does, and
                // provider silence is not a reliable dead-signal anywhere on the
                // generation path (Codex is silent 2:50–3:10 WITHOUT reasoning and
                // with NO keep-alive bytes). Keying the budget on the thinking
                // feature flag re-exposed non-thinking long writes to 45s kills.
                val firstChunkTimeoutMs =
                    FirstChunkTimeoutPolicy.decideGenerationTimeoutSec(
                        customBaseURL = instance.customBaseURL,
                    ) * 1000L
                val first = withTimeoutOrNull(firstChunkTimeoutMs) {
                    // Pre-check cancel before starting the cold flow: the main
                    // process may have cancelled while we built the provider.
                    if (cancelFile.exists()) throw ModelExecutionCancelledException()
                    // STARTED here (before .collect) so the death classifier can tell
                    // "never reached HTTP" (BEFORE_READY) from "reached, no output".
                    var httpMarked = false
                    ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.HTTP_STARTED, "streaming activate model=${model.id}", runId = runIdOf(dir))
                    try {
                        provider.streamMessage(
                            messages = messages,
                            systemPrompt = systemPrompt,
                            maxTokens = maxTokens,
                            temperature = temperature,
                            // [fix/audit-s2h1] Non-streaming executeRun (:753) passes
                            // imageParts but this streaming call site omitted it —
                            // the dispatcher serializes image_parts (buildRequestJson),
                            // the worker parsed them (:886) and then dropped them,
                            // so streaming turns with user images silently lost the
                            // images and the model only saw the text.
                            imageParts = imageParts,
                            tools = tools,
                            thinkingLevel = thinkingLevel,
                        ).collect { chunk ->
                            if (cancelFile.exists()) throw ModelExecutionCancelledException()
                            if (!httpMarked) {
                                httpMarked = true
                                ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.FIRST_CHUNK, "first_chunk", runId = runIdOf(dir))
                            }
                            appendLine(ChatStreamJsonl.encode(chunk))
                        }
                    } catch (t: Throwable) {
                        // TF-I P0-D: publish the identity probe on failure so a
                        // subsequent "worker died" is attributed to real death (we
                        // threw here) vs probe mismatch.
                        Log.w(TAG, "streamMessage threw: ${t.message}", t)
                        throw t
                    }
                }
                if (first == null) {
                    // No first chunk within the route-aware budget. Surface as a
                    // stream error so the client stops polling instead of
                    // misclassifying a LIVE worker as DEAD after its 5s grace.
                    // (A cancel landing mid-window treats the run the same way.)
                    ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.STREAM_ERROR, "first_chunk_timeout", runId = runIdOf(dir))
                    throw ModelStreamErrorException("provider produced no first chunk within ${firstChunkTimeoutMs}ms (hadChunks=false)", hadChunks = false)
                }
                } finally {
                    // [fix/zero-chunk-cancel] Stop the watcher on EVERY exit
                    // path — normal completion, provider error, or its own
                    // cancellation. Without this it would outlive the run and
                    // keep polling a directory the client may delete.
                    cancelWatcher.cancel()
                }
            }
            appendLine(ChatStreamJsonl.DONE_LINE)
            ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.STREAM_DONE, runId = runIdOf(dir))
            writeResultAtomically(dir, JSONObject().apply {
                put("ok", true)
                put("streaming", true)
            }.toString())
            ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.RESULT_COMMITTED, "stream_result_ok", runId = runIdOf(dir))
            Log.i(TAG, "stream done, pid=${android.os.Process.myPid()}")
        } catch (t: Throwable) {
            val cancelled = t is ModelExecutionCancelledException
            Log.w(TAG, "stream failed: ${t.message}", t)
            ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.STREAM_ERROR, t.message ?: t.javaClass.simpleName, runId = runId)
            // [fix/stream-error-silent-recovery] Stamp a machine-readable kind
            // on the error line: the client's engine can then auto-retry
            // transient failures (network drop / relay reset) instead of
            // surfacing a hard banner. kindForLlmError walks the cause chain,
            // so provider-layer `cancel("Stream error", cause=NetworkError)`
            // still resolves to "network" after unwrapping.
            val errKind = ChatStreamErrorPolicyKind.of(t)
            // [TF-B cancel contract] Acknowledge a cancel before the client may
            // delete the dir.
            if (cancelled) {
                runCatching { ModelExecutionMailbox.writeCancelAck(dir) }
            }
            try {
                output?.let { out ->
                    out.append(ChatStreamJsonl.errorLine(t.message ?: "stream_failed", errKind)).append('\n')
                    out.flush()
                }
            } catch (_: Throwable) {}
            try {
                writeResultAtomically(dir, JSONObject().apply {
                    if (cancelled) put("cancelled", true)
                    put("error", "stream_failed")
                    put("message", t.message ?: "unknown")
                    put("exit_code", 1)
                }.toString())
            } catch (_: Throwable) {}
        } finally {
            try { output?.close() } catch (_: Throwable) {}
            // TF-I: the ACK barrier is deliberately NOT waited here. It blocks
            // up to STREAM_CLIENT_ACK_TIMEOUT_MS, and if it ran inside the
            // executionMutex (this function is called from the locked region)
            // a following request's thread would starve behind it for the whole
            // 15s — the TF-H root cause next to the false-DEAD classification.
            // the caller (onStartCommand) waits the barrier OUTSIDE the mutex,
            // so 'provider one at a time' still holds while ACK-waiting and a
            // newly-arrived request can acquire the lock immediately.
        }
    }

    /**
     * TF-G: the streaming worker's quiescence barrier.
     *
     * 1. Write the terminal marker (atomic tmp→fsync→rename) — the data
     *    barrier: every run-dir file is durable once this returns, so the
     *    client can fully consume the stream regardless of what happens next.
     * 2. Mark the response un-acked (unacked=1) — `finishRequest` must NOT
     *    self-reap while this request is outstanding.
     * 3. Wait (bounded) for the client's client.ack. The client writes it in
     *    its stream finally AFTER it read the terminal/result, so on the
     *    healthy path the ack arrives within a few polls.
     * 4. On ack: unacked→0, log "client ack seen", return — `finishRequest`
     *    will see a genuinely quiescent worker and self-reap.
     * 5. On timeout: we do NOT fake quiescence (unacked stays 1, so
     *    `finishRequest`'s `shouldKill` is false and it leaves the process
     *    alive); we schedule a "controlled drain" reap after
     *    [STREAM_DRAIN_GRACE_MS] — the terminal data barrier already made the
     *    output durable, so a crashed client cannot lose data and the worker
     *    can safely go (reclaiming its native heap) rather than leak as an
     *    orphan forever.
     */
    private fun awaitStreamAckBarrier(dir: File) {
        val pid = android.os.Process.myPid()
        val runId = runIdOf(dir) ?: ""
        // TF-H: per-run ACK token — the worker is NOT quiescent while this run
        // holds one. Terminal is deliberately NOT written here; it is written
        // only in the locked finalizer after this barrier returns (or after
        // the ack timeout), so final-state and terminal ordering stay correct.
        val token = AtomicBoolean(true)
        pendingAckTokens[runId] = token
        val deadline = System.currentTimeMillis() + STREAM_CLIENT_ACK_TIMEOUT_MS
        var ackSeen = false
        while (System.currentTimeMillis() < deadline) {
            if (ModelExecutionRunDir.clientAckPresent(dir)) { ackSeen = true; break }
            try { Thread.sleep(ACK_POLL_MS) } catch (_: InterruptedException) { break }
        }
        if (ackSeen) {
            releaseAckToken(runId)
            Log.i(TAG, "client ack seen, pid=$pid")
            ModelExecutionRunLog.log(dir, pid, ModelExecutionRunLog.Phase.CLIENT_ACK_SEEN, runId = runId)
        } else {
            // Timeout: DO NOT release the token here. Leave the run holding an
            // unacked ACK so the locked finalizer does not see quiescence; a
            // controlled drain thread re-checks and (only terminal + genuinely
            // idle) reaps after its grace.
            Log.w(
                TAG,
                "client ack timeout (${STREAM_CLIENT_ACK_TIMEOUT_MS}ms) — " +
                    "holding ack token for runId=$runId; controlled drain in $STREAM_DRAIN_GRACE_MS ms, " +
                    "pid=$pid",
            )
            scheduleControlledDrain(dir, runId)
        }
    }

    /**
     * TF-H: fire-and-forget controlled-drain reap for a streaming worker whose
     * client.ack never arrived (client likely crashed / network dropped). The
     * terminal data barrier is already durable, so after a grace period we
     * reap the process (returning native heap) instead of leaking as an
     * orphan. A concurrent/next request revives the process via onStartCommand
     * before this fires; we re-check activeRequests + terminal before killing
     * so we never kill in-flight or pre-terminal work.
     */
    private fun scheduleControlledDrain(dir: File, runId: String?) {
        val deadline = System.currentTimeMillis() + STREAM_DRAIN_GRACE_MS
        val drainedAt = System.currentTimeMillis()
        val genAtSchedule = requestGeneration.get()
        Thread {
            try {
                while (System.currentTimeMillis() < deadline) {
                    // Late client ack during the grace: stop — the normal
                    // locked finalizer will reap. (Token released by finally.)
                    if (ModelExecutionRunDir.clientAckPresent(dir)) {
                        Log.i(TAG, "late client ack — controlled drain cancelled")
                        return@Thread
                    }
                    Thread.sleep(200)
                }
                // Only reap under the lifecycle lock, with terminal present and
                // genuinely idle; do NOT kill a new request or an un-acked run.
                var reaped = false
                synchronized(lifecycleLock) {
                    // [S4-ack-token-leak] THE token release for this drain, and
                    // it MUST be the first statement here — every branch below
                    // early-returns, and the pending-work check at the bottom
                    // reads this very map. The old code released AFTER the stale
                    // check, so a stale drain leaked its token permanently:
                    // `pendingAckTokens` then only grew, `isQuiescent()` (which
                    // requires unacked == 0) could never hold again, and the
                    // worker outlived every request it served. Measured on
                    // device 2026-09-21: pid 20731 alive 3h54m across 1492
                    // requests with pendingAck pinned at 9-11, against 310
                    // sibling pids that each died after one request; the same
                    // window logged 14x `controlled drain stale` (11 of them in
                    // 20731) and 4x `controlled drain aborted: active/queued/
                    // pending work present` — the aborts being drains of LATER
                    // runs poisoned by the leaked token of an earlier one.
                    //
                    // Unconditional is correct, and matches the author's own
                    // ordering: the pre-existing release point was already
                    // BEFORE the terminal-absent branch, so "keep worker alive
                    // when the stream was cut before any result" never depended
                    // on this token — that branch only means "do not self-reap
                    // from THIS thread". The token's sole job is to block a
                    // quiescence snapshot taken while this run is still
                    // outstanding, and `finishRequestLocked` — which already ran
                    // immediately after the ack barrier — was that snapshot.
                    runId?.let { releaseAckToken(it) }
                    // A newer request may have arrived; our drain window is stale.
                    if (requestGeneration.get() != genAtSchedule) {
                        Log.w(
                            TAG,
                            "controlled drain stale (gen ${requestGeneration.get()} != $genAtSchedule) " +
                                "— released ack token for runId=$runId, leaving to new request",
                        )
                        return@synchronized
                    }
                    // If the run dir is gone, nothing more to write; only the
                    // general sweep may reap it.
                    if (!dir.isDirectory) return@synchronized
                    if (!ModelExecutionRunDir.terminalPresent(dir)) {
                        // Data is durable only once result.json exists. The
                        // client may still be waiting on terminal to delete; if
                        // we have result.json, write terminal now (client has
                        // the data) and then reap when idle. Otherwise the
                        // stream was cut before any result — keep worker alive.
                        if (File(dir, ModelExecutionMailbox.FILE_RESULT).exists()) {
                            ModelExecutionRunDir.writeTerminal(dir)
                        } else {
                            Log.w(TAG, "controlled drain aborted: terminal absent and no result — worker kept alive")
                            return@synchronized
                        }
                    }
                    if (activeRequests.get() > 0 || queuedRequests.get() > 0 || pendingAckTokens.isNotEmpty()) {
                        Log.w(TAG, "controlled drain aborted: active/queued/pending work present")
                        return@synchronized
                    }
                    Log.w(TAG, "controlled drain reap (ack unconsumed, waited ${System.currentTimeMillis() - drainedAt}ms), pid=${android.os.Process.myPid()}")
                    ModelExecutionRunLog.log(dir, android.os.Process.myPid(), ModelExecutionRunLog.Phase.SELF_REAP, "controlled_drain", runId = runIdOf(dir))
                    selfReap()
                    reaped = true
                }
                if (reaped) return@Thread
            } catch (_: Throwable) {
                // Swallowed by design (best-effort drain) — the finally below
                // still has to release the token.
            } finally {
                // Belt-and-braces: the primary release is the first statement
                // inside the lock above. This covers the paths that never reach
                // it (an InterruptedException inside the grace loop, or any
                // throw before `synchronized`), which the bare `catch` would
                // otherwise turn into another permanent leak. Idempotent:
                // releaseAckToken is a map remove, so on the normal path this is
                // a no-op.
                runId?.let { releaseAckToken(it) }
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * Thrown when the main process asks us to cancel an in-flight stream.
     *
     * [F-177] Extends `CancellationException`, not `RuntimeException`.
     *
     * This exception is thrown from the worker's COLLECTOR body (:1280/:1301)
     * while the provider's `callbackFlow` producer is running on that same
     * dispatcher, so the producer's `catch` sees the kotlinx wrapper
     * `CancellationException: Channel was consumed, consumer had failed` with
     * this exception in `cause`. As a plain RuntimeException that wrapper is
     * indistinguishable from a genuine mid-stream failure, and the provider
     * logged a *user cancel* as `stream parse exception` (12–25×/day = 57% of
     * a day's ERROR lines) and classified it as `LLMError.Unknown`.
     *
     * Typing it as a CancellationException makes the intent explicit at the
     * type level, so the provider can tell "the consumer asked us to stop" from
     * "the stream broke" (measured in exp_f177o: without this change the
     * provider-side classification alone cannot fire, because the wrapper's
     * `cause` is non-null).
     *
     * Safety: this is thrown inside the worker's own `runBlocking` and caught
     * there, and the worker is not a child of any coroutine that this would
     * cancel — measured in exp_f177h/exp_f177n: the enclosing job stays active
     * (`isActive=true`, suspending calls and nested launches keep working), and
     * `t is ModelExecutionCancelledException` at :1334 still matches, so the
     * `cancelled` flag / cancel-ack contract is unchanged.
     */
    private class ModelExecutionCancelledException : kotlinx.coroutines.CancellationException("cancelled")

    internal fun readNonStreamingMessages(wireMessages: JSONArray?): List<com.rikkaminis.app.data.model.LLMMessage> =
        jsonObjList(wireMessages).mapIndexed { index, obj ->
            com.rikkaminis.app.data.model.LLMMessage(
                role = try {
                    com.rikkaminis.app.data.model.LLMMessage.Role.valueOf(
                        obj.getString("role").uppercase()
                    )
                } catch (_: Exception) {
                    com.rikkaminis.app.data.model.LLMMessage.Role.USER
                },
                content = obj.optString("content", ""),
                // [T-worker-reasoning-content-roundtrip] Read back the
                // reasoning_content serialized by ModelExecutionDispatcher —
                // WITHOUT this, every offloaded request (chat streaming /
                // titles / compaction / QuickTest) loses the assistant turns'
                // captured reasoning, and DeepSeek V4 (thinking on +
                // tool_calls in history) 400s with "The 'reasoning_content'
                // in the thinking mode must be passed back to the API".
                // Empty string is meaningful (field-presence signal) — only
                // a MISSING key maps to null.
                reasoningContent = obj.optString("reasoning_content", "").let {
                    if (it.isEmpty() && !obj.has("reasoning_content")) null else it
                },
                // [fix/audit-s3m1] Non-streaming executeRun now parses
                // contentParts exactly like the streaming path (:870) — the
                // dispatcher serializes contentParts (buildRequestJson :95),
                // and previously tool results / images carried as parts were
                // silently dropped here, so non-streaming turns (title
                // generation / compaction / QuickTest) saw text only.
                contentParts = parseContentParts(obj),
                anthropicReplay = AnthropicReplayIpc.messageReplay(wireMessages, index),
                audioParts = jsonObjList(obj.optJSONArray("audio_parts")).mapNotNull { a ->
                    val b64 = a.optString("data", "")
                    if (b64.isEmpty()) null
                    else com.rikkaminis.app.data.model.LLMMessage.AudioPart(
                        format = a.optString("format", "wav"),
                        base64Data = b64,
                    )
                },
            )
        }

    internal fun readStreamingMessages(wireMessages: JSONArray?): List<com.rikkaminis.app.data.model.LLMMessage> =
        jsonObjList(wireMessages).mapIndexed { index, obj ->
            com.rikkaminis.app.data.model.LLMMessage(
                role = try {
                    com.rikkaminis.app.data.model.LLMMessage.Role.valueOf(
                        obj.getString("role").uppercase()
                    )
                } catch (_: Exception) {
                    com.rikkaminis.app.data.model.LLMMessage.Role.USER
                },
                content = obj.optString("content", ""),
                // [T-worker-reasoning-content-roundtrip] Same read-back as
                // executeRun: missing key → null, present (even "") → keep.
                // See the full rationale at the executeRun reconstruction.
                reasoningContent = obj.optString("reasoning_content", "").let {
                    if (it.isEmpty() && !obj.has("reasoning_content")) null else it
                },
                contentParts = parseContentParts(obj),
                anthropicReplay = AnthropicReplayIpc.messageReplay(wireMessages, index),
                audioParts = jsonObjList(obj.optJSONArray("audio_parts")).mapNotNull { a ->
                    val b64 = a.optString("data", "")
                    if (b64.isEmpty()) null
                    else com.rikkaminis.app.data.model.LLMMessage.AudioPart(
                        format = a.optString("format", "wav"),
                        base64Data = b64,
                    )
                },
            )
        }

    internal fun buildNonStreamingResult(
        modelId: String,
        response: com.rikkaminis.app.data.model.LLMResponse,
        appliedExtras: JSONObject,
        callWarnings: List<String>,
        imageEndpointCache: com.rikkaminis.app.data.model.ImageEndpointMode?,
    ): String = AnthropicReplayIpc.encodeResult(JSONObject().apply {
        put("model", modelId)
        put("text", response.text)
        response.stopReason?.let { put("stop_reason", it) }
        response.usage?.let { u ->
            put("usage", JSONObject().apply {
                put("input_tokens", u.inputTokens)
                put("output_tokens", u.outputTokens)
            })
        }
        put("media_files", JSONArray().apply {
            response.mediaAttachments.forEach { m ->
                put(JSONObject().apply {
                    put("type", m.type.value)
                    put("mime_type", m.mimeType)
                    put("data", java.util.Base64.getEncoder().encodeToString(m.data))
                })
            }
        })
        if (appliedExtras.length() > 0) put("applied_extras", appliedExtras)
        if (callWarnings.isNotEmpty()) put("warnings", JSONArray(callWarnings))
        // [fix/audit3-1015 F-10] The auto probe's answer rides home with the
        // chat result; :app persists it (this process must not touch prefs).
        imageEndpointCache?.let { put("image_endpoint_resolved", it.name) }
        put("exit_code", 0)
    }, response.anthropicReplay)

    private fun parseContentParts(o: JSONObject): List<com.rikkaminis.app.data.model.AgentContentPart> {
        val parts = mutableListOf<com.rikkaminis.app.data.model.AgentContentPart>()
        o.optJSONArray("contentParts")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                when (getString(p, "kind").lowercase()) {
                    "tooluse" -> {
                        val id = getString(p, "toolUseId").ifBlank { getString(p, "id") }
                        val name = getString(p, "name")
                        val arguments = p.optJSONObject("arguments") ?: JSONObject()
                        parts.add(com.rikkaminis.app.data.model.AgentContentPart.ToolUse(id = id, name = name, input = arguments))
                    }
                    "toolresult" -> {
                        val id = getString(p, "toolUseId").ifBlank { getString(p, "id") }
                        val name = getString(p, "name")
                        val error = p.optBoolean("isError", false)
                        val content = getString(p, "content")
                        val imageData: ByteArray? = p.optString("imageDataB64").takeIf { it.isNotBlank() }
                            ?.let { OffloadWireBase64.decode(it) }
                        val imageMimeType = getString(p, "imageMimeType").ifEmpty { null }
                        val imageLinuxPath = getString(p, "imageLinuxPath").ifEmpty { null }
                        parts.add(com.rikkaminis.app.data.model.AgentContentPart.ToolResult(
                            id = id,
                            name = name,
                            content = content,
                            isError = error,
                            imageData = imageData,
                            imageMimeType = imageMimeType,
                            imageLinuxPath = imageLinuxPath,
                        ))
                    }
                    "image", "imagedata" -> {
                        val b64 = getString(p, "b64Data")
                        val data = OffloadWireBase64.decode(b64) ?: ByteArray(0)
                        val mimeType = getString(p, "mimeType").ifEmpty { "image/png" }
                        val linuxPath = getString(p, "linuxPath").ifEmpty { null }
                        parts.add(com.rikkaminis.app.data.model.AgentContentPart.ImageData(data = data, mimeType = mimeType, linuxPath = linuxPath))
                    }
                    "text" -> parts.add(com.rikkaminis.app.data.model.AgentContentPart.Text(getString(p, "text")))
                }
            }
        }
        return parts
    }

    private fun parseToolsJson(arr: JSONArray?): List<com.rikkaminis.app.data.model.AgentToolDefinition> {
        if (arr == null) return emptyList()
        val out = mutableListOf<com.rikkaminis.app.data.model.AgentToolDefinition>()
        for (i in 0 until arr.length()) {
            val t = arr.getJSONObject(i)
            val params = linkedMapOf<String, com.rikkaminis.app.data.model.AgentToolParam>()
            t.optJSONObject("parameters")?.let { ps ->
                ps.keys().forEach { k ->
                    val v = ps.getJSONObject(k)
                    params[k] = com.rikkaminis.app.data.model.AgentToolParam(
                        type = getString(v, "type"),
                        description = getString(v, "description"),
                        enumValues = v.optJSONArray("enum")?.let { e -> (0 until e.length()).map { e.getString(it) } },
                    )
                }
            }
            val required = jsonStrList(t.optJSONArray("required"))
            val propertyOrdering = t.optJSONArray("property_ordering")?.let { e -> (0 until e.length()).map { e.getString(it) } }
            out.add(com.rikkaminis.app.data.model.AgentToolDefinition(
                name = getString(t, "name"),
                description = getString(t, "description"),
                parameters = params,
                required = required,
                propertyOrdering = propertyOrdering,
            ))
        }
        return out
    }

    private fun getString(o: JSONObject, key: String): String = o.optString(key) ?: ""

    // ── helpers ──

    /**
     * [T-model-exec-strict-enum] Strict enum parse: unknown values throw
     * [UnknownEnumValueException] instead of silently falling back to a
     * default. The outer catch in executeRun / executeStreamingRun converts
     * this into an error result / stream error line, and the main process's
     * dispatch() retry spawns a fresh worker that can read the new value.
     *
     * Why not keep the default fallback: a cross-version worker receiving a
     * newer enum case (e.g. a new ProviderType added in a main-process-only
     * update) would silently route the request through the WRONG protocol
     * (default openAI), producing a 400 that looks like a provider bug and
     * wastes a network round-trip before the retry fixes it. Failing fast
     * makes the retry immediate and the log actionable.
     */
    private inline fun <reified T : Enum<T>> safeEnum(name: String, @Suppress("UNUSED_PARAMETER") default: T): T =
        try {
            java.lang.Enum.valueOf(T::class.java, name)
        } catch (_: IllegalArgumentException) {
            throw UnknownEnumValueException(T::class.java.simpleName, name)
        }

    private inline fun <reified T : Enum<T>> safeEnumOrNull(name: String): T? =
        enumValues<T>().firstOrNull { it.name == name }

    private fun jsonStrList(arr: JSONArray?): List<String> =
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.getString(it) }

    private fun jsonObjList(arr: JSONArray?): List<JSONObject> =
        if (arr == null) emptyList() else (0 until arr.length()).map { arr.getJSONObject(it) }

    /**
     * Decode this request's custom thinking rules into a request-local snapshot.
     * Deliberately does NOT publish into [ThinkingRuleResolver]'s process-wide
     * cache: a second request on the same worker would otherwise overwrite this
     * one before its provider builds the wire body.
     *
     * An absent field is an explicit EMPTY snapshot (older callers, or no custom
     * rules), so nothing from a previous request can survive into this one.
     */
    private fun decodeThinkingRules(req: JSONObject): RequestThinkingRules {
        val rules = RequestThinkingRules.fromJson(req.optJSONArray("thinking_rules"))
        if (rules.size > 0) {
            Log.i(TAG, "thinking rules captured: instance=${req.optString("instance_id", "remote")} count=${rules.size}")
        }
        return rules
    }

    // ── passthrough parsing (mirrors ModelUseOffloadHandler) ──

    /**
     * [fix/audit3-1015 F-04] Delegates to the single shared dialect in
     * [ModelUseProtocol]. This copy used to rebuild arrays from the loop
     * *index* (`[0, 1, … N-1]`) and warn-and-drop nested objects, so the same
     * `extra_body` produced one body from `:app` and a different one from
     * `:modelservice`. One implementation, two callers — no dialect to drift.
     */
    private fun parseChatExtraBody(inputJson: String, warnings: MutableList<String>): Map<String, Any?> =
        ModelUseProtocol.parseChatExtraBody(inputJson, warnings)

    /**
     * [da1019 ISSUE-01] Delegates to the single shared dialect in
     * [ModelUseProtocol]. This copy used to read `extra_headers` with
     * `optJSONObject` — a present-but-not-an-object value was dropped with
     * **zero** warning while the in-process route warned — and its KDoc
     * claimed "both routes now drop + warn identically".
     */
    private fun parseExtraHeaders(inputJson: String, warnings: MutableList<String>): Map<String, String> =
        ModelUseProtocol.parseExtraHeaders(inputJson, warnings)

    /**
     * [da1019 ISSUE-01] Delegates to [ModelUseProtocol]. This copy used to
     * accept ANY non-empty `endpoint` string as a path — including symbolic
     * endpoint-mode values like `{"endpoint":"chat"}` — and write it into
     * `provider.absoluteEndpointOverride` + `applied_extras.custom_endpoint`.
     * The shared dialect requires a "/" prefix (and reads `image_endpoint`
     * first, which the worker never saw at all).
     */
    private fun parseCustomEndpointPath(inputJson: String): String? =
        ModelUseProtocol.parseCustomEndpointPath(inputJson)


    /**
     * Parse image passthrough extras from the input JSON and apply them to
     * the [OpenAIProvider].
     *
     * [dv14-A4] ISSUE-08: this used to carry its OWN copy of the dialect — a
     * private `IMAGE_PASSTHROUGH_RESERVED_KEYS` mirroring the app side's
     * `imageReservedKeys` (three copies of the same 17 keys, one of them
     * dead), a local implicit-keys loop, and its own zero-warning
     * `optJSONObject(…)` read of `extra_body` that dropped a
     * present-but-not-an-object value — the exact silent shape da1019 fixed
     * for `extra_headers` (the old comment below about a THIRD copy was true
     * twice over, and this was one of them).
     *
     * [fix/audit-s3m2] Another earlier copy expected an `image_passthrough`
     * envelope that NO caller ever wrote (dead dialect — grep found that line
     * as the only reference to the key in the whole repo). The live dialect is
     * implicit top-level keys (not in the reserved set) + explicit
     * extra_body / extra_headers / endpoint_path, so passthrough extras
     * survive the worker path too (e.g. the Seedream image-to-image `image`
     * body field) instead of being silently dropped.
     *
     * All of it now lives in [ModelUseProtocol.parseImagePassthrough] — one
     * implementation, one key set, and warnings this process can surface.
     */
    private fun applyImagePassthrough(
        openAI: com.rikkaminis.app.provider.openai.OpenAIProvider,
        inputJson: String,
        warnings: MutableList<String>,
    ) {
        val spec = ModelUseProtocol.parseImagePassthrough(inputJson)
        if (spec.body.isNotEmpty()) openAI.imageExtraBody = spec.body
        if (spec.headers.isNotEmpty()) openAI.imageExtraHeaders = spec.headers
        spec.endpointPath?.let { openAI.imagePathOverride = it }
        warnings.addAll(spec.warnings)
    }
}

/**
 * TF-J2: worker liveness heartbeat for a single run dir.
 *
 * WHY: the main process verifies worker liveness via [ModelExecutionRunDir]
 * probes that read `/proc/<pid>`. On this device (and every modern Android
 * where /proc is mounted `hidepid=invisible`, gid=3009 = readproc) an app
 * process can ONLY see its own pid — another app process's `/proc/<pid>` is
 * invisible. So the classic probe always reads "missing" for a perfectly
 * alive worker, producing the TF-A…TF-J spurious `worker died before any
 * output` retry loops.
 *
 * WHAT: while a stream is in flight the worker rewrites
 * `run-<uuid>/liveness.beat` on a short interval. Both processes share the
 * same uid + app data dir, so a beat file is a reliable cross-process signal:
 * a fresh beat ⇒ worker provably alive; a stale beat with no terminal ⇒
 * worker stopped/ crashed. This class owns the beat writer on the worker side.
 */
private class LivenessHeartbeat(
    private val dir: File,
    private val intervalMs: Long = ModelExecutionRunDir.LIVENESS_STALE_MS / 2,
) {
    @Volatile private var running = false
    private var thread: Thread? = null

    /** Best-effort guaranteed start; a failed beat simply warns. */
    fun start() {
        if (running) return
        running = true
        val t = Thread {
            // First beat immediately so liveness is provable the moment the
            // worker starts the stream (before any chunk).
            touchBeat(dir)
            while (running) {
                try { Thread.sleep(intervalMs) } catch (_: InterruptedException) { break }
                if (running) touchBeat(dir)
            }
        }
        t.isDaemon = true
        t.name = "model-liveness-heartbeat"
        thread = t
        t.start()
    }

    fun stop() {
        running = false
        thread?.interrupt()
        thread = null
    }

    private fun touchBeat(d: File) {
        try { ModelExecutionRunDir.touchLivenessBeat(d) } catch (_: Throwable) {}
    }
}

/**
 * [T-model-exec-strict-enum] [UnknownEnumValueException] now lives in its own
 * file (UnknownEnumValueException.kt) so the wire-level enum parsers can be
 * compiled and unit-tested on a plain JVM.
 */

/**
 * [ISSUE-12a] One run's request body, read once and captured before either executor.
 *
 * The old flow read `request.json` three times (queue-frame decision, formal
 * read, ack-barrier decision) and parsed it at each site — 2 redundant reads
 * and 2 redundant parses of a body that can reach several MB (base64 input
 * images). request.json is written exactly once by ModelExecutionDispatcher
 * before startService, and is deleted only after this worker's terminal
 * marker — which is written after the ack barrier, i.e. after the last
 * consumer — so a single capture is faithful to what every site would have
 * observed.
 *
 * Each consumer site's failure semantics are preserved exactly:
 *  - [streamingFlagOrFalse]: a read OR parse failure degrades to `false`.
 *    Matches the old `runCatching { JSONObject(readText()) }.getOrDefault(false)`
 *    at the queue-frame and ack-barrier sites.
 *  - [jsonOrThrow]: a read OR parse failure is re-thrown, landing in the
 *    run's catch → `model_use_failed` result. Matches the old formal-read
 *    site, where `readText()` / `JSONObject()` threw inside the try.
 *
 * The one deliberate delta: when the first read fails, the formal-read site
 * no longer gets a second IO attempt. The file is write-once (see above), so
 * a retry could only succeed through a transient fs hiccup — and the failure
 * still converges to the same structured `model_use_failed` result the old
 * code produced.
 */
internal class CapturedRequestBody private constructor(
    private val json: Result<JSONObject>,
) {
    /** Queue-frame / ack-barrier sites: any read/parse failure → `false`. */
    fun streamingFlagOrFalse(): Boolean =
        json.map { it.optBoolean("streaming", false) }.getOrDefault(false)

    /** Formal-read site: the original read/parse failure is re-thrown. */
    fun jsonOrThrow(): JSONObject = json.getOrThrow()

    companion object {
        /** Reads via [read] exactly once; optional replay is decoded at this raw boundary. */
        fun capture(read: () -> String): CapturedRequestBody =
            CapturedRequestBody(runCatching { AnthropicReplayIpc.parseRequest(read()) })
    }
}