package com.rikkaminis.app

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.util.Log
import org.acra.ACRA
import org.acra.ReportField
import org.acra.config.CoreConfigurationBuilder
import org.acra.data.StringFormat
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.rikkaminis.app.browser.BrowserTabPool
import com.rikkaminis.app.data.db.AppDatabase
import com.rikkaminis.app.data.db.DatabaseVersionGuard
import com.rikkaminis.app.data.repository.BackgroundSettingsRepository
import com.rikkaminis.app.data.repository.badgeReconcileInput
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.ui.chat.KatexWebViewPool
import com.rikkaminis.app.ui.chat.clearMarkdownParseCachesForMemoryPressure
import com.rikkaminis.app.ui.markdown.KaTeXRendererCache
import com.rikkaminis.app.data.repository.EnvVarRepository
import com.rikkaminis.app.data.MountedFoldersStore
import com.rikkaminis.app.data.repository.MemoryRepository
import com.rikkaminis.app.data.repository.ProviderRepository
import com.rikkaminis.app.data.repository.WebAppShortcutRepository
import com.rikkaminis.app.data.repository.MCPRepository
import com.rikkaminis.app.data.repository.SkillRepository
import com.rikkaminis.app.notification.BackgroundTaskNotifier
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.network.ConnectionWarmer
import com.rikkaminis.app.network.NetworkMonitor
import com.rikkaminis.app.offload.OffloadPermissionManager
import com.rikkaminis.app.provider.ModelsDevApi
import com.rikkaminis.app.provider.thinking.EffortTierLearner
import com.rikkaminis.app.sandbox.ExecutionCoordinator
import com.rikkaminis.app.sandbox.HostStatusSnapshot
import com.rikkaminis.app.sandbox.NativeOffloadServer
import com.rikkaminis.app.sandbox.PRootKernel
import com.rikkaminis.app.sandbox.RootfsManager
import com.rikkaminis.app.sandbox.offload.AccessibilityOffloadHandler
import com.rikkaminis.app.sandbox.offload.AlarmOffloadHandler
import com.rikkaminis.app.sandbox.offload.BrowserUseOffloadHandler
import com.rikkaminis.app.sandbox.offload.CalendarOffloadHandler
import com.rikkaminis.app.sandbox.offload.ClipboardOffloadHandler
import com.rikkaminis.app.sandbox.offload.ContactsOffloadHandler
import com.rikkaminis.app.sandbox.offload.DeviceOffloadHandler
import com.rikkaminis.app.sandbox.offload.FastioOffloadHandler
import com.rikkaminis.app.sandbox.offload.LocationOffloadHandler
import com.rikkaminis.app.sandbox.offload.ModelUseOffloadHandler
import com.rikkaminis.app.sandbox.offload.SessionsOffloadHandler
import com.rikkaminis.app.sandbox.offload.ShizukuOffloadHandler
import com.rikkaminis.app.sandbox.offload.NotificationOffloadHandler
import com.rikkaminis.app.sandbox.offload.OpenOffloadHandler
import com.rikkaminis.app.sandbox.offload.PhotosOffloadHandler
import com.rikkaminis.app.sandbox.offload.PlayerOffloadHandler
import com.rikkaminis.app.sandbox.offload.SpeakOffloadHandler
import com.rikkaminis.app.sandbox.offload.SpeechOffloadHandler
import com.rikkaminis.app.sandbox.offload.WeatherOffloadHandler
import com.rikkaminis.app.service.MemoryPressureGate
import com.rikkaminis.app.service.MemoryPressureLevel
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.service.TrimPolicy
import com.rikkaminis.app.service.TrimReclaimPolicy
import com.rikkaminis.app.ui.MinisImageFetcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MinisApp : Application(), ImageLoaderFactory {
    /**
     * App-scoped coroutine scope that survives UI composition. Network /
     * file work that MUST complete even if the user leaves the current
     * screen (e.g. WebDAV backup upload / restore) launches here instead of
     * on a rememberCoroutineScope, whose cancellation would abort the
     * transfer the moment the composable leaves the hierarchy. SupervisorJob
     * so a failing child never cancels siblings. Property access is safe from
     * any thread (initialised in the constructor, read-only thereafter).
     */
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * [memory-maintenance-batch-1203] Last time a maintenance cycle was
     * started. The foreground hook fires on every resume (including config
     * changes), so a cycle is started at most once per [MAINTENANCE_MIN_GAP_MS];
     * the loop's own policy then decides whether it actually does anything.
     */
    @Volatile private var lastMaintenanceStartMs = 0L

    private companion object {
        /**
         * Minimum gap between maintenance starts. Five minutes is long enough
         * that a user flipping between apps cannot start a cycle per resume,
         * and short enough that a foreground session of any length gets one.
         * The trigger policy — not this gap — decides whether work exists.
         */
        const val MAINTENANCE_MIN_GAP_MS = 5L * 60L * 1000L
    }

    /**
     * Start one automatic maintenance cycle if the loop could plausibly have
     * work. Cheap checks only (a prefs read plus a clock comparison) — the
     * expensive observation happens inside the cycle, on the IO scope, and the
     * cycle itself is idempotent and serialized by its own lock.
     */
    fun runMemoryMaintenanceIfDue() {
        val now = System.currentTimeMillis()
        if (now - lastMaintenanceStartMs < MAINTENANCE_MIN_GAP_MS) return
        lastMaintenanceStartMs = now
        applicationScope.launch {
            try {
                val memoryDir = java.io.File(filesDir, "minis-global/memory")
                val runner = com.rikkaminis.app.workspace.MemoryMaintenanceHost.runner(
                    context = this@MinisApp,
                    memoryDir = memoryDir,
                    providerRepository = providerRepository,
                    chatDao = chatRepository.dao,
                )
                com.rikkaminis.app.workspace.MemoryMaintenanceHost.syncConfig(runner)
                runner.runOnce()
            } catch (t: Throwable) {
                // A maintenance failure must never surface as an app crash: the
                // loop records its own state, and this is the last-resort net.
                com.rikkaminis.app.logging.AppLogger.warning(
                    "MemoryMaintenance",
                    "cycle failed: ${t.message}",
                )
            }
        }
    }

    /**
     * [T-android-downgrade-compat] Outcome of the pre-Room database check in
     * [onCreate]. Probed here and read in MainActivity so the UI can tell a
     * recoverable "your data is newer than this build" state apart from a
     * genuine init failure — the file has deliberately been left untouched,
     * so upgrading reinstalls everything rather than repairing anything.
     */
    @Volatile
    var dbVersionDecision: DatabaseVersionGuard.Decision =
        DatabaseVersionGuard.Decision.PROCEED
        private set

    lateinit var database: AppDatabase
        private set
    lateinit var chatRepository: ChatRepository
        private set
    lateinit var providerRepository: ProviderRepository
        private set
    lateinit var envVarRepository: EnvVarRepository
        private set
    lateinit var skillRepository: SkillRepository
        private set
    lateinit var mcpRepository: MCPRepository
        private set
    lateinit var memoryRepository: MemoryRepository
        private set
    lateinit var webAppShortcutRepository: WebAppShortcutRepository
        private set
    lateinit var backgroundSettingsRepository: BackgroundSettingsRepository
        private set
    lateinit var backgroundTaskNotifier: BackgroundTaskNotifier
        private set
    lateinit var mountedFoldersStore: MountedFoldersStore
        private set

    /**
     * T180-bg-notif: foreground-Activity counter, mutated by the
     * ActivityLifecycleCallbacks registered in [onCreate]. Read by
     * [BackgroundTaskNotifier] to decide whether to suppress completion
     * notifications (no notification while the user is already looking
     * at the app).
     */
    @Volatile
    private var foregroundActivityCount: Int = 0

    fun isAppForeground(): Boolean = foregroundActivityCount > 0

    /**
     * T-bg-overlay phase 2: live "is the app foreground?" stream so the
     * AgentForegroundService can react to background ↔ foreground
     * transitions and toggle the floating tool-status overlay. Same
     * source as [isAppForeground] (started/stopped balanced count) —
     * just exposed as a StateFlow for collectors.
     */
    // Initial true: prevents overlay flash before first Activity onStart emits foreground=true
    // (T-overlay-startup-flash). ActivityLifecycleCallbacks below will flip to the real value
    // on the next lifecycle tick.
    private val _isAppForegroundFlow = kotlinx.coroutines.flow.MutableStateFlow(true)
    val isAppForegroundFlow: kotlinx.coroutines.flow.StateFlow<Boolean>
        get() = _isAppForegroundFlow

    /**
     * App-wide network monitor. Mirrors iOS NetworkMonitor.shared — observes
     * connectivity transitions, evicts shared OkHttp connection pools, and
     * refreshes the sandbox's /etc/resolv.conf when DNS servers change.
     */
    val networkMonitor: NetworkMonitor = NetworkMonitor()

    /**
     * Application-scoped BrowserTabPool for shell-invoked `minis-browser-use`.
     * Separate from the per-ChatViewModel pool so browser state driven from
     * within an ish shell doesn't collide with the agent's own tabs.
     */
    val sharedBrowserTabPool: BrowserTabPool by lazy {
        BrowserTabPool(this).also { it.setSession("minis-browser-use") }
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // T283: install ACRA before any app-level singleton runs so a crash
        // anywhere from onCreate forward is captured. CrashFileSender
        // (registered via META-INF/services/org.acra.sender.ReportSenderFactory)
        // writes filesDir/logs/crash-<stamp>.log — same dir + .log extension
        // that AppLogger.listLogFiles already filters for, so reports surface
        // in LogManagementScreen with no extra UI.
        ACRA.init(
            this,
            CoreConfigurationBuilder()
                .withBuildConfigClass(BuildConfig::class.java)
                .withReportFormat(StringFormat.JSON)
                .withLogcatArguments(listOf("-t", "200", "-v", "time"))
                .withReportContent(
                    ReportField.APP_VERSION_NAME,
                    ReportField.APP_VERSION_CODE,
                    ReportField.ANDROID_VERSION,
                    ReportField.BUILD,
                    ReportField.PHONE_MODEL,
                    ReportField.BRAND,
                    ReportField.STACK_TRACE,
                    ReportField.LOGCAT,
                ),
        )
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    override fun onCreate() {
        super.onCreate()

        // [T-android-content-capture-off] Opt every Compose window out of
        // Android content capture, before any of them exists.
        //
        // With a content-capture service active (Pixel's Android System
        // Intelligence enables one), Compose re-walks the whole semantics tree
        // after UI changes to report screen content to it. Streaming replies
        // change the UI continuously, and a Pixel 6 perf-build profile of a
        // task put that walk (AndroidContentCaptureManager
        // .contentCaptureChangeChecker) at 10.45% of all app CPU — about a
        // quarter of the main thread, more than the frame work itself.
        //
        // The cost only exists when a content-capture service is active:
        // AOSP registers ContentCaptureManagerService only when the device
        // declares FEATURE_CONTENT_CAPTURE (verified on a HyperOS 3 device:
        // no such service and no such feature — there the walk never
        // happens and this switch is a no-op).
        //
        // Minis's own UI is unaffected: rendering, accessibility (a separate
        // path), autofill, IME and in-app selection all stay the same. What is
        // lost is system features that read app content through content
        // capture (e.g. text selection in Recents, some screen-content
        // suggestions), which also means chat text is no longer reported to
        // that service.
        //
        // Set once, here, rather than paused while tasks run: in Compose 1.9.1
        // a change check that finds the switch off returns WITHOUT clearing
        // its pending flag, so nothing schedules another check even after the
        // switch is turned back on. Only a switch that never flips is safe.
        androidx.compose.ui.contentcapture.ContentCaptureManager.isEnabled = false

        // T287-followup: ACRA spawns a separate reporter process named
        // "<package>:acra" (declared by the library's manifest) to send
        // the crash report after the main process dies. Application
        // subclasses run in EVERY process of the package, so without
        // this early-return the :acra process would also try to bind
        // the abstract socket / boot the database / register offload
        // handlers — racing the next main-process spawn for resources
        // it doesn't need. Symptom: main process gets EADDRINUSE on
        // LocalServerSocket and stays in a permanent restart loop on
        // the splash screen. Skip everything except ACRA.init (already
        // done in attachBaseContext, which is what makes the :acra
        // process do its job).
        if (ACRA.isACRASenderServiceProcess()) {
            Log.i("MinisApp", "skipping app init in :acra reporter process")
            return
        }

        // [model-exec-service] The :modelservice process (ModelExecutionService)
        // only runs short-lived LLM provider calls and must NEVER touch the
        // heavy subsystems (Room DB, offload server, PRoot, repositories) —
        // doing so would re-bind the native-offload abstract socket and race
        // the main process, exactly like the :acra early-return above. It only
        // needs: EncryptedPrefsFactory (api key), ProviderFactory, and the
        // provider implementations. FastModePrefs is primed first (T-codex-
        // fast-mode) because OpenAIProvider's request-build path reads it.
        if (isModelServiceProcess()) {
            Log.i("MinisApp", "skipping app init in :modelservice process")
            com.rikkaminis.app.data.FastModePrefs.prime(this)
            // [fix/runtime-limits-audit] The worker process is exactly where
            // the runtime-limits knobs execute: executionSlots is sized from
            // liveProviderSlots() at companion init, admission reads
            // liveQueueAdmission(), and OpenAIProvider's companion times out
            // via decideGenerationTimeoutSec(). Without priming here, every
            // worker read falls back to defaults — user-tuned slots/walls
            // would silently ignore on ALL offloaded runs (chat streaming,
            // title-gen, compaction all go through this process).
            com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.prime(this)
            // [T-worker-log-capture] The worker is where every chat request
            // actually executes, but until now its logs reached NEITHER sink:
            // this early-return skipped AppLogger.init (logDir stayed null →
            // every AppLogger.info in OpenAIProvider wrote nothing to the
            // file), and the main process's LogcatTailer filters by
            // --pid=<main> so the worker's android.util.Log lines never
            // landed there either. The 2026-09-18 DeepSeek thinking-replay
            // 400s left zero request/response traces for exactly this
            // reason. init() here is light: logs dir + prefs read + prune +
            // a tailer bound to the worker's own pid (the heavy subsystems
            // this early-return exists to avoid are still skipped). The
            // :toolservice branch below stays dormant until that process
            // actually hosts requests.
            // ponytail: worker + main both append to the same daily log file
            // (O_APPEND, line-granular, separate writeQueues) | 天花板: a long
            // line split across two writes can interleave with the other
            // process's line | 升级触发: garbled/interleaved lines observed in
            // the daily log
            AppLogger.init(this)
            // [T-android-effort-self-learn] The worker is the process that actually
            // issues chat requests, so it must be able to learn from their 400s.
            // The persistence file lives in filesDir, shared across processes.
            EffortTierLearner.init(this)
            // [fix/prewindow-budget-1015] 校准窗口持久化（filesDir，跨进程共享
            // 文件语义与 EffortTierLearner 同）。worker 进程只是被动读；
            // observe 只发生在主进程的引擎循环里。
            com.rikkaminis.app.conversation.ContextCalibration.prime(this)
            startModelServiceNetworkMonitoring()
            return
        }

        // [native-oom Phase 1] The :toolservice process (ToolExecutionService)
        // will own the native-offload socket + handler registry. It must
        // NEVER run the main-process heavy init (Room, PRoot, offload-server
        // bind, repositories) — it only builds the tool-specific dependency
        // graph inside ToolExecutionService. This branch is dormant until the
        // socket ownership actually moves to :toolservice (Migration step 3);
        // right now nothing spawns this process.
        if (isToolServiceProcess()) {
            Log.i("MinisApp", "skipping app init in :toolservice process")
            com.rikkaminis.app.data.FastModePrefs.prime(this)
            // [fix/runtime-limits-audit] Same rationale as :modelservice —
            // if/when this process wakes up, its runtime knobs must read the
            // persisted values, not defaults.
            com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.prime(this)
            return
        }

        // [T-codex-fast-mode] Capture the app context + warm the Fast Mode
        // flag cache so the provider layer (no Context) can read it at
        // request-build time — including offload / title-gen calls that
        // never pass through a ViewModel.
        com.rikkaminis.app.data.FastModePrefs.prime(this)

        // [chat-menu-model-toggles-1126] One-time adoption of the two
        // model-conditional toggles into the customizable chat action pool.
        // Runs before any chat screen composes, so an install whose menu was
        // deliberately emptied never sees Fast Mode / Enhanced Cache
        // re-injected; the decision is persisted once and then behaves like any
        // other pool entry. Main process only (the worker branches above
        // returned) — it touches appearance_prefs, not request state.
        runCatching {
            com.rikkaminis.app.config.ChatMenuPrefs.adoptModelConditionalEntries(
                com.rikkaminis.app.config.ChatMenuPrefs.prefs(this),
            )
        }

        // [surgery-1120 A-01 review] Cold-start recovery's frontier: the run
        // dirs that exist NOW predate every stream this process can start.
        // Recorded here (main process only — the :modelservice / :toolservice
        // branches returned above) so the recovery scan, including its delayed
        // second pass, can never see a dir created by a LATER turn: such a dir
        // belongs to a run that is still unwinding, and a dir's mtime does not
        // move when the worker appends into it. Cheap dir listing, no content
        // read.
        runCatching {
            com.rikkaminis.app.sandbox.offload.StreamOwnership.recordBootBaseline(
                java.io.File(cacheDir, com.rikkaminis.app.sandbox.offload.StreamOwnership.STAGING_ROOT),
            )
        }

        // [T-provider-key-roulette] Warm the LRU multi-key rotation state so
        // the first provider build of the process rotates against the
        // cold-start file hint instead of always picking key #1.
        com.rikkaminis.app.data.KeyRoulette.init(cacheDir)

        // [D-2] Warm the cross-session concurrency cap from prefs so the three
        // coordinated gates (SessionConcurrencyManager / ExecutionCoordinator /
        // NativeOffloadServer) read the user-configured value at first use.
        // Runs before ExecutionCoordinator.init / NativeOffloadServer.start.
        com.rikkaminis.app.data.ConcurrencyPrefs.prime(this)

        // [feat/runtime-limits-panel] Warm the user-tunable agent runtime
        // limits (agent-loop budget / stream recovery / worker timeouts /
        // slot policy). Context-free readers (engine loop, worker service,
        // providers) must see the persisted values before first use.
        com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.prime(this)

        // T283: install NDK signal handler for native crashes (SIGSEGV/
        // SIGABRT/SIGBUS/SIGFPE/SIGILL/SIGSYS). Writes a one-shot text
        // report to filesDir/logs/native-crash-<stamp>.log before re-raising
        // the signal so the system tombstone is also generated. Runs
        // before any other native lib (proot, pty_bridge, …) is dlopen'd
        // by the rest of onCreate so the handler is in place when those
        // libs first execute.
        try {
            com.rikkaminis.app.crash.NativeCrashHandler.install(
                java.io.File(filesDir, "logs"),
            )
        } catch (t: Throwable) {
            Log.w("MinisApp", "NativeCrashHandler install failed: ${t.message}")
        }

        // [feat/storage-budget-loop] The DECIDE edge. Everything this app owns
        // lives in filesDir (rootfs + sessions + media + logs); until now the
        // only reader of that number was the Storage screen, i.e. the user had
        // to already suspect a problem. Sample at most once a day on IO, warn
        // once past the budget, and expose the same sample to the system prompt
        // so the agent (the producer) can see its own footprint.
        applicationScope.launch {
            com.rikkaminis.app.data.storage.StorageBudget.runDailyCheck(this@MinisApp)
        }

        // [mem-spike-diag] 内存尖峰记录器。NativeCrashHandler 只记「崩的那一刻」，
        // 本记录器补上「一路上怎么涨的」：秒级采样 VmRSS / RssAnon / native heap /
        // Java heap / **PRoot 子进程聚合 RSS**（区分「涨在 app 自己」还是「涨在
        // tracer 子进程」），并在每条 shell 命令起止处写 ΔRSS（直接回答「哪条命令
        // 吃掉多少内存」）。存在理由：MemoryPressureGate 在 RSS ≥ 800MB 时拒绝一切
        // 工具调用 —— 飙升的那一刻恰好是取证能力归零的时刻，所以必须让进程自己
        // 落盘。平时（RSS < WATCH_RSS_MB=550）零 IO，落盘位置 files/logs/memspike-<date>.log。
        try {
            com.rikkaminis.app.diagnostics.MemorySpikeRecorder.installProductionProviders(
                logsDir = java.io.File(filesDir, "logs"),
                nativeHeapBytes = { android.os.Debug.getNativeHeapAllocatedSize() },
            )
            applicationScope.launch {
                val state = com.rikkaminis.app.diagnostics.MemorySpikeRecorder.LoopState()
                while (isActive) {
                    kotlinx.coroutines.delay(com.rikkaminis.app.diagnostics.MemorySpikeRecorder.intervalMs)
                    runCatching { com.rikkaminis.app.diagnostics.MemorySpikeRecorder.sampleOnce(state) }
                    // [fix/memory-hardening-governor] 采样器只观测，治理器动手：
                    // 连续 5 拍 RSS≥600MB（且过了 30s 冷却）就把 markdown/KaTeX
                    // 缓存、idle WebView 页签、idle shell 全部丢掉；没有工具在跑
                    // 时再补一次同步 GC（同 onTrimMemory 的取舍）。存在的理由：
                    // onTrimMemory 只在「系统」内存紧张时触发，app 自己涨到 1.7GB
                    // 而设备还有 6GB 空闲时它永远不来（2026-09-13 16:54 实测）。
                    // [fix/memory-gate-anon-metric] 采样拍推进压力门状态机（滞回 +
                    // 置信拍）：只有持续采样方才能攒满置信计数；档位跃迁会落进探针
                    // 日志（`gate:soft|hard|normal`），后面用"正常重活穿越频率"复核
                    // 阈值，而不是继续拍脑袋。
                    runCatching {
                        com.rikkaminis.app.service.MemoryPressureGate.sampleAndNotify()
                    }
                    runCatching {
                        com.rikkaminis.app.service.AppMemoryGovernor.tick(
                            anonMb = com.rikkaminis.app.service.MemoryPressureGate.anonMb(),
                            nowMs = android.os.SystemClock.elapsedRealtime(),
                            // [R4-U F-07] The governor's guard is "is anything in
                            // flight", not "is a tool running": a second session
                            // streaming with no tool executing was reported as
                            // idle, so the governor ran the synchronous GC it
                            // exists to avoid. `toolRunning` below therefore
                            // carries stream-OR-tool (see [TrimReclaimPolicy]).
                            toolRunning = com.rikkaminis.app.service.TrimReclaimPolicy.hasActiveWork(
                                activeSessionIds = com.rikkaminis.app.service.SessionActivityTracker
                                    .activeSessions.value,
                                toolRunning = com.rikkaminis.app.service.SessionActivityTracker
                                    .isToolRunning.value,
                            ),
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w("MinisApp", "MemorySpikeRecorder install failed: ${t.message}")
        }

        // T-android-fgs-timeout-crash: chain an UncaughtExceptionHandler
        // ahead of ACRA's so we can intercept
        // android.app.RemoteServiceException$ForegroundServiceDidNotStopInTimeException
        // specifically. The mediaPlayback FGS type change removes the
        // dataSync 6h cap that was tripping this, but this handler keeps
        // the user from seeing a raw process-death if a future Android
        // version adds a new cap to mediaPlayback too. We can't actually
        // survive this exception (it's thrown on the main looper after
        // SystemServer has already decided to kill us) but we CAN:
        //  - stop the foreground service explicitly so the notification
        //    drops cleanly instead of lingering as a zombie row
        //  - delegate to ACRA so the crash log still hits disk
        try {
            val priorHandler = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val isFgsTimeout = throwable.javaClass.name.endsWith(
                        "RemoteServiceException\$ForegroundServiceDidNotStopInTimeException",
                    ) || (throwable.message?.contains("foreground service of type") == true &&
                        throwable.message?.contains("did not stop within its timeout") == true)
                    if (isFgsTimeout) {
                        Log.w(
                            "MinisApp",
                            "FGS timeout caught; stopping service before deferring to ACRA: ${throwable.message}",
                        )
                        // Stop the service so the system tears the
                        // sticky binding down cleanly instead of
                        // re-spawning into the same trap.
                        runCatching {
                            val intent = Intent(this, com.rikkaminis.app.service.AgentForegroundService::class.java)
                            stopService(intent)
                        }
                    }
                } catch (t: Throwable) {
                    Log.w("MinisApp", "FGS-timeout handler internal failure: ${t.message}")
                }
                // Always defer to the prior handler so ACRA's
                // dump-and-relaunch flow runs intact.
                priorHandler?.uncaughtException(thread, throwable)
            }
        } catch (t: Throwable) {
            Log.w("MinisApp", "install FGS-timeout handler failed: ${t.message}")
        }

        // T-android-crash-freq-share: local fallback for Crashlytics (#458).
        // Scan filesDir/logs/ for crash-*.log + native-crash-*.log files
        // touched in the last hour; if THRESHOLD+ are present, stash the
        // list so MainActivity.onCreate can prompt to share them.
        com.rikkaminis.app.crash.CrashFrequencyDetector.checkAtLaunch(this)

        // Hard short-circuit: when checkAtLaunch flips safe-mode ON, skip
        // every heavy subsystem (DB, repositories, offload server, PRoot
        // bind mounts, network monitor, …). The only thing MainActivity
        // will do is pop the share-or-dismiss dialog and finish. Without
        // this guard, anything from `chatRepository = ChatRepository(...)`
        // onward is a potential re-crash trigger on a loop — the whole
        // point of safe-mode is to stop the bleeding before another
        // segfault rewrites the log files.
        if (com.rikkaminis.app.crash.CrashFrequencyDetector.isSafeMode()) {
            Log.w("MinisApp", "safe-mode ON — skipping app subsystem init")
            return
        }

        // Initialize the daily-rotating file logger first. When the user has
        // logging enabled in Settings, this also kicks off stdout/stderr
        // capture so subsequent println / Throwable.printStackTrace lines from
        // the rest of onCreate land in today's log file. Mirrors iOS
        // `LoggingManager.startIfEnabled()` (called from MinisApp.swift:143).
        AppLogger.init(this)
        EffortTierLearner.init(this)
        // [fix/prewindow-budget-1015] 主进程预热校准窗口 —— 引擎循环（唯一
        // observe 写入方）与预检读数都跑在这里。
        com.rikkaminis.app.conversation.ContextCalibration.prime(this)

        // Bug 2 (MIUI silent kill) diagnostic: write a launch-cycle beacon
        // so a subsequent launch can observe whether the previous run
        // exited cleanly (onTerminate hit) or was force-killed by LMK /
        // MIUI's aggressive background cleaner. Read on next launch by
        // [com.rikkaminis.app.diagnostics.LaunchCycleBeacon].
        try {
            com.rikkaminis.app.diagnostics.LaunchCycleBeacon.recordLaunch(this)
        } catch (t: Throwable) {
            Log.w("MinisApp", "LaunchCycleBeacon.recordLaunch failed: ${t.message}")
        }

        // Start the main-thread hang watchdog before the heavier subsystems
        // (DB / repositories / iSH bring-up) get going so it can observe any
        // stall in onCreate itself. Posts heartbeats at 1s cadence; if the
        // main thread fails to land one for 3s, the detector dumps the main
        // stack to filesDir/logs/stall-<date>.log and bumps a persisted
        // counter. AppNavigation reads that counter on cold start to
        // override the launch destination to home after 3 hangs in a row,
        // so a user trapped opening a session that hangs the UI gets
        // unstuck on the next launch.
        com.rikkaminis.app.diagnostics.HangDetector.start(this)

        // [T-android-downgrade-compat] Probe the on-disk schema version BEFORE
        // Room opens the file. If the database was written by a newer build
        // and no downgrade migration covers the jump, Room would throw
        // IllegalStateException at first DAO call and this process would die
        // without ever reaching the screen — for a sideloaded build that gets
        // rolled back on purpose, that reads as data loss rather than as a
        // crash. Deciding here, while the file is still untouched and only
        // ever opened read-only via SQLiteDatabase.OPEN_READONLY, guarantees
        // that no migration and no dropAllTables can have run by the time we
        // choose. We deliberately enable no destructive fallback: dropping
        // would destroy the entire history.
        dbVersionDecision = DatabaseVersionGuard.evaluate(this)

        if (dbVersionDecision == DatabaseVersionGuard.Decision.SHOW_NEWER_DB_GUIDANCE) {
            // Same degraded-mode shape as the :acra / :modelservice / safe-mode
            // early returns above: stop before the heavy init instead of
            // letting a Room exception propagate out of onCreate. The
            // repositories below are all backed by this database, so they must
            // not be built either. MainActivity reads dbVersionDecision first
            // and shows the guidance screen, so the user sees a recoverable
            // state with a specific remedy instead of a crash report for
            // something that is not a bug. Upgrading reinstalls everything.
            Log.w(
                "MinisApp",
                "on-disk chat schema is newer than this build " +
                    "(code=${DatabaseVersionGuard.CODE_DB_VERSION}); skipping database and " +
                    "repository init. The database file is left completely untouched — " +
                    "MainActivity shows the guidance screen instead.",
            )
            return
        }

        database = AppDatabase.getInstance(this)
        // [fix/da1021-A] Build skill/mcp repositories BEFORE chatRepository so
        // the cross-db session cleanup callback can reference these exact
        // lateinit fields (same instances — they are process-wide singletons;
        // constructing a second copy here would make the cleanup reap a
        // repository the app doesn't use).
        skillRepository = SkillRepository(this)
        mcpRepository = MCPRepository(this)
        chatRepository = ChatRepository(
            database.chatDao(),
            com.rikkaminis.app.data.storage.SessionFileStore(this),
            // [fix/da1021-A] Cross-db session cleanup: a deleted session's
            // skill/mcp overrides (skill_session_overrides /
            // mcp_session_overrides) leaked into later sessions reusing the
            // id — both clearSessionOverrides functions had zero production
            // callers. Attached here so every delete entry point
            // (user delete, drawer, fork rollback, empty-session sweep) is
            // covered by one hook. Each cleanup is independently contained.
            onSessionDeleted = { sid ->
                runCatching { skillRepository.clearSessionOverrides(sid) }
                runCatching { mcpRepository.clearSessionOverrides(sid) }
                // [R4-U F-02] Delete-side counterpart of the crash-recovery
                // record: without it a deleted session stays the cold-start
                // restore target (the read side cannot validate the id without
                // a blocking DB read in onCreate) and the next launch synthesizes
                // an OpenSession deep link to a row that no longer exists.
                runCatching { com.rikkaminis.app.CrashRecoveryStore.clearIfMatches(this, sid) }
                // [da1030-A ISSUE-01 裂缝B] Same one-hook-covers-all-entry-points
                // contract for the session-list badge queue: without this, a
                // deleted session's PAUSED badge stayed in SessionBadgeStore
                // (memory + SharedPreferences) and reappeared on whatever
                // session later reused the id. Safe before SessionBadgeStore
                // .init() runs below — `clear` only touches the in-memory
                // StateFlow when `prefs` is still null (mutate's `prefs?.let`),
                // and this lambda only fires at runtime, long after onCreate.
                runCatching { com.rikkaminis.app.service.SessionBadgeStore.clear(sid) }
                // [da1031-B ISSUE-02 裂缝B] Third cleanup on the same hook: the
                // session-scoped offload permission verdicts. `onCleared()` only
                // covers the session the user is leaving the screen of, while
                // this lambda fires for every delete entry point (user delete,
                // drawer, fork rollback, empty-session sweep) — a session
                // deleted from the list used to leave its grants/denials behind
                // for whatever session later reused the id.
                runCatching {
                    com.rikkaminis.app.offload.OffloadPermissionManager.clearSessionGrants(sid)
                }
            },
        )
        providerRepository = ProviderRepository(this)
        envVarRepository = EnvVarRepository(this)
        memoryRepository = MemoryRepository(java.io.File(filesDir, "minis-global/memory"))
        // [memory-maintenance-batch-1203] Every daily-log write starts the
        // loop's wait clock (the cheapest possible registration: it only stamps
        // "there is pending work since T"). The model call — if any — happens
        // later, on the maintenance loop's own schedule, never inline here.
        memoryRepository.onDailyLogWritten = {
            com.rikkaminis.app.workspace.MemoryMaintenanceHost.noteDailyLogWritten()
        }

        webAppShortcutRepository = WebAppShortcutRepository(database.webAppShortcutDao())

        // [T-soul-md] Seed SOUL.md with the default content on first launch
        // so the Soul settings page and chat bubble identity have a real
        // file to read. Safe no-op on subsequent launches — never
        // overwrites existing user edits. Cache refresh primes the
        // synchronous metadata read-path (chat header / system prompt).
        com.rikkaminis.app.agent.SoulStore.ensureExists(this)
        com.rikkaminis.app.agent.SoulStore.refreshCache(this)

        // T-config: minis-config CLI surface — registry / audit log /
        // master-switch store. Initialized eagerly here so
        // ConfigRegistry.get() is safe from any thread for the rest of
        // the process. Mirrors iOS ConfigRegistry.shared.registerBuiltinsIfNeeded().
        com.rikkaminis.app.config.MinisConfigPermissionStore.init(this)
        // [auto-approve] The user's opt-in "免确认模式" (routine writes skip the
        // dialog; ASK_ONCE tool permissions behave as BYPASS). Read on hot paths
        // in ConfigBridge / OffloadPermissionManager, so initialise eagerly.
        com.rikkaminis.app.config.AutoApproveStore.init(this)
        com.rikkaminis.app.config.ConfigRegistry.init(
            this, providerRepository, envVarRepository, chatRepository,
            // [T8-2] Config layer no longer imports service/UI classes —
            // session-id provider is injected here.
            { com.rikkaminis.app.ui.chat.ChatViewModelStore.activeSessionId },
        )

        // Initialize models.dev registry (loads from bundled asset, refreshes in background)
        ModelsDevApi.init(this)

        // Initialize sandbox singletons (does not trigger extraction)
        RootfsManager.getInstance(this)
        ExecutionCoordinator.init(this)
        ExecutionCoordinator.envVarRepository = envVarRepository

        // Privacy Mode store + redactor wiring. Mirrors iOS
        // EnvVarPrivacyStore.init / EnvVarRedactor static handoff.
        com.rikkaminis.app.data.EnvVarPrivacyStore.init(this)
        com.rikkaminis.app.data.EnvVarRedactor.envVarRepository = envVarRepository
        // [fix/tool-output-redaction-1123] Provider keys are credentials too,
        // but they are not environment variables. Read-only snapshot at call
        // time (never cached here); multi-key strings use the same splitter the
        // roulette uses, so a stored "k1, k2" does not redact as one blob.
        com.rikkaminis.app.data.EnvVarRedactor.additionalSecretValues = {
            providerRepository.instances
                .mapNotNull { instance -> providerRepository.loadApiKey(instance.id) }
                .flatMap { raw -> com.rikkaminis.app.data.KeyRoulette.candidates(raw) }
        }

        // Start network monitoring — mirrors iOS NetworkMonitor.shared.start().
        // The monitor writes /etc/resolv.conf immediately and on every
        // ConnectivityManager callback so shells inside the sandbox see fresh
        // DNS servers after Wi-Fi ↔ cellular swaps or VPN toggles.
        networkMonitor.start(this)

        // Register global /var/minis/{memory,skills,shared} bind mounts up-front
        // so direct file I/O tools (file_read) resolve these paths even before
        // PRoot has booted or any shell has started.
        PRootKernel.registerGlobalBindMounts(this)

        // T219-1: load user-mounted external folders and seed PRoot's
        // bindMounts before the first proot invocation, so the very first
        // `shell_execute` already has `/var/minis/mounts/<name>/` visible.
        // Entries whose SAF tree URI didn't resolve to a real POSIX path
        // (cloud providers, unmounted SD card) are silently skipped by
        // bindMountSpecs.
        mountedFoldersStore = MountedFoldersStore(this)
        // [storage-reclaim-observation-1201 B] Let the storage inventory see the
        // current mounts. A lambda (not a direct reference) keeps the data layer
        // free of MinisApp, which is what lets it compile in the JVM probe.
        com.rikkaminis.app.data.storage.storageMountProvider = {
            mountedFoldersStore.entries.value
        }
        // T219-5: hand the singleton to PRootKernel so applyMountedFoldersSnapshot
        // can read the live state, and wire an onChange callback so any UI CRUD
        // (add/remove/rename/toggle) re-applies the snapshot.
        // T277: PersistentShell reuses one PRoot process per chat session for the
        // session's lifetime, so an applyMountedFoldersSnapshot call alone never
        // reaches the live shell — proot's `-b` argv is frozen at spawn time.
        // Kill any live shells so the next execute() rebuilds them with the
        // updated bind set. Mount CRUD is a Settings-screen action; the user
        // is not in chat mid-command, so this restart is safe and user-invisible.
        PRootKernel.mountedFoldersStore = mountedFoldersStore
        mountedFoldersStore.onChange = {
            // [dv20-A4-A06] The snapshot does blocking host I/O (SAF resolution
            // readdir, rootfs mkdirs, wrapper-script writes) and mount CRUD
            // fires from Compose onClick on the main thread — hop off Main.
            // stopCurrentCommand stays AFTER the snapshot so the shells that
            // the next execute() rebuilds read the updated bind set (both
            // containers it touches are ConcurrentHashMap, so calling it from
            // an IO coroutine is safe).
            applicationScope.launch {
                withContext(Dispatchers.IO) { PRootKernel.applyMountedFoldersSnapshot(this@MinisApp) }
                ExecutionCoordinator.stopCurrentCommand()
            }
        }
        // T219-6: route launch-time seeding through applyMountedFoldersSnapshot
        // so it (a) reads the live store consistently and (b) materializes the
        // /var/minis/mounts/<name> placeholder dirs that PRoot's `-b` needs.
        // Note: this runs before PRootKernel.boot, so rootfs may not yet exist —
        // applyMountedFoldersSnapshot tolerates that case (mkdirs fails silently
        // and PRootKernel.boot calls applyMountedFoldersSnapshot again at the
        // end of boot to materialize the targets once rootfs is on disk).
        // [dv20-A4-A06] Same blocking-I/O story as above — the seed hops off
        // Main instead of freezing onCreate's first frame behind a FUSE readdir.
        applicationScope.launch {
            withContext(Dispatchers.IO) { PRootKernel.applyMountedFoldersSnapshot(this@MinisApp) }
        }

        // Register native_offload handlers and start the server eagerly —
        // the server only needs the rootfs tmp directory, which can be
        // materialized lazily. Starting here means the abstract socket is
        // reachable even before any shell session is launched.
        NativeOffloadServer.register("android-alarm", AlarmOffloadHandler(this))
        NativeOffloadServer.register("android-calendar", CalendarOffloadHandler(this))
        NativeOffloadServer.register("android-clipboard", ClipboardOffloadHandler(this))
        NativeOffloadServer.register("android-contacts", ContactsOffloadHandler(this))
        NativeOffloadServer.register("android-device", DeviceOffloadHandler(this))
        NativeOffloadServer.register("android-location", LocationOffloadHandler(this))
        NativeOffloadServer.register("android-notification", NotificationOffloadHandler(this))
        NativeOffloadServer.register("android-open", OpenOffloadHandler(this))
        NativeOffloadServer.register("android-photos", PhotosOffloadHandler(this))
        NativeOffloadServer.register("android-player", PlayerOffloadHandler(this))
        NativeOffloadServer.register("android-speak", SpeakOffloadHandler(this))
        NativeOffloadServer.register("android-speech", SpeechOffloadHandler(this))
        NativeOffloadServer.register("android-weather", WeatherOffloadHandler(this))
        // T323: UI-layer automation backed by MinisAccessibilityService.
        NativeOffloadServer.register("android-a11y-cli", AccessibilityOffloadHandler(this))
        NativeOffloadServer.register("minis-model-use", ModelUseOffloadHandler(this, providerRepository))
        // T-config: minis-config — agent-facing settings management
        // (read/write registered ConfigFields with audit + revert).
        // Mirrors iOS `config_offload_register()` in ISHKernel.m.
        NativeOffloadServer.register(
            "minis-config",
            com.rikkaminis.app.sandbox.offload.ConfigOffloadHandler(this),
        )
        NativeOffloadServer.register("minis-browser-use", BrowserUseOffloadHandler(this))
        // T188: minis-sessions-cli — agent-side query of chat history.
        // Registers next to the other minis-* tools so PRootKernel.
        // installHandlerStubs() picks it up on the next rootfs boot
        // (writes a 17-byte exit-0 stub at /usr/local/bin/minis-sessions-cli
        // so PATH lookup succeeds; PRoot intercepts the execve before
        // the stub runs and routes to this handler).
        NativeOffloadServer.register("minis-sessions-cli", SessionsOffloadHandler(chatRepository, this))
        // [T-minis-fastio] minis-fastio — file-intensive primitives (du / rm -r)
        // executed by this process on the real filesystem instead of through
        // PRoot's ptrace boundary. Read-only `du` is ungated; `rm` goes through
        // OffloadGate (ASK_ONCE) before touching anything.
        NativeOffloadServer.register("minis-fastio", FastioOffloadHandler(this))
        // T322: android-shizuku-cli — privileged Android control via Shizuku.
        // The handler short-circuits with a typed error envelope when the
        // user hasn't installed / started / authorized Shizuku, so we
        // can register unconditionally; ShizukuManager.init below wires
        // up the binder lifecycle listeners + StateFlow.
        NativeOffloadServer.register("android-shizuku-cli", ShizukuOffloadHandler(this))
        com.rikkaminis.app.offload.ShizukuManager.init(this)

        // T-android-minis-debug-cli: shell-side CLI wrapper around the in-app
        // DebugServer (127.0.0.1:5321) JSON-RPC. DEBUG-only — Release builds
        // ship neither the DebugServer nor this handler, so the
        // `/usr/local/bin/minis-debug` stub is also absent (PRootKernel.
        // installHandlerStubs enumerates currently-registered handlers).
        if (BuildConfig.DEBUG) {
            NativeOffloadServer.register(
                "minis-debug",
                com.rikkaminis.app.sandbox.offload.DebugOffloadHandler(this),
            )
        }

        NativeOffloadServer.start(RootfsManager.getInstance(this).rootfsDir)

        // [feat/host-status-snapshot] Publish host physical state (battery /
        // storage / network / doze / uptime) into `<rootfs>/run/minis-host-status.json`
        // so guest scripts answer "how much battery is left" with a `cat`
        // instead of an offload RPC round-trip. Started after the offload
        // server because both live under the same rootfs, and wrapped because a
        // diagnostics publisher must never be able to abort onCreate. The
        // publisher no-ops while the rootfs is still being extracted and picks
        // it up on the next heartbeat — no extra readiness hook needed.
        runCatching {
            // [storage-reclaim-observation-1201 B] Restore the low-space latch
            // BEFORE the heartbeat starts: the first beat can arrive within
            // milliseconds, and an unrestored latch would re-notify a device
            // that was already told (the flag lives in StorageBudget's prefs).
            val prefs = getSharedPreferences(
                com.rikkaminis.app.data.storage.StorageBudget.PREFS,
                MODE_PRIVATE,
            )
            com.rikkaminis.app.data.storage.StorageObservationRuntime.restoreLowSpace(
                prefs.getBoolean(
                    com.rikkaminis.app.data.storage.StorageBudget.KEY_LOW_SPACE_LATCHED,
                    false,
                ),
            )
            HostStatusSnapshot.start(this, RootfsManager.getInstance(this).rootfsDir)
        }.onFailure {
            AppLogger.warning("HostStatusSnapshot", "start failed: ${it.javaClass.simpleName}: ${it.message}")
        }

        // Initialize session activity tracker for foreground service management
        SessionActivityTracker.init(this)

        // [memory-pressure-gate] Wire the process-RSS gate into app-level
        // resources: reclaim hook = idle shell teardown (releases PRoot
        // tracer native footprint) + browser tab eviction + GC; pressure
        // listener = structured log line. Without these, acquireSlot's
        // memory check would have nothing to reclaim and no signal.
        MemoryPressureGate.reclaimHook = {
            runCatching { ExecutionCoordinator.recycleIdleShells() }
            runCatching { sharedBrowserTabPool.evictIdleTabs() }
        }
        MemoryPressureGate.pressureListener = { level, anonMB, src, crossed ->
            // [LOOP-1030 R1-b] 1s tick 与准入路径分开记账：旧实现把每一行都标成
            // "admission delayed 500ms"，四天 3881 行里真实准入 ≤29 行，审计据此
            // 把「门升到 3875 次」读成事实。`crossed=false` 是滞回带续报
            // （占 ELEVATED 行 96.2%），不是新的越线事件。
            val effect = when {
                src == MemoryPressureGate.SRC_TICK -> "observe-only tick sample (no admission effect)"
                level == MemoryPressureLevel.CRITICAL -> "admission throttled (reclaim + 2s wait)"
                else -> "admission delayed 500ms"
            }
            AppLogger.warning("MemoryPressureGate", "level=$level anon=${anonMB}MB " +
                "rss=${MemoryPressureGate.rssMb()}MB src=$src crossed=$crossed — $effect")
        }
        // [fix/memory-gate-anon-metric] 档位跃迁落探针日志（含降档）。这是"正常重活
        // 会不会常穿越梯子"的经验依据——阈值 450/1200 后面靠穿越频率复核，不靠拍脑袋。
        com.rikkaminis.app.service.tierListener = { from, to, anonMB ->
            runCatching {
                com.rikkaminis.app.diagnostics.MemorySpikeRecorder.onEvent(
                    "gate:${to.name.lowercase()}",
                    "from=$from anon=${anonMB}MB rss=${MemoryPressureGate.rssMb()}MB",
                )
            }
            Unit
        }

        // [SYMPTOM-A F-A1] 影子水线（800MB anon）：只观测，不驱动任何行为。
        // 依据：三天 anon 峰值 1032/585/552MB，而 1200 的硬分支三天 0 次触发 ——
        // "把硬门槛降到 800 会不会天天触发"只能靠这台影子机回答，不能靠猜。
        // 它走自己的工作线程纪律（1s tick）与独立状态机，不动回收/准入。
        com.rikkaminis.app.service.shadowTierListener = { src, from, to, anonMB, rssMB ->
            runCatching {
                AppLogger.info(
                    "MemGateShadow",
                    "src=$src from=$from to=$to anon=${anonMB}MB rss=${rssMB}MB — observe-only, no reclaim/admission change",
                )
            }
            Unit
        }

        // [offload-rss-governance] 把 OffloadRssProbe 的「观测」接到「治理」：
        // 当 offload handler 的累计/单次 VmRSS 增量越过阈值时，回收 idle 的
        // PRoot tracer（释放其 native 足迹）+ 触发 GC 善后。补上之前「只打点
        // 不回收」的口径漏洞——泄漏涨在 app 主进程（offload server / native
        // 映射），而非 PRoot child，之前的 child-RSS 高水位读不到它。
        com.rikkaminis.app.sandbox.OffloadRssProbe.governanceHook = {
            runCatching { ExecutionCoordinator.recycleIdleShells() }
            runCatching { sharedBrowserTabPool.evictIdleTabs() }
            // [fix/memory-hardening-governor] 治理动作对齐治理器：offload 泄漏
            // 涨在 app 自身（缓存/映射），只回收 idle shell 治不了「正在跑的
            // 那个 handler」。丢可重建缓存是安全的（handler 不读 markdown/
            // KaTeX 缓存），GC 仍留给无工具在跑的时机。
            runCatching { clearMarkdownParseCachesForMemoryPressure() }
            runCatching { KatexWebViewPool.clearRenderCacheForMemoryPressure() }
            // [ARCH-03] 两个「KaTeX 缓存」是不同对象、同名前缀：上面只回收
            // pool 的渲染结果缓存，64 MB 的 KaTeXRendererCache（display 模式
            // 位图）此前从不在任何回收路径里。它是纯派生状态，丢了下次重渲染。
            runCatching { KaTeXRendererCache.clearForMemoryPressure() }
        }

        // [fix/memory-hardening-governor] 采样器只观测，这里给它「动手」的能力。
        // 动作与 onTrimMemory(CRITICAL) 完全一致（同一批可重建缓存 + idle 资源），
        // 区别只在于触发源是 app 自身 RSS 而不是系统内存压力。
        com.rikkaminis.app.service.AppMemoryGovernor.dropCachesHook = {
            runCatching { clearMarkdownParseCachesForMemoryPressure() }
            runCatching { KatexWebViewPool.clearRenderCacheForMemoryPressure() }
            runCatching { KaTeXRendererCache.clearForMemoryPressure() } // [ARCH-03] 同上，两个缓存都要丢
            runCatching { sharedBrowserTabPool.evictIdleTabs() }
            runCatching { ExecutionCoordinator.recycleIdleShells() }
        }
        com.rikkaminis.app.service.AppMemoryGovernor.gcHook = {
            runCatching { System.gc() }
        }
        com.rikkaminis.app.service.AppMemoryGovernor.observer = { action, rssMb ->
            Log.w("MinisApp", "[memory-governor] $action rss=${rssMb}MB")
            runCatching {
                com.rikkaminis.app.diagnostics.MemorySpikeRecorder.onEvent(
                    "govern:${action.name.lowercase()}",
                    "rss=${rssMb}MB",
                )
            }
        }

        // [T-android-session-paused-badge] Per-session badge-state queue
        // displayed in the session-list cell corner. Init early so the
        // session list can read persisted PAUSED badges on first compose.
        com.rikkaminis.app.service.SessionBadgeStore.init(this)

        // [T-android-session-paused-badge-hardkill] Reconcile PAUSED badges
        // against the DB's interrupted-session set. The lifecycle-callback push
        // (onActivityStarted, below) only fires on a graceful background→
        // foreground round-trip; a hard kill (force-quit / process death) never
        // runs it, so the badge would be missing after restart. The persisted
        // message tail is the durable source of truth — scan it off-main and
        // reconcile. Runs after init() so it merges with the restored queues.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            // [audit-0917] Same guard as the foreground path: this scope uses
            // the default handler, so an unguarded badge-store failure here
            // crashed the app at cold start.
            runCatching {
                // [fix/meta1028-d1 F-03] `null` = the tail query failed. Skip the
                // reconcile and keep the persisted badges: reconciling to an
                // empty set (the pre-fix behaviour of the two swallowing
                // runCatching layers) dropped EVERY PAUSED badge and persisted
                // the pruned map. badgeReconcileInput also applies the
                // "active ⇒ never paused" rule to the streaming set (empty at
                // cold start, but shared with the foreground path).
                //
                // [gpt62-chat-state S3] Snapshot the transcript/run revision
                // BEFORE the suspending query. `interruptedSessionIds()` reads
                // the whole history; a run that FINISHES inside that window
                // leaves the answer stale, and writing it re-adds PAUSED to a
                // session that has just completed (the reported symptom). The
                // apply step refuses when the revision moved.
                val revisionAtRead = com.rikkaminis.app.service.SessionBadgeRevision.current()
                val interrupted = badgeReconcileInput(
                    chatRepository.interruptedSessionIds(),
                    SessionActivityTracker.activeSessions.value,
                )
                if (interrupted == null) {
                    android.util.Log.w(
                        "MinisApp",
                        "cold-start badge reconcile skipped: interrupted-tail query failed",
                    )
                } else {
                    com.rikkaminis.app.service.SessionBadgeStore
                        .reconcileInterruptedSessionsIfCurrent(interrupted, revisionAtRead)
                }
            }.onFailure {
                android.util.Log.w("MinisApp", "cold-start badge reconcile failed: ${it.message}")
            }
        }

        // [fix/partial-stream-recovery] Cold-start recovery of streamed partial
        // content: a process kill mid-answer leaves the partial content only in
        // the worker's stream.jsonl staging file (client-side flush points all
        // live on turn-exit paths). Recover the deltas into the owning session
        // as an assistant message + truncation reminder, then delete the dir.
        // Runs off-main after chatRepository is up; same guarded-scope pattern
        // as the badge reconcile above.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            // [fix/stream-recovery-grace-race] Second pass inside the same
            // guarded scope, after one delayed interval: the first scan runs
            // before the UI settles and a kill-then-immediate-reopen staging
            // dir is younger than the 30s active grace, so it lands in
            // SKIP_ACTIVE (kept, never rescanned). One retry past the grace
            // closes that window without a recurring timer. Own runCatching
            // so a first-pass failure cannot skip it.
            runCatching {
                val recovered = com.rikkaminis.app.sandbox.offload.PartialStreamRecovery
                    .recover(this@MinisApp, chatRepository)
                if (recovered > 0) {
                    android.util.Log.i("MinisApp", "partial stream recovery: $recovered run dir(s)")
                }
            }.onFailure {
                android.util.Log.w("MinisApp", "partial stream recovery failed: ${it.message}")
            }
            runCatching {
                kotlinx.coroutines.delay(
                    com.rikkaminis.app.sandbox.offload.PartialStreamRecovery.RETRY_DELAY_MS,
                )
                val retried = com.rikkaminis.app.sandbox.offload.PartialStreamRecovery
                    .recover(this@MinisApp, chatRepository)
                if (retried > 0) {
                    android.util.Log.i(
                        "MinisApp",
                        "partial stream recovery (second pass): $retried run dir(s)",
                    )
                }
            }.onFailure {
                android.util.Log.w("MinisApp", "partial stream recovery retry failed: ${it.message}")
            }
        }

        // [dv20-A4-A05] Startup empty-session sweep. `cleanupIfEmptyOnExit()`
        // hangs off Compose's `onDispose`, which never runs on process death,
        // task-swipe or a crash — so a message-less row inserted before the
        // first send lands is stranded forever, and the user sees "sometimes
        // the empty chat disappears, sometimes it doesn't". The repository
        // backstop for exactly that (`ChatRepository.deleteEmptySessions`)
        // had zero production callers, and its exclusion-list source
        // (`ChatViewModelStore.activeSessionIds()`) was equally unwired.
        // Runs off-main (Room DELETE) with the live VM ids as the exclusion
        // set: a cached store means the agent loop may still be streaming,
        // so those rows are never swept even at zero messages.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching {
                val swept = chatRepository.deleteEmptySessions(
                    com.rikkaminis.app.ui.chat.ChatViewModelStore.activeSessionIds(),
                )
                if (swept > 0) {
                    android.util.Log.i("MinisApp", "startup empty-session sweep: $swept row(s)")
                }
            }.onFailure {
                // [audit-0917] Same guarded-scope rule as the badge reconcile:
                // this scope uses the default handler, so an unguarded Room
                // failure here would crash the app at cold start.
                android.util.Log.w("MinisApp", "empty-session sweep failed: ${it.message}")
            }
        }

        // T180-bg-notif: background-settings + task-completion notifier.
        // The notifier is wired into SessionActivityTracker's completion
        // hook so any session whose stream finishes (success or error)
        // posts a tap-to-open notification when the app is backgrounded.
        // Mirrors iOS BackgroundKeepAliveManager.postBackgroundTaskNotification.
        backgroundSettingsRepository = BackgroundSettingsRepository(this)
        backgroundTaskNotifier = BackgroundTaskNotifier(
            context = this,
            chatRepository = chatRepository,
            backgroundSettings = backgroundSettingsRepository,
            isAppForeground = ::isAppForeground,
        )
        SessionActivityTracker.setCompletionListener { sessionId, isError ->
            backgroundTaskNotifier.notifyTaskCompleted(sessionId, isError)
            // [feat/scheduled-tasks-l0] Same single-listener chain: let the
            // scheduled runner settle its dispatches (B5: never add a second
            // listener — setCompletionListener overwrites).
            com.rikkaminis.app.scheduled.ScheduledTaskRunner.onSessionSettled(
                this@MinisApp,
                sessionId,
                isError,
            )
            // [feat/auto-backup-external-mirror] A settled session is exactly
            // when the work documents just changed, so this is the natural
            // mirror trigger (the throttle inside MirrorStore collapses a
            // burst of settlements into one stat walk). Same single-listener
            // chain — appended here, never a second listener.
            com.rikkaminis.app.backup.MirrorStore.runAsync(this@MinisApp)
        }

        // [T-android-config-confirm-timeout] Wire the config-confirm background
        // notifier into the (Context-free) gate, so a minis-config approval that
        // is waiting while the app is backgrounded nudges the user before the
        // 120s timeout. Mirrors iOS ConfigConfirmationGate.notifyIfBackgrounded.
        val configConfirmNotifier = com.rikkaminis.app.notification.ConfigConfirmNotifier(
            context = this,
            backgroundSettings = backgroundSettingsRepository,
            isAppForeground = ::isAppForeground,
        )
        com.rikkaminis.app.config.confirm.ConfigConfirmationGate.backgroundNotifier = {
            configConfirmNotifier.notifyIfBackgrounded(it)
        }
        com.rikkaminis.app.config.confirm.ConfigConfirmationGate.cancelNotification = {
            configConfirmNotifier.cancel(it)
        }

        // Track foreground state via ActivityLifecycleCallbacks. Counting
        // started/stopped balances out around configuration changes (the
        // Activity is briefly destroyed-then-created, so the count would
        // momentarily drop to zero if we used onResume/onPause). Started/
        // stopped is more conservative — counts non-zero while the
        // Activity is even partially visible.
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {
                val wasBackgrounded = foregroundActivityCount == 0
                foregroundActivityCount++
                if (wasBackgrounded) _isAppForegroundFlow.value = true
                // T-MIUI-FGS-race: app came to the foreground — unhide FG
                // service starts and refresh it if a session was running.
                // Must set the flag BEFORE the badge work so a
                // concurrent setActive in the stream can start the service.
                if (wasBackgrounded) {
                    SessionActivityTracker.setAppForeground(true)
                    SessionActivityTracker.maybeRefreshService()
                }
                // [T-auto-backup-assets] Daily asset backup wakes on the
                // background→foreground beat. runIfDue is a cheap no-op
                // unless enabled AND the calendar day rolled over.
                if (wasBackgrounded) {
                    com.rikkaminis.app.backup.AutoBackupManager.runIfDue(this@MinisApp)
                }
                // [feat/scheduled-tasks-l0] Daily scheduled tasks wake on the
                // same background→foreground beat (brief §2: trigger shape
                // mirrors AutoBackupManager; no alarm, no workmanager, L0).
                if (wasBackgrounded) {
                    com.rikkaminis.app.scheduled.ScheduledTaskRunner.runIfDue(this@MinisApp)
                }
                // [feat/auto-backup-external-mirror] The background→foreground
                // beat is the second mirror trigger: a user switching away and
                // back after working in another app is a natural "just edited"
                // moment. runAsync self-gates on enabled + throttle.
                if (wasBackgrounded) {
                    com.rikkaminis.app.backup.MirrorStore.runAsync(this@MinisApp)
                }
                // T298: as soon as the app transitions background → foreground,
                // clear any task-completed notifications still in the tray.
                // The user is back in front of the app — there's no point
                // making them swipe away a "task completed" entry for the
                // result they're about to look at directly.
                if (wasBackgrounded && ::backgroundTaskNotifier.isInitialized) {
                    backgroundTaskNotifier.cancelAllCompletedNotifications()
                }
                // [T-android-session-paused-badge-hardkill] On foreground,
                // reconcile PAUSED badges from the DB tail (authoritative
                // interrupted-state) instead of the old heuristic that marked
                // every STILL-ACTIVE session paused. That heuristic was wrong:
                // a session still in activeSessions after backgrounding kept
                // RUNNING (keep-alive) — it is executing, not paused — which
                // surfaced a ⏸ badge on a live, spinning session. The DB tail
                // only looks "interrupted" for a session whose loop is actually
                // stranded; we additionally exclude currently-active sessions so
                // a mid-loop running session is never flagged.
                if (wasBackgrounded) {
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                        // [audit-0917] Wrap the reconcile call itself. The two
                        // reads above are guarded, but the badge-store write was
                        // not — and this scope is a bare CoroutineScope with the
                        // default handler, so a failure crashed the app on a
                        // foreground transition (badge store IO on a corrupt
                        // prefs file, etc.). A missed badge must never be fatal.
                        runCatching {
                            // [fix/meta1028-d1 F-03] Same contract as the
                            // cold-start path: null = unknown, keep the badges.
                            //
                            // [gpt62-chat-state S3] Same revision guard too —
                            // this is the SECOND trigger the defect reached, and
                            // fixing only the cold-start one would leave the
                            // reported symptom reproducible every time the user
                            // returns to the app mid-completion.
                            val revisionAtRead =
                                com.rikkaminis.app.service.SessionBadgeRevision.current()
                            val interrupted = badgeReconcileInput(
                                chatRepository.interruptedSessionIds(),
                                SessionActivityTracker.activeSessions.value,
                            )
                            if (interrupted == null) {
                                android.util.Log.w(
                                    "MinisApp",
                                    "foreground badge reconcile skipped: interrupted-tail query failed",
                                )
                            } else {
                                com.rikkaminis.app.service.SessionBadgeStore
                                    .reconcileInterruptedSessionsIfCurrent(interrupted, revisionAtRead)
                            }
                        }.onFailure {
                            android.util.Log.w("MinisApp", "foreground badge reconcile failed: ${it.message}")
                        }
                    }
                }
            }
            override fun onActivityResumed(activity: Activity) {
                // [memory-maintenance-batch-1203] Reliable execution
                // opportunity: every return to the app. The loop's own trigger
                // policy decides whether anything is due (thresholds, wait
                // window, backoff, budget), and this call is a cheap no-op when
                // nothing is. Deliberately NOT a scheduler: the task contract
                // allows "run at an existing reliable opportunity" and forbids
                // claiming cold-background precision this batch cannot verify.
                runMemoryMaintenanceIfDue()
                // T-android-crash-freq-share: if checkAtLaunch flagged a
                // recent burst, show the share-logs dialog on the first
                // Activity that resumes. One-shot — clears the pending
                // list internally so config-change re-resumes don't
                // re-prompt. Safe no-op when nothing is pending.
                com.rikkaminis.app.crash.CrashFrequencyDetector.maybeShowOnActivity(activity)
                // T219-1: re-probe mounted-folder writability on every
                // foreground resume so OS permission revocations (user
                // toggled "Allow access" off in system Files, removable
                // storage unmounted, etc.) propagate into the UI badge
                // and the read-only enforcement gate. Mirrors iOS
                // MountedFoldersManager.refreshAllWritability().
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                    runCatching { mountedFoldersStore.refreshWritability() }
                }
            }
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {
                foregroundActivityCount = (foregroundActivityCount - 1).coerceAtLeast(0)
                if (foregroundActivityCount == 0) {
                    _isAppForegroundFlow.value = false
                    // T-MIUI-FGS-race: app is now fully invisible — stop
                    // initiating new FG-service starts so a background
                    // kill can't race a startForeground deadline.
                    SessionActivityTracker.setAppForeground(false)
                    // [T-android-config-confirm-timeout] The user switched away
                    // while a config-confirm dialog may still be showing — nudge
                    // them so they can come back before the 120s timeout.
                    com.rikkaminis.app.config.confirm.ConfigConfirmationGate.notifyPending()
                    // [feat/auto-backup-external-mirror] The foreground→background
                    // beat is the third mirror trigger (2026-10-29 silent-mirror
                    // revision: the settings row lost its manual sync button — the
                    // mirror must flush on its own, and switching away is the one
                    // moment after the last edit where the process is still alive).
                    // Self-gates on enabled + single-flight + the coalescing
                    // window inside MirrorStore.
                    com.rikkaminis.app.backup.MirrorStore.runAsync(this@MinisApp)
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })

        // Initialize offload permission manager
        OffloadPermissionManager.init(this)

        // [P2-proot-native-leak] Background shell-recycle sweeper. Long-lived
        // PRoot persistent shells leak native memory monotonically (measured
        // 6.2-6.9GB on 2026-08-07, enough to OOM the device). The sweeper runs
        // on the app IO scope and terminates any shell idle for >10 min
        // (see ExecutionCoordinator.recycleIdleShells); the next command in
        // that session transparently re-spawns a fresh PRoot. Post-command
        // completion also enforces a hard 512MB native-heap water mark. Cheap
        // no-ops when no shells exist.
        applicationScope.launch {
            while (isActive) {
                try {
                    ExecutionCoordinator.recycleIdleShells()
                    // [P2-proot-resource-hygiene] On the same low cadence, sweep
                    // PRoot's temp cache once no shell needs it. Long-running
                    // usage accumulates transients in cache/proot-tmp which grow
                    // disk/IO pressure over weeks (a "flash crash" contributor).
                    // No-op when any shell is alive (see implementation).
                    ExecutionCoordinator.cleanupProotTmp()
                } catch (t: Throwable) {
                    Log.w("MinisApp", "recycleIdleShells failed: ${t.message}")
                }
                kotlinx.coroutines.delay(com.rikkaminis.app.sandbox.ExecutionCoordinator.idleSweepIntervalMs())
            }
        }

        // Initialize speech-recognition adapter layer (system + provider engines).
        com.rikkaminis.app.speech.SpeechRecognitionManager.init(this)

        // Refresh model lists once per calendar day (mirrors iOS MinisApp.swift).
        // Runs per-instance in parallel; `autoRefreshModels` skips instances with custom models.
        providerRepository.refreshAllModelsIfNeeded(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
        )

        // Propagate system timezone and HTTP-proxy changes into the sandbox.
        // iOS recomputes TZ for every command (ISHShellExecutor.m:335-353);
        // here we update PRootKernel.customEnvironment and push `export …`
        // into every live shell so interactive sessions pick up the change
        // without a restart.
        val sandboxSystemReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO)
                when (intent.action) {
                    Intent.ACTION_TIMEZONE_CHANGED -> scope.launch {
                        try {
                            ExecutionCoordinator.broadcastTimezoneChange()
                        } catch (t: Throwable) {
                            Log.w("MinisApp", "broadcastTimezoneChange failed: ${t.message}")
                        }
                    }
                    android.net.Proxy.PROXY_CHANGE_ACTION -> scope.launch {
                        try {
                            ExecutionCoordinator.broadcastProxyChange()
                        } catch (t: Throwable) {
                            Log.w("MinisApp", "broadcastProxyChange failed: ${t.message}")
                        }
                    }
                }
            }
        }
        registerReceiver(
            sandboxSystemReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction(android.net.Proxy.PROXY_CHANGE_ACTION)
            },
        )

        // Debug server: only start in debug builds (NEVER in release)
        if (BuildConfig.DEBUG) {
            try {
                com.rikkaminis.app.debug.DebugServer(this).start()
            } catch (e: Exception) {
                Log.w("MinisApp", "Failed to start debug server: ${e.message}")
            }
        }

        // T268: one-shot migration of pre-T266 internal alarms into the
        // system Clock app. Pre-T266 builds wrote alarms into Minis's own
        // SharedPreferences + AlarmManager; T266 retired that path but old
        // installs still have ghost entries that fire only inside Minis.
        // Replay each future-dated entry through the same SET_ALARM /
        // SET_TIMER intents the new path uses, then clear prefs so the
        // migration runs at most once. Wrapped in runCatching so an
        // unexpected prefs shape never blocks app launch.
        runCatching { migrateGhostAlarms() }
            .onFailure { Log.w("MinisApp", "ghost alarm migration failed: ${it.message}") }
    }

    /**
     * [audit-0919 F-176] Weekday list for [android.provider.AlarmClock.EXTRA_DAYS],
     * or null when there is no repeat to preserve (ONCE / unknown).
     *
     * [fix/extra-days-container] The concrete container type is load-bearing,
     * not cosmetic. `AlarmClock.EXTRA_DAYS` is specified as an
     * `ArrayList<Integer>` ("The value is an ArrayList&lt;Integer&gt;"), and a
     * strict consumer reads it with `getIntegerArrayListExtra` →
     * `BaseBundle.getArrayList(key, Integer.class)` → `getValue(key,
     * ArrayList.class, Integer.class)` → `ArrayList.class.cast(object)`.
     * A `ClassCastException` there is caught, typeWarned and turned into
     * **null** — not an error the caller can see — so the alarm silently
     * replays as a one-shot: precisely the downgrade this replay path exists
     * to avoid. Two wrong containers both end in that null:
     *   - `IntArray` (what this function used to return) parcels as `int[]`;
     *   - `listOf(...)` returns `java.util.Arrays$ArrayList`, which is not a
     *     `java.util.ArrayList` either — only `arrayListOf(...)` is.
     * Note `Intent.putExtra` has no `ArrayList` overload, so the value binds
     * to `putExtra(String, Serializable)`; that still lands the ArrayList in
     * the Bundle unchanged, which is exactly what the reader casts to.
     * [AlarmOffloadHandler] (the other ACTION_SET_ALARM writer in this repo)
     * passes an `ArrayList` for the same reason — the two must agree.
     */
    private fun daysForRepeatMode(repeatMode: String): ArrayList<Int>? = when (repeatMode) {
        // Calendar.DAY_OF_WEEK constants: SUNDAY=1 … SATURDAY=7.
        // DAILY replays as all seven days; WEEKDAYS as Mon-Fri.
        "DAILY" -> arrayListOf(1, 2, 3, 4, 5, 6, 7)
        "WEEKDAYS" -> arrayListOf(2, 3, 4, 5, 6)
        else -> null  // ONCE / unknown — no repeat to preserve.
    }

    /**
     * [native-oom Phase 1] True when the current process is the isolated
     * `:toolservice` process (see [ToolExecutionService]). Used by [onCreate]
     * to skip the heavy main-process subsystem initialisation (below) and
     * instead let ToolExecutionService own the tool-specific dependency
     * graph — mirroring how `:modelservice` skips app init.
     */
    private fun isToolServiceProcess(): Boolean {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                Application.getProcessName()?.endsWith(":toolservice") == true
            } else {
                // minSdk 26 (< API 28): fall back to ActivityManager pid lookup.
                val am = getSystemService(ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return false
                val pid = android.os.Process.myPid()
                am.runningAppProcesses?.any { it.pid == pid && it.processName.endsWith(":toolservice") } == true
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** Process-lifetime subscription. Unlike the main monitor, this never touches sandbox DNS. */
    private fun startModelServiceNetworkMonitoring() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        runCatching {
            registerModelServiceNetworkChanges { onChanged ->
                // Observe the default route for this app, including a VPN, not
                // churn on secondary interfaces that don't carry these requests.
                manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = onChanged()
                    override fun onLost(network: Network) = onChanged()
                })
            }
        }.onFailure { Log.w("MinisApp", "Worker network callback registration failed", it) }
    }

    /**
     * [model-exec-service] True when the current process is the isolated
     * `:modelservice` process (see [ModelExecutionService]). Used by
     * [onCreate] to skip the heavy subsystem initialisation that would
     * otherwise race the main process for the native-offload abstract
     * socket / Room / PRoot.
     */
    private fun isModelServiceProcess(): Boolean {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                Application.getProcessName()?.endsWith(":modelservice") == true
            } else {
                // minSdk 26 (< API 28): fall back to ActivityManager pid lookup.
                val am = getSystemService(ACTIVITY_SERVICE) as? android.app.ActivityManager ?: return false
                val pid = android.os.Process.myPid()
                am.runningAppProcesses?.any { it.pid == pid && it.processName.endsWith(":modelservice") } == true
            }
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * [audit-0919 F-280] T268: replay any pre-T266 internal alarm/timer entries from
     * minis_alarms_prefs through SET_ALARM / SET_TIMER, then clear the
     * prefs blob so subsequent launches no-op. Past-dated entries are
     * dropped (the OS never re-fires them anyway). Idempotent: if the
     * blob is missing or empty the function returns immediately.
     *
     * Silent migration rather than an in-app dialog — Application has no
     * Activity context to host one, and the user-visible outcome (alarms
     * reappear in their Clock app) is what they want regardless of any
     * prompt.
     *
     * [audit-0919 F-280] The old closing sentence ("AlarmOffloadManager's
     * PendingIntents are left in place; the OS will fire them once more if
     * scheduled") is no longer accurate: AlarmOffloadManager's scheduling half
     * was deleted in this batch (zero production callers — see that class's
     * KDoc), and this function clears the prefs blob unconditionally, so
     * nothing can schedule a new internal alarm. A PendingIntent left behind by
     * an *older build* can still fire once, which is why AlarmReceiver keeps
     * its onAlarmFired cleanup path.
     *
     * [audit-0919 F-176] "Past-dated entries are dropped" is now true for every
     * past entry (see the guard in the loop) — previously it only held for
     * past timers and past one-shots.
     *
     * [fix/extra-days-container] This KDoc previously sat above
     * [daysForRepeatMode] (a function it does not describe) after an earlier
     * insertion landed between the two; it is back on the function it
     * documents.
     */
    private fun migrateGhostAlarms() {
        val prefs = getSharedPreferences("minis_alarms_prefs", Context.MODE_PRIVATE)
        val raw = prefs.getString("alarms_json", null) ?: return
        if (raw.isBlank() || raw == "[]") return
        val arr = org.json.JSONArray(raw)
        if (arr.length() == 0) {
            prefs.edit().remove("alarms_json").apply()
            return
        }
        val now = System.currentTimeMillis()
        var migrated = 0
        var skipped = 0
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val triggerAt = entry.optLong("triggerAtMs", 0L)
            val isTimer = entry.optString("type") == "timer"
            val repeatMode = entry.optString("repeatMode", "ONCE")
            // [audit-0919 F-176] "Past-dated entries are dropped" must hold for
            // EVERY past entry, not just one-shots. The old two-branch guard
            // only skipped (a) past timers and (b) past entries whose
            // repeatMode was exactly "ONCE", so a past DAILY / WEEKDAYS alarm
            // fell through and was rebuilt as a one-shot via ACTION_SET_ALARM —
            // the opposite of what this KDoc promised, and it silently dropped
            // the repeat semantics (only HOUR/MINUTES survive, no EXTRA_DAYS).
            // A malformed entry with no triggerAtMs at all (optLong default 0)
            // matched neither branch either, becoming a 00:00 alarm.
            //
            // One guard now covers all three cases. Rebuilding a past *repeating*
            // alarm is not a "recovery" — the user's Clock app already owns that
            // schedule (T266 moved scheduling there), and a fresh one-shot at the
            // same wall-clock time is strictly worse than dropping it.
            val isPast = triggerAt in 1L..now
            if (isPast || triggerAt <= 0L) {
                skipped++; continue
            }
            val migrationOk = runCatching {
                if (isTimer) {
                    val secs = entry.optInt("durationSec", -1)
                    val remaining = ((triggerAt - now) / 1000L).toInt()
                    if (remaining <= 0 && secs <= 0) return@runCatching false
                    val intent = android.content.Intent(android.provider.AlarmClock.ACTION_SET_TIMER).apply {
                        putExtra(android.provider.AlarmClock.EXTRA_LENGTH, if (remaining > 0) remaining else secs)
                        putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, entry.optString("label", "Timer"))
                        putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    true
                } else {
                    val intent = android.content.Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
                        putExtra(android.provider.AlarmClock.EXTRA_HOUR, entry.optInt("hour", 0))
                        putExtra(android.provider.AlarmClock.EXTRA_MINUTES, entry.optInt("minute", 0))
                        putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, entry.optString("label", "Alarm"))
                        putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                        // [audit-0919 F-176] Preserve repeat semantics for the
                        // entries we DO replay. Without EXTRA_DAYS a DAILY /
                        // WEEKDAYS ghost comes back as a one-shot that never
                        // repeats — a silent downgrade the user only notices
                        // when the alarm doesn't fire tomorrow.
                        daysForRepeatMode(repeatMode)?.let {
                            putExtra(android.provider.AlarmClock.EXTRA_DAYS, it)
                        }
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                    true
                }
            }.getOrDefault(false)
            if (migrationOk) migrated++ else skipped++
        }
        // Clear the blob unconditionally — entries we couldn't replay are
        // still useless ghosts, and leaving the blob would re-trigger
        // migration on every launch.
        prefs.edit().remove("alarms_json").apply()
        Log.i("MinisApp", "T268 ghost alarm migration: migrated=$migrated skipped=$skipped (prefs cleared)")
    }

    /**
     * Coil global ImageLoader — registers [MinisImageFetcher] so `minis://`
     * URIs in Markdown images (e.g. `![alt](minis://attachments/x.png)`)
     * resolve to local files under /var/minis/.
     */
    override fun newImageLoader(): ImageLoader =
        ImageLoader.Builder(this)
            .components {
                add(MinisImageFetcher.Factory())
                add(MinisImageFetcher.UriFactory())
                // T-image-cache-mtime-35133: include File.lastModified() in
                // memory + disk cache key so Grok-style in-place rewrites of
                // minis://attachments/foo.jpg invalidate Coil's cached bitmap.
                add(MinisImageFetcher.MtimeKeyer())
                add(MinisImageFetcher.StringMtimeKeyer())
            }
            .build()

    override fun onTerminate() {
        // onTerminate is called only on emulators or when the system
        // explicitly tears down — real devices usually skip it. Still
        // worth marking the beacon: a present clean_exit on a real
        // device proves we shut down voluntarily; its absence is the
        // signal we care about for [LaunchCycleBeacon].
        try {
            com.rikkaminis.app.diagnostics.LaunchCycleBeacon.recordCleanExit(this)
        } catch (t: Throwable) {
            Log.w("MinisApp", "LaunchCycleBeacon.recordCleanExit failed: ${t.message}")
        }
        super.onTerminate()
    }

    /**
     * [memory-pressure-gate] System memory pressure callback. The OS calls
     * this on the main process when the whole device is under pressure —
     * the last signal we get before [onLowMemory] / process death.
     *
     * Defense ladder (in addition to the browser tab pool which already
     * trims its own WebViews via its own ComponentCallbacks2 registration):
     * - TRIM_MEMORY_RUNNING_MODERATE+: force a synchronous GC pass and
     *   reclaim idle shells (releases the PRoot tracer's native footprint).
     * - TRIM_MEMORY_RUNNING_CRITICAL: also notify [MemoryPressureGate] so
     *   new agent-loop slots wait for memory to recover before acquiring.
     *
     * Everything is wrapped in runCatching: a misbehaving recycle step must
     * never turn the trim callback itself into a second crash.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        runCatching {
            if (TrimPolicy.shouldReclaimShellsAndGc(level)) {
                // [P2-active-session-guard] Foreground pressure: recycle idle
                // shells unconditionally (that's side-effect-free for in-flight
                // work — only shells idle past the timeout are recycled), but
                // SKIP the synchronous System.gc() when a session is actively
                // executing (stream or tool in flight). A forced GC mid-execution
                // pauses all threads and can stall/abort the very task that's
                // driving the pressure — degrading the "peak-hour" experience the
                // trim callback is supposed to protect.
                val hasActiveWork = TrimReclaimPolicy.hasActiveWork(
                    activeSessionIds = SessionActivityTracker.activeSessions.value,
                    toolRunning = SessionActivityTracker.isToolRunning.value,
                )
                Log.w(
                    "MinisApp",
                    "onTrimMemory($level): reclaiming shells (foreground pressure, activeWork=$hasActiveWork)" +
                        (if (hasActiveWork) " — skipping sync gc" else " + gc"),
                )
                ExecutionCoordinator.recycleIdleShells()
            } else if (TrimPolicy.isBackground(level)) {
                Log.i("MinisApp", "onTrimMemory($level): background/UI-hidden — skip aggressive reclaim (keep view state)")
            }
            if (TrimPolicy.shouldEngageMemoryGate(level)) {
                // Flip the gate: new session admissions must wait for
                // RSS to drop below the critical watermark before acquiring.
                Log.w("MinisApp", "onTrimMemory($level): CRITICAL — memory gate engaged")
                // [fix/voice-crash-observability tail] Give lmkd a "self-rescue"
                // window: drop the markdown parse caches (inline/math/blocks Lru
                // caches hold large AnnotatedString backing arrays) and force a
                // second GC pass. The next render re-parses as cache misses —
                // acceptable when the alternative is being OOM-killed mid-voice-
                // dictation.
                runCatching { clearMarkdownParseCachesForMemoryPressure() }
                // [fix/audit-b22 / T2-L2] The KaTeX render caches hold up to
                // 64 MB of bitmaps each and were not part of this reclaim pass.
                // [ARCH-03] There are TWO of them and they are different
                // objects: `KatexWebViewPool`'s result cache (streaming chat)
                // and `KaTeXRendererCache` (display-mode formulas). Only the
                // first one used to be cleared here — the name prefix made the
                // second look covered. Drop both; the next render re-renders.
                runCatching { KatexWebViewPool.clearRenderCacheForMemoryPressure() }
                runCatching { KaTeXRendererCache.clearForMemoryPressure() }
            }
            // [R4-U F-07] ONE synchronous collection per trim callback, and none
            // while work is in flight. The two GC sites this replaces were in
            // the two branches above: on a TRIM_MEMORY_RUNNING_CRITICAL emission
            // that also satisfies `shouldReclaimShellsAndGc` (the foreground
            // case) an IDLE process collected twice back-to-back, while a
            // streaming one collected once regardless — the pause landing
            // mid-generation, which is the stall the [P2-active-session-guard]
            // comment above was written to prevent. The rule now lives in
            // [TrimReclaimPolicy] so the governor tick has to obey it too.
            if (TrimReclaimPolicy.shouldSyncGc(
                    reclaimsShells = TrimPolicy.shouldReclaimShellsAndGc(level),
                    engagesGate = TrimPolicy.shouldEngageMemoryGate(level),
                    hasActiveWork = TrimReclaimPolicy.hasActiveWork(
                        activeSessionIds = SessionActivityTracker.activeSessions.value,
                        toolRunning = SessionActivityTracker.isToolRunning.value,
                    ),
                )
            ) {
                System.gc()
            }
        }.onFailure {
            Log.w("MinisApp", "onTrimMemory($level) handler failed: ${it.message}")
        }
    }

}

/** Keep the worker callback independent of the main process's [NetworkMonitor.start]. */
internal fun registerModelServiceNetworkChanges(
    notifyWarmer: () -> Unit = { ConnectionWarmer.onNetworkChanged() },
    register: (() -> Unit) -> Unit,
) {
    register {
        NetworkMonitor.sharedLLMConnectionPool.evictAll()
        notifyWarmer()
    }
}
