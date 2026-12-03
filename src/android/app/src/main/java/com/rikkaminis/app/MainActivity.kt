package com.rikkaminis.app

import android.app.LocaleManager
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.Settings
import android.os.Build
import android.os.Bundle
import android.os.LocaleList
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import android.app.AlertDialog
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.rikkaminis.app.accessibility.AccessibilityRecoveryManager
import com.rikkaminis.app.offload.OffloadPermissionManager
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.rikkaminis.app.deeplink.DeepLinkAction
import com.rikkaminis.app.deeplink.DeepLinkCoordinator
import com.rikkaminis.app.deeplink.DeepLinkHandler

import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.ui.chat.ChatViewModelStore
import com.rikkaminis.app.ui.NewerDatabaseGuidanceScreen
import com.rikkaminis.app.ui.navigation.AppNavigation
import com.rikkaminis.app.ui.navigation.Routes
import com.rikkaminis.app.ui.navigation.safeNavigate
import com.rikkaminis.app.ui.settings.KEY_FONT_APP_BASE
import com.rikkaminis.app.ui.settings.KEY_KEEP_SCREEN_AWAKE
import com.rikkaminis.app.ui.settings.KEY_LANGUAGE
import com.rikkaminis.app.ui.settings.KEY_LAUNCH_SESSION
import com.rikkaminis.app.ui.settings.KEY_THEME_MODE
import com.rikkaminis.app.ui.settings.PREF_APPEARANCE
import com.rikkaminis.app.ui.settings.getAppearancePrefs
import com.rikkaminis.app.ui.settings.fontScaleForLevel
import com.rikkaminis.app.ui.settings.keepScreenAwakeEnabled
import com.rikkaminis.app.ui.theme.MinisTheme

private const val KEY_CURRENT_CHAT_SESSION_ID = "minis.current_chat_session_id"

// [P3-crash-recovery] 进程级持久化的 lastSessionId 现在住在 CrashRecoveryStore
// （独立 prefs 文件 + 写入时间戳）。native SIGABRT 不经过 Activity 生命周期，
// saved state 会丢；那个文件在每次进入 chat 路由时写入，作为崩溃后「重进即回到
// 崩溃前会话」的可靠来源。

class MainActivity : ComponentActivity() {

    private var navController: NavHostController? = null

    /**
     * [R2 F-11] The permission / a11y-repair dialog currently attached to this
     * Activity's window, if any. Held so [onDestroy] can dismiss it — a dialog
     * that is still showing when the window goes away leaks the window, and a
     * leaked window on the *next* `show()` is one of the ways
     * `BadTokenException` surfaces.
     */
    private var activePermissionDialog: AlertDialog? = null

    /**
     * T166: id of the chat the user is currently inside, mirrored from
     * the nav back-stack so [onSaveInstanceState] can persist it across
     * process death. Restored value is fed into [AppNavigation] as the
     * initial deep-link so the user lands back where they were.
     */
    private var currentChatSessionId: String? = null

    /**
     * T166: id of the chat to re-open on first composition after a
     * process-death restart. Set in [onCreate] from the saved state
     * bundle, consumed exactly once by [AppNavigation] via the
     * synthesised deep-link.
     */
    private var restoredChatSessionId: String? = null

    /**
     * T293 / issue #10: tracks whether [onStart] has fired at least once, so
     * that the very first ON_START (the cold-start one — already covered by
     * [com.rikkaminis.app.ui.navigation.AppNavigation]'s LaunchedEffect that
     * resolves [KEY_LAUNCH_SESSION]) is skipped here. Subsequent ON_STARTs
     * are background → foreground transitions, where the launch-session
     * preference must be honoured again so "New Chat on launch" actually
     * does what it says when the user resumes from the recents tray.
     */
    private var hasResumedFromBackground = false

    /**
     * T293 follow-up / launch-resume navigation fix: [onStart] fires while
     * the Activity (and therefore the current NavBackStackEntry) is still
     * STARTED — not RESUMED. `safeNavigate`'s RESUMED guard silently drops
     * the launch-session navigation in exactly that window, so "New Chat on
     * launch" did nothing when resuming from the recents tray (log evidence
     * 2026-09-01: "resume → mode=NewChat, navigating to …" logged, but the
     * destination never composed — no ChatScreen MOUNT for the new route).
     * Defer the actual navigate to the first [onResume] after [onStart].
     */
    private var pendingLaunchSessionRoute: String? = null

    /**
     * [W1118-T6 D11 F-05] Route a buffered share still has to land on.
     *
     * A Compose state (not a plain field) because the navigation is executed
     * from a [LaunchedEffect] after `setContent` composed: assigning it from
     * `onCreate`/`onNewIntent` (both outside composition) must schedule a
     * recomposition, and the effect re-runs on the value change.
     *
     * Consumed by the `LaunchedEffect(pendingShareChatRoute.value)` in
     * `setContent`, which asks [ShareHostPolicy.shareRouteAction] whether to
     * leave the stack alone, pop a covering dialog, or open a chat.
     */
    private val pendingShareChatRoute = mutableStateOf<String?>(null)

    /**
     * [r5-d2 D-F-06] Set right after THIS activity successfully launches some
     * other activity (camera, file picker, SAF document picker, a system
     * settings page, …). The next ON_START is then the *return leg of an
     * in-app sub-flow*, not "the app came back from the background" — and the
     * launch-session reroute must not treat it as one. Consumed (cleared) by
     * [onStart]; it deliberately stays set if the user wanders off elsewhere
     * from the launched app, costing one suppressed reroute — a much smaller
     * defect than wiping the back stack on every picker return.
     */
    private var selfLaunchedExternalUi = false

    /**
     * [r5-d2 D-F-06] Set by [onNewIntent] when a wake-up intent carries its
     * own destination (a resolvable deep link, or a share). The ON_START that
     * follows such an intent is part of the *same* wake-up, and a route queued
     * there would replace the destination the intent just navigated to with a
     * blank draft. Same shape as `AppNavigation`'s cold-start
     * `if (hasDeepLink) return` guard, which the warm path never had.
     */
    private var incomingWakeIntent = false

    /**
     * Used by the "go to settings" gate to open e.g. the app-details or
     * Notification Access settings page. We don't rely on the result —
     * [OffloadPermissionManager.requestSettingsGate] polls until the
     * permission actually changes (or times out).
     */
    private lateinit var settingsLauncher: ActivityResultLauncher<Intent>

    /**
     * State shuttled between the "Save to..." path of the safe-mode
     * crash-share dialog and the `crashSaveLauncher` registered in
     * [onCreate]. The lambda fires after the launcher's result callback
     * completes so the caller (which passes `finish()` for safe-mode)
     * can tear down the Activity once the file is on disk and the
     * follow-on ACTION_VIEW has been dispatched.
     */
    private var pendingCrashZip: java.io.File? = null
    private var pendingCrashSaveOnClosed: (() -> Unit)? = null

    // T-n01-andmenu-l10n: on Android 12 and below `LocaleManager.applicationLocales`
    // does not exist, so the saved language pick has no effect on framework
    // strings — including the labels of the system text-selection ActionMode
    // ("Cut" / "Copy" / "Paste"). Override the base Configuration so the
    // framework picks the right locale on those devices. No-op on 13+.
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.rikkaminis.app.i18n.LocaleWrap.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Register the crash-share "Save to..." launcher BEFORE the
        // safe-mode early-return below — ActivityResultLauncher must be
        // registered before STARTED, and the safe-mode path needs it.
        // The launcher pairs with `pendingCrashZip` to copy the zip into
        // whatever URI the user picked in the system file picker, then
        // opens that URI with ACTION_VIEW so they see it land.
        val crashSaveLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val targetUri = result.data?.data
            val zip = pendingCrashZip
            pendingCrashZip = null
            if (result.resultCode != android.app.Activity.RESULT_OK || targetUri == null || zip == null) {
                pendingCrashSaveOnClosed?.invoke()
                pendingCrashSaveOnClosed = null
                return@registerForActivityResult
            }
            try {
                contentResolver.openOutputStream(targetUri)?.use { out ->
                    java.io.FileInputStream(zip).use { input -> input.copyTo(out) }
                } ?: throw java.io.IOException("openOutputStream returned null")
                // Auto-open the saved file so the user sees where it
                // landed. ACTION_VIEW with the SAF URI hands control to
                // whatever app the system associates with .zip /
                // application/zip (file managers, archive viewers).
                try {
                    val view = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(targetUri, "application/zip")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(view)
                } catch (t: Throwable) {
                    android.util.Log.w("MainActivity", "ACTION_VIEW after save failed: ${t.message}")
                }
            } catch (t: Throwable) {
                android.util.Log.w("MainActivity", "crash zip save failed: ${t.message}")
                rollbackCreatedDocument(targetUri)
                android.widget.Toast.makeText(
                    this@MainActivity,
                    getString(com.rikkaminis.app.R.string.crash_freq_save_failed, t.message ?: ""),
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } finally {
                pendingCrashSaveOnClosed?.invoke()
                pendingCrashSaveOnClosed = null
            }
        }

        // Safe-mode short-circuit: if CrashFrequencyDetector tripped in
        // MinisApp.onCreate (≥THRESHOLD recent crash files), the
        // Application skipped all heavy init — no DB, no repos, no
        // offload server. We must NOT call setContent() / ChatViewModel /
        // any code that touches MinisApp's lateinit deps; doing so would
        // throw UninitializedPropertyAccessException and overwrite the
        // very crash logs we're trying to ship.
        //
        // We gate on isSafeMode() OR isInitSkipped(). The latch matters
        // because finishClose() clears `_safeMode` (so the NEXT cold start
        // boots fresh), which momentarily makes isSafeMode() return false
        // while this exact process has still skipped init. If the activity
        // recreates in that window (config change while the dialog is up),
        // the isSafeMode()==false branch would happily setContent() and
        // throw on the still-uninitialized `lateinit chatRepository`. The
        // latch is one-way for the process, so it stays true for the whole
        // life of this process no matter how often _safeMode flips.
        //
        // Pop the share/dismiss dialog directly and finish() on close so
        // the user's next launch starts fresh. The dialog UI uses
        // AlertDialog (system-level) which doesn't touch MinisApp state.
        if (com.rikkaminis.app.crash.CrashFrequencyDetector.isSafeMode() ||
            com.rikkaminis.app.crash.CrashFrequencyDetector.isInitSkipped()
        ) {
            android.util.Log.w("MainActivity", "safe-mode ON — showing crash share dialog and finishing")
            com.rikkaminis.app.crash.CrashFrequencyDetector.maybeShowOnActivity(
                activity = this,
                onClosed = { finish() },
                saveLauncher = { zip, onSaveDone ->
                    pendingCrashZip = zip
                    pendingCrashSaveOnClosed = onSaveDone
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/zip"
                        putExtra(Intent.EXTRA_TITLE, zip.name)
                    }
                    try {
                        crashSaveLauncher.launch(intent)
                    } catch (t: Throwable) {
                        android.util.Log.w("MainActivity", "CREATE_DOCUMENT launch failed: ${t.message}")
                        pendingCrashZip = null
                        pendingCrashSaveOnClosed = null
                        onSaveDone()
                    }
                },
            )
            return
        }

        // [T-android-downgrade-compat] Handle BEFORE anything that touches
        // MinisApp's lateinit deps — every one of them was skipped (see the
        // SHOW_NEWER_DB_GUIDANCE early return in MinisApp.onCreate), so
        // reaching them here would throw UninitializedPropertyAccessException.
        // Placed after the safe-mode block on purpose: safe mode has the more
        // generic remedy (a crash burst) and already owns its screen.
        //
        // This is not a crash — it is a recoverable state with a specific
        // remedy, and the database file has deliberately been left untouched.
        // Nothing on disk was migrated or dropped: Room was never constructed.
        if ((application as MinisApp).dbVersionDecision ==
            com.rikkaminis.app.data.db.DatabaseVersionGuard.Decision.SHOW_NEWER_DB_GUIDANCE
        ) {
            android.util.Log.w("MainActivity", "database is from a newer build — showing guidance screen")
            setContent { NewerDatabaseGuidanceScreen(onExit = { finishAndRemoveTask() }) }
            return
        }

        // T166: if we were killed by LMK while the user was inside a
        // chat, restore the sessionId now so the synthesised deep-link
        // re-opens it before any composable is composed. ChatViewModel
        // rehydrates messages from SQLite via session id, so the user
        // lands in the same chat with the same history rendered.
        // Process death loses streamJob coroutine state — any in-flight
        // stream is treated as cancelled and the user can tap Retry.
        // Honour the crash-frequency force-home grace: when the previous
        // boot tripped the burst detector we don't want LMK-restore to
        // drop the user straight back into the chat that may have been
        // the crash trigger. AppNavigation also reads this flag for its
        // own launch-mode resolution; gating restoredChatSessionId here
        // covers the path where saved-state would override the
        // launch-mode dispatch entirely.
        restoredChatSessionId = (savedInstanceState?.getString(KEY_CURRENT_CHAT_SESSION_ID)
            // [P3-crash-recovery] If the saved-state bundle is empty (native
            // SIGABRT doesn't write one), fall back to the process-level
            // last-session file written on every chat-route change. Either way,
            // honour the crash-frequency force-home grace so we don't drop the
            // user straight back into the chat that may have been the crash trigger.
            //
            // [fix/lang-switch-nav-jump] The process-level fallback must ONLY
            // fire on a true cold start (savedInstanceState == null, i.e. the
            // SIGABRT/LMK path where onSaveInstanceState never ran). On an
            // Activity recreation (configuration change — e.g. switching
            // language in Settings → Appearance) the bundle is non-null and is
            // the authoritative source: when the user is NOT inside a chat the
            // bundle carries no session id, and falling back to the stale
            // KEY_LAST_CHAT_SESSION_ID would yank them from Settings back into
            // the previous chat.
            //
            // [fix/coldstart-restore-vs-launch-mode] On a true cold start the
            // restore is ALSO gated on the Launch Session preference. We cannot
            // tell "the user closed the app" from "the system killed it" — the
            // beacon reports silent_kill for both, because onTerminate never
            // runs on a real device — so an unconditional restore overrode the
            // preference outright: with New Chat / Safe Start selected the app
            // still opened the previous conversation. The synthesised OpenSession
            // deep link makes AppNavigation skip its launch-mode dispatch
            // entirely (hasDeepLink), so this is the only place the preference
            // can still be honoured. Auto / Last Session keep the restore; every
            // other mode hands the decision back to the dispatcher.
            ?: if (savedInstanceState == null) {
                // [R4-U F-02] The restore is a synthesized OpenSession deep link,
                // and AppNavigation's dispatcher returns early on `hasDeepLink` —
                // so AUTO's fresh-within-15-minutes rule never ran on a cold
                // start: a record from three days ago reopened the old chat, and
                // a deleted session opened a dead chat. The dispatcher's rules
                // are re-applied here (pure core, see [ChatRoutePresence]), and a
                // stale / absent / draft-shaped record hands the decision back to
                // the dispatcher.
                val launchMode = getAppearancePrefs(this).getInt(KEY_LAUNCH_SESSION, 0)
                ChatRoutePresence.decideColdStartRestore(
                    launchMode = launchMode,
                    storedSessionId = CrashRecoveryStore.sessionId(this),
                    storedAtMs = CrashRecoveryStore.writtenAtMs(this),
                    nowMs = System.currentTimeMillis(),
                )
            } else {
                null
            }
            )
            // [audit-0919 F-285] The closing paren above is load-bearing.
            // Kotlin parses `a ?: if (c) { x } else { y }?.takeUnless { ... }`
            // as `a ?: if (c) { x } else { y?.takeUnless { ... } }` — the safe
            // call binds to the innermost `else` block only, so in the shape
            // this code used before, the force-home guard was dead on BOTH
            // paths it exists to protect:
            //   - saved-state path (`a` non-null): elvis short-circuits,
            //     takeUnless never runs, so a chat that just crashed the
            //     process is reopened anyway, bypassing all three breakers;
            //   - cold-start path: the fallback lives in the `if` branch while
            //     the guard sat in the `else` branch, so it never applied.
            // Verified with a JVM harness against the exact production shape
            // (exp_a: old shape returns "S1" where the parenthesised shape
            // returns null). Parentheses are the entire fix — no behaviour
            // change on paths where the guard was already reachable.
            ?.takeUnless {
                // [fix/coldstart-restore-vs-launch-mode] All three force-home
                // breakers, not just the crash-frequency one. The other two are
                // evaluated inside AppNavigation's launch-mode dispatcher, which
                // the synthesised restore deep link skips (hasDeepLink) — so on
                // precisely the path they exist to protect (re-entering the chat
                // that was hanging / killing the process) they never ran.
                // [feat/forcehome-observation] The probes feed ForceHomeTrace so
                // this suppression path logs a structured line (which breaker,
                // live counters) — the "cold start refused my restore link"
                // symptom is now mechanically attributable instead of guessed.
                com.rikkaminis.app.diagnostics.ForceHomeTrace.guardBlocked(
                    this,
                    hang = com.rikkaminis.app.diagnostics.HangDetector.shouldForceHomeOnLaunch(this),
                    crash = com.rikkaminis.app.crash.CrashFrequencyDetector.shouldForceHomeOnLaunch(this),
                    beacon = com.rikkaminis.app.diagnostics.LaunchCycleBeacon.shouldForceHomeOnLaunch(),
                )
            }

        settingsLauncher = registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { /* polled by OffloadPermissionManager.requestSettingsGate */ }

        // Bridge: in-app "open settings" dialog. Used for already-denied
        // runtime permissions AND for special-access capabilities like
        // Notification Access.
        //
        // [R2 F-11] Two changes from the original bare `lifecycleScope.launch`:
        // `repeatOnLifecycle(STARTED)` re-collects the pending slot on every
        // return to the foreground (so a prompt that arrives while we cannot
        // show it is not lost — the StateFlow keeps its value), and the dialog
        // is only built when the window can legally host it. `lifecycleScope`
        // alone is cancelled at ON_DESTROY, which is *after* the window token
        // can already be gone: `.show()` there throws
        // WindowManager.BadTokenException on the main thread and kills the
        // process mid-turn. See [DialogShowGate].
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                OffloadPermissionManager.pendingSettingsGate
                    .filterNotNull()
                    .collect { gate ->
                        if (!DialogShowGate.shouldShow(
                                isFinishing = isFinishing,
                                isDestroyed = isDestroyed,
                                startedOrBeyond = lifecycle.currentState
                                    .isAtLeast(Lifecycle.State.STARTED),
                            )
                        ) {
                            // Do NOT answer the slot: the prompt stays pending
                            // and this collector re-subscribes on the next
                            // STARTED window, which is the whole point of
                            // DEFER_KEEPS_PROMPT_PENDING.
                            AppLogger.info(
                                "OffloadGate",
                                "settings gate ${gate.id} deferred — activity not attachable " +
                                    "(finishing=$isFinishing destroyed=$isDestroyed " +
                                    "state=${lifecycle.currentState})",
                            )
                            return@collect
                        }
                        val dialog = AlertDialog.Builder(this@MainActivity)
                            .setTitle(gate.title)
                            .setMessage(gate.message)
                            .setCancelable(false)
                            .setPositiveButton(gate.positiveLabel) { d, _ ->
                                d.dismiss()
                                val intent = Intent(gate.settingsAction).apply {
                                    if (gate.requiresPackageUri) {
                                        data = Uri.fromParts("package", packageName, null)
                                    }
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                try {
                                    settingsLauncher.launch(intent)
                                } catch (_: Throwable) {
                                    // Some OEMs don't expose every settings panel.
                                    // Fall through — the polling loop will time out.
                                }
                                OffloadPermissionManager.respondToSettingsGate(
                                    OffloadPermissionManager.SettingsGateDecision.OPEN
                                )
                            }
                            .setNegativeButton(gate.negativeLabel) { d, _ ->
                                d.dismiss()
                                OffloadPermissionManager.respondToSettingsGate(
                                    OffloadPermissionManager.SettingsGateDecision.CANCEL
                                )
                            }
                            .create()
                        // Held so onDestroy can dismiss it: a dialog attached to
                        // a dying window leaks the window even when show()
                        // succeeded.
                        activePermissionDialog = dialog
                        try {
                            dialog.show()
                        } catch (t: Throwable) {
                            // Last line of defence for the token race between
                            // shouldShow() and show() (the Activity can finish
                            // on another thread's callback in between).
                            AppLogger.warning(
                                "OffloadGate",
                                "settings gate dialog could not attach " +
                                    "(${t.javaClass.simpleName}: ${t.message}) — deferring",
                            )
                            runCatching { dialog.dismiss() }
                            activePermissionDialog = null
                        }
                    }
            }
        }

        // [T-android-a11y-force-stop-recovery] Bridge: the accessibility-grant
        // repair prompt. Raised from the a11y tool path when the framework has
        // stripped our component out of ENABLED_ACCESSIBILITY_SERVICES (the
        // force-stop case). Two shapes depending on whether Shizuku can do the
        // privileged write for us.
        //
        // setCancelable(true) + setOnCancelListener, unlike the settings gate
        // above: an interrupted dialog must count as a cancel and must not
        // wedge the waiting agent turn. Every exit path — button, back press,
        // outside tap — resolves the continuation exactly once (respond()
        // no-ops if already resolved, e.g. after a timeout).
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AccessibilityRecoveryManager.pendingPrompt
                    .filterNotNull()
                    .collect { prompt ->
                        // [R2 F-11] Same gate as the settings dialog above —
                        // this is the sibling call site, and fixing only one of
                        // the two leaves the crash reachable through the other.
                        if (!DialogShowGate.shouldShow(
                                isFinishing = isFinishing,
                                isDestroyed = isDestroyed,
                                startedOrBeyond = lifecycle.currentState
                                    .isAtLeast(Lifecycle.State.STARTED),
                            )
                        ) {
                            AppLogger.info(
                                "A11yRepair",
                                "repair prompt deferred — activity not attachable " +
                                    "(finishing=$isFinishing destroyed=$isDestroyed " +
                                    "state=${lifecycle.currentState})",
                            )
                            return@collect
                        }
                        val b = AlertDialog.Builder(this@MainActivity)
                            .setTitle(getString(R.string.a11y_repair_dialog_title))
                            .setCancelable(true)
                            .setOnCancelListener {
                                AccessibilityRecoveryManager.respond(
                                    AccessibilityRecoveryManager.Decision.CANCEL
                                )
                            }
                            .setNegativeButton(R.string.a11y_repair_cancel) { d, _ ->
                                d.dismiss()
                                AccessibilityRecoveryManager.respond(
                                    AccessibilityRecoveryManager.Decision.CANCEL
                                )
                            }
                        if (prompt.shizukuAvailable) {
                            b.setMessage(getString(R.string.a11y_repair_dialog_message_shizuku))
                                .setPositiveButton(R.string.a11y_repair_action_repair) { d, _ ->
                                    d.dismiss()
                                    AccessibilityRecoveryManager.respond(
                                        AccessibilityRecoveryManager.Decision.REPAIR
                                    )
                                }
                        } else {
                            b.setMessage(getString(R.string.a11y_repair_dialog_message_manual))
                                .setPositiveButton(R.string.a11y_repair_action_open_settings) { d, _ ->
                                    d.dismiss()
                                    try {
                                        startActivity(
                                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                        )
                                    } catch (_: Throwable) {
                                        // Some OEMs hide this panel; the user can
                                        // still reach it from Settings manually.
                                    }
                                    AccessibilityRecoveryManager.respond(
                                        AccessibilityRecoveryManager.Decision.OPEN_SETTINGS
                                    )
                                }
                        }
                        val dialog = b.create()
                        activePermissionDialog = dialog
                        try {
                            dialog.show()
                        } catch (t: Throwable) {
                            AppLogger.warning(
                                "A11yRepair",
                                "repair prompt could not attach " +
                                    "(${t.javaClass.simpleName}: ${t.message}) — deferring",
                            )
                            runCatching { dialog.dismiss() }
                            activePermissionDialog = null
                        }
                    }
            }
        }

        // Apply saved language before composing UI
        applySavedLanguage()

        // T51: ShareReceiverActivity re-launches MainActivity with the
        // `shared_content=true` extra after persisting a PendingShare to
        // share_prefs. Process it now so ShareCoordinator's in-memory
        // buffer is populated before any ChatScreen composes.
        if (intent?.getBooleanExtra("shared_content", false) == true) {
            com.rikkaminis.app.share.ShareCoordinator.processPendingShare(this)
            // [W1118-T6 D11 F-05] ... and make sure a chat is (or gets) on
            // screen: this onCreate may be a RESTORE of the screen the user was
            // on (config change / Activity destroyed while stopped), in which
            // case the launch-mode dispatcher is skipped and a settings page
            // would come back with no ChatScreen to drain the buffer.
            pendingShareChatRoute.value = Routes.chat(
                com.rikkaminis.app.data.ComposerDraftStore.nextDraftId(this),
            )
        }

        // Wire FLAG_KEEP_SCREEN_ON to (Appearance → Keep Screen Awake) AND
        // SessionActivityTracker.activeSessions. Lock held iff toggle is on
        // AND at least one session is currently running a task. Mirrors iOS
        // KeepScreenAwakeController (AIChatViewModel.swift:320), which holds
        // UIApplication.isIdleTimerDisabled under the same conditions.
        // Re-evaluates on every prefs change (the existing prefs listener
        // below covers the toggle) and on every activeSessions transition.
        lifecycleScope.launch {
            SessionActivityTracker.activeSessions.collect { active ->
                applyKeepScreenAwakeFlag(active.isNotEmpty())
            }
        }

        // Register for debug screenshot capture (debug builds only)
        if (BuildConfig.DEBUG) {
            com.rikkaminis.app.debug.DebugRPCHandler.currentActivity = java.lang.ref.WeakReference(this)
        }

        val app = application as MinisApp

        // Parse deep link from launch intent. A real deep-link in the
        // launch intent always wins over a saved-state restore (the
        // user explicitly tapped a link). Otherwise, if we were killed
        // while inside a chat, synthesise an OpenSession deep-link so
        // the navigation stack lands on that chat instead of the
        // sessions list. T166.
        val explicitDeepLink = DeepLinkHandler.parse(intent?.data)
        val launchDeepLink = if (explicitDeepLink !is DeepLinkAction.Unknown) {
            explicitDeepLink
        } else {
            restoredChatSessionId
                ?.let { DeepLinkAction.OpenSession(it) }
                ?: DeepLinkAction.Unknown
        }
        // [fix/lang-switch-nav-jump] True when this onCreate is NOT a genuine
        // cold start: either an Activity recreation (configuration change —
        // e.g. language switch) or a process-death/LMK restore. Both arrive
        // with a non-null savedInstanceState and in BOTH cases the
        // NavController (rememberSaveable + NavControllerSaver) restores its
        // own back stack, so AppNavigation must NOT re-run the cold-start
        // launch-mode dispatch (which would jump the user back to a chat).
        //
        // NOTE: do NOT gate on isChangingConfigurations() — that flag is only
        // true on the OLD instance while it is being destroyed; in the new
        // instance's onCreate it is always false. Real-device logs confirmed
        // the previous `savedInstanceState != null && isChangingConfigurations`
        // gate never fired, letting the dispatcher run after a language
        // switch and yank the user into the draft chat.
        val hasSavedNavState = savedInstanceState != null

        setContent {
            val prefs = remember { getAppearancePrefs(this) }
            var themeMode by remember { mutableIntStateOf(prefs.getInt(KEY_THEME_MODE, 0)) }
            var appBaseLevel by remember { mutableIntStateOf(prefs.getInt(KEY_FONT_APP_BASE, 0)) }

            DisposableEffect(prefs) {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
                    when (key) {
                        KEY_THEME_MODE -> themeMode = sp.getInt(KEY_THEME_MODE, 0)
                        KEY_FONT_APP_BASE -> appBaseLevel = sp.getInt(KEY_FONT_APP_BASE, 0)
                        KEY_KEEP_SCREEN_AWAKE -> applyKeepScreenAwakeFlag(
                            SessionActivityTracker.activeSessions.value.isNotEmpty()
                        )
                    }
                }
                prefs.registerOnSharedPreferenceChangeListener(listener)
                onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
            }

            val darkTheme = when (themeMode) {
                1 -> false
                2 -> true
                else -> isSystemInDarkTheme()
            }
            val fontScale = fontScaleForLevel(appBaseLevel)

            SideEffect {
                val barStyle = if (darkTheme) {
                    SystemBarStyle.dark(Color.TRANSPARENT)
                } else {
                    // T205: SystemBarStyle.light(...) auto-applies a ~30% black
                    // scrim behind the status bar on Android 13+ for icon
                    // legibility, which leaks through as a grey strip even
                    // when the activity paints its own surface color
                    // edge-to-edge. SystemBarStyle.auto with both scrim args
                    // TRANSPARENT lets the system pick light/dark icons by
                    // luminance but suppresses the auto-scrim, so the screen's
                    // own background color paints all the way to the top/bottom
                    // edges. Per-screen `isAppearanceLightStatusBars` overrides
                    // (e.g. FilePreviewScreen DisposableEffect) still control
                    // icon contrast.
                    SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }

            // [T3-theme-switch-nav-jump] Hoist the NavHost controller OUT of the
            // MinisTheme content lambda. Switching theme_mode (Settings →
            // Appearance) changes `darkTheme`, so MinisTheme re-invokes its
            // content lambda with a different colorScheme argument. A
            // rememberNavController() declared INSIDE that lambda sits inside
            // the theme subtree: on a full subtree recomposition after theme
            // change its remember slot can be invalidated, rebuilding the
            // NavHost from startDestination (always a chat route) — which
            // manifested as "tapping Light/Dark yanks the user back into a
            // chat". Hoisted to the setContent root it survives every theme
            // recomposition, so the back stack is untouched.
            val navController = rememberNavController().also { this.navController = it }

            // [W1118-T6 D11 F-05] Deliver a buffered share to a chat.
            //
            // Why this cannot live in onNewIntent: the decision needs the nav
            // back stack (is a ChatScreen composed RIGHT NOW?), and the
            // navigation has to happen after the NavHost owns a graph. The
            // effect keys on the armed route, so a share that arrives while the
            // app is already composed re-runs it immediately, while a share
            // that arrived before the first composition finds it armed here.
            LaunchedEffect(pendingShareChatRoute.value) {
                val route = pendingShareChatRoute.value ?: return@LaunchedEffect
                pendingShareChatRoute.value = null
                val top = navController.currentBackStackEntry
                if (top == null) {
                    // The NavHost installs its graph during THIS composition pass,
                    // so an effect that runs after apply always sees an entry. If
                    // that ever changes, say so instead of navigating blind: the
                    // buffer then expires on its own (pre-fix behaviour).
                    AppLogger.warning("Share", "no nav back stack yet — share buffer left to expire")
                    return@LaunchedEffect
                }
                when (
                    com.rikkaminis.app.share.ShareHostPolicy.shareRouteAction(
                        topRoute = top.destination.route,
                        topIsChatKeptAliveOverlay =
                            ChatRoutePresence.isChatKeptAliveOverlay(top.destination.navigatorName),
                        belowRoute = navController.previousBackStackEntry?.destination?.route,
                        chatRoute = Routes.CHAT,
                    )
                ) {
                    // A live ChatScreen drains the buffer on the version bump
                    // that processPendingShare just made; navigating would yank
                    // the user out of the chat they are reading.
                    com.rikkaminis.app.share.ShareHostPolicy.ShareRouteAction.NONE -> {
                        AppLogger.info("Share", "buffered share will be drained by the chat on screen")
                    }
                    // The chat underneath DOES drain the buffer, but a dialog
                    // (`FILE_PREVIEW` — the screen the user shared FROM) still
                    // covers it, so the content lands somewhere the user cannot
                    // see. Popping the dialog is what makes the share feel
                    // delivered. This used to be treated as NONE, which is
                    // exactly the "it stays on the file page" report.
                    com.rikkaminis.app.share.ShareHostPolicy.ShareRouteAction.DISMISS_OVERLAY -> {
                        AppLogger.info(
                            "Share",
                            "buffered share landed in the chat under " +
                                "${top.destination.route} — closing the overlay",
                        )
                        navController.popBackStack()
                    }
                    com.rikkaminis.app.share.ShareHostPolicy.ShareRouteAction.NAVIGATE -> {
                        AppLogger.info(
                            "Share",
                            "buffered share with no chat on screen " +
                                "(route=${top.destination.route}) — opening one",
                        )
                        navController.navigate(route) { launchSingleTop = true }
                    }
                }
            }

            MinisTheme(darkTheme = darkTheme, fontScale = fontScale) {

                // T166: drive `SessionActivityTracker.setPresent` /
                // `setAbsent` from the nav back-stack so the foreground
                // service runs the entire time the user is inside a
                // chat, not only while a stream is in flight. Without
                // this hook the process drops from adj=200 to adj=700
                // the moment Home is pressed and a Pixel 4a will
                // reclaim within a couple of minutes (see
                // docs/parity/android-keep-alive-audit.md).
                DisposableEffect(navController) {
                    val job = lifecycleScope.launch {
                        navController.currentBackStackEntryFlow.collect { entry ->
                            // [R4-U F-09] A dialog destination is pushed ON TOP of
                            // the chat — `Routes.FILE_PREVIEW` is the `dialog(...)`
                            // entry in AppNavigation — and the chat screen keeps
                            // rendering underneath. Treating the top-of-stack
                            // emission as "the user left the chat" called
                            // setAbsent() and cleared currentChatSessionId, so
                            // opening an attachment dropped the keep-alive
                            // presence (and the next turn's tool state) while the
                            // user was still sitting in the chat. Resolve the
                            // chat from the entry BELOW the dialog instead.
                            val owner = if (ChatRoutePresence.isChatKeptAliveOverlay(
                                    entry.destination.navigatorName,
                                )
                            ) {
                                navController.previousBackStackEntry
                            } else {
                                entry
                            }
                            val isChatRoute = owner?.destination?.route == Routes.CHAT
                            // [da1032-D] The route arg can still be a draft key
                            // (`__new__<uuid>`) after the first send promoted the
                            // chat to a real row — the screen keeps its original
                            // nav arg for its whole lifetime. Everything below
                            // (keep-alive presence, the tracked currentChatSessionId,
                            // the crash-recovery file) then points at an orphan
                            // draft key: SessionActivityTracker holds a session that
                            // no row owns, and a crash restore lands the user back
                            // in a synthetic draft. Resolve once, here, through the
                            // same alias table the rest of the app uses.
                            val sid = owner?.arguments?.getString("sessionId")
                                ?.takeIf { isChatRoute }
                                ?.let { ChatViewModelStore.resolveSessionId(it) }
                            val previous = currentChatSessionId
                            if (sid != previous) {
                                if (previous != null) {
                                    SessionActivityTracker.setAbsent(previous)
                                }
                                if (sid != null) {
                                    SessionActivityTracker.setPresent(sid)
                                }
                                currentChatSessionId = sid
                                // [R4-U F-01] Crash-recovery record. Two rules
                                // live in [CrashRecoveryStore] / [ChatRoutePresence]
                                // instead of here: a composer draft key
                                // (`__new__<uuid>`) is never persisted — there is
                                // no row behind it, so a native-crash restore would
                                // open a synthetic draft instead of the chat the
                                // user was actually in — and id + timestamp land in
                                // ONE edit(), so the AUTO freshness window can never
                                // read a stale id paired with a fresh timestamp.
                                if (sid != null) {
                                    CrashRecoveryStore.record(this@MainActivity, sid)
                                }
                            }
                        }
                    }
                    onDispose { job.cancel() }
                }

                AppNavigation(
                    chatRepository = app.chatRepository,
                    providerRepository = app.providerRepository,
                    envVarRepository = app.envVarRepository,
                    skillRepository = app.skillRepository,
                    mcpRepository = app.mcpRepository,
                    memoryRepository = app.memoryRepository,
                    navController = navController,
                    initialDeepLink = launchDeepLink,
                    isActivityRecreation = hasSavedNavState,
                )

                // T-config: root-level minis-config confirm dialog.
                // Bound to ConfigConfirmationGate.pending — the gate
                // fires whenever a CLI write is awaiting user OK. The
                // dialog is rendered on top of any active screen, so
                // it works regardless of where the user is when the
                // agent triggers a change. Mirrors iOS MinisApp.swift
                // root-level `.sheet(item: gate.pending)`.
                com.rikkaminis.app.ui.settings.ConfigConfirmDialogHost()
            }
        }
    }

    /**
     * T166: persist the current chat sessionId so an LMK kill while in
     * chat restarts back to the same session (see `restoredChatSessionId`
     * in [onCreate]). Called by the OS in the same lifecycle phase that
     * Activity Recreation uses, so a configuration change also goes
     * through this path — which is exactly what we want; the state is
     * cheap and re-read is idempotent.
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        currentChatSessionId?.let {
            // [da1032-D] Second line of defence for the same draft-key family:
            // whatever writer put an id in [currentChatSessionId], the bundle
            // carries the canonical one. The nav listener above already resolves
            // before storing, so this is normally a no-op pass-through — it
            // matters for any other writer and for ids restored from an older
            // bundle through [restoredChatSessionId].
            outState.putString(KEY_CURRENT_CHAT_SESSION_ID, ChatViewModelStore.resolveSessionId(it))
        }
    }

    /**
     * T293 / issue #10: re-honour the "Launch Session" preference when the
     * app comes back to the foreground from the recents tray. Cold start
     * is already covered by [com.rikkaminis.app.ui.navigation.AppNavigation]
     * resolving [KEY_LAUNCH_SESSION] in its `LaunchedEffect(Unit)` —
     * skipped here via [hasResumedFromBackground] so we don't double-fire
     * on the first start.
     *
     * Scoped to mode 2 (New Chat). Modes 0 (Auto) / 1 (Last Session) /
     * 3 (Home) are intentionally NOT re-evaluated on resume — bouncing
     * the user out of whatever screen they were on every time they
     * returned from the recents tray would be jarring. "New Chat" is the
     * only mode whose semantics genuinely demand a fresh chat on every
     * activation (cold or warm) — that's exactly the user expectation
     * the issue is reporting on.
     *
     * [r5-d2 D-F-06] "Activation" means the app coming back from the
     * background, NOT every ON_START: the return leg of an in-app sub-flow
     * (camera / picker / SAF / a settings page we opened) and a wake-up
     * intent that already navigated somewhere are both excluded below, so the
     * back-stack wipe only ever happens on a real recents→app transition.
     * See [selfLaunchedExternalUi] / [incomingWakeIntent].
     */
    override fun onStart() {
        super.onStart()
        if (!hasResumedFromBackground) {
            hasResumedFromBackground = true
            // Cold start: the decision belongs to AppNavigation's dispatcher.
            // Drop any stale one-shot flags so they cannot eat the first real
            // background → foreground transition.
            selfLaunchedExternalUi = false
            incomingWakeIntent = false
            return
        }
        val mode = getAppearancePrefs(this).getInt(KEY_LAUNCH_SESSION, 0)
        // [r5-d2 D-F-06] Not every ON_START after the first one is "the app
        // came back from the background":
        //
        //  1. the return leg of an in-app sub-flow — camera / file picker / SAF
        //     / a settings page we launched (`selfLaunchedExternalUi`). The
        //     reroute below cleared the whole back stack, so the user came back
        //     from the camera and found a blank new chat: the chat they were
        //     in was gone and the draft they were typing into was orphaned;
        //  2. a wake-up intent that already navigated to its own destination —
        //     `minis://session/<id>` from a completion notification or a share
        //     (`incomingWakeIntent`, set in [onNewIntent]). The reroute landed
        //     on top of that navigation and replaced it with a draft.
        //
        // A pending route from an earlier ON_START is dropped too: onResume
        // would otherwise execute it on top of the decision made here.
        if (selfLaunchedExternalUi || incomingWakeIntent) {
            val reason = if (selfLaunchedExternalUi) "in-app sub-flow return" else "wake-up intent"
            selfLaunchedExternalUi = false
            incomingWakeIntent = false
            pendingLaunchSessionRoute = null
            AppLogger.info(
                "LaunchSession",
                "onStart: launch-session reroute suppressed ($reason, mode=$mode)",
            )
            return
        }
        if (mode != 2) return
        val nav = navController ?: return
        // [da1029-A] Route through the single source (ComposerDraftStore)
        // instead of a bare "__new__<uuid>": a fresh id here would orphan the
        // existing draft slot, and ComposerDraftStore.saveText drops writes
        // aimed at a different draft id — the user's typed text would vanish.
        val newRoute = Routes.chat(com.rikkaminis.app.data.ComposerDraftStore.nextDraftId(this))
        AppLogger.info("LaunchSession", "resume → mode=NewChat, deferring navigate to onResume (lifecycle=$lifecycle.currentState)")
        pendingLaunchSessionRoute = newRoute
    }

    override fun onResume() {
        super.onResume()
        // [launch-resume navigation fix] See [pendingLaunchSessionRoute]: the
        // navigate deferred from onStart lands here, where the Activity and
        // the NavBackStackEntry are at RESUMED so the navigation actually
        // composes the destination. Exactly-once — the pending route is
        // consumed whether or not the navigate succeeds.
        val pendingRoute = pendingLaunchSessionRoute ?: return
        pendingLaunchSessionRoute = null
        val nav = navController ?: return
        AppLogger.info("LaunchSession", "onResume executing deferred navigate to $pendingRoute")
        nav.safeNavigate(pendingRoute) {
            popUpTo(nav.graph.startDestinationId) { inclusive = true }
        }
    }

    /**
     * T166: when the Activity is genuinely torn down (not just paused),
     * release any presence we held. Pause / Home / lock-screen do NOT
     * trigger this — those are exactly the cases the FG service exists
     * to bias OOM through.
     */
    override fun onDestroy() {
        // [audit-0919 F-286] Do NOT release presence on a configuration change.
        // Activity recreation (rotate / language switch / font-scale change)
        // runs onDestroy → onCreate back-to-back, and this release used to
        // happen in the gap: setAbsent(sid) drops _presentSessions to empty,
        // shouldRunService() goes false, and stopService() schedules a
        // 500 ms-debounced teardown (SessionActivityTracker.IDLE_STOP_DELAY_MS).
        // If the new instance's nav collector hasn't re-registered presence
        // within that window the FG service stops and restarts — which is
        // exactly the Android 16 startForeground race the tracker's own
        // comments warn about, on a path the user triggers by rotating the
        // phone. MinisApp's foreground counter explicitly handles this case
        // ("balances out around configuration changes"); presence must too.
        //
        // isChangingConfigurations is true on the instance being destroyed,
        // which is the one running this code — unlike the onCreate note in
        // this file (where the NEW instance always reads false).
        if (!isChangingConfigurations) {
            currentChatSessionId?.let { SessionActivityTracker.setAbsent(it) }
            currentChatSessionId = null
        }
        // [R2 F-11] Drop any permission dialog still attached to this window.
        // Without this the dialog outlives the Activity's window (WindowLeaked)
        // and the next `show()` on the recreated instance can be handed a dead
        // token. Dismissing here does NOT answer the pending slot: the prompt
        // stays pending in its StateFlow and the new instance re-collects it.
        activePermissionDialog?.let { d ->
            runCatching { if (d.isShowing) d.dismiss() }
        }
        activePermissionDialog = null
        super.onDestroy()
    }

    /**
     * [r5-d2 D-C-09①] Undo the empty document `ACTION_CREATE_DOCUMENT` leaves
     * behind when the copy into it fails.
     *
     * The picker creates the target document the moment the user confirms a
     * name, long before a single byte is written. A failed
     * `openOutputStream` / ENOSPC / a provider that revokes the permission
     * mid-copy therefore left a 0-byte `.zip` with the real archive's name in
     * the user's folder — indistinguishable from a successful save when they
     * browse to it later, and the reason a "save failed" report came back as
     * "there is no error, just an empty file". `DocumentsContract` is the
     * documented deletes for a `content://` document; `resolver.delete` covers
     * providers that only implement `delete()` (plain file / downloads
     * providers). Both are best-effort: a provider that refuses the delete is
     * not worth failing the flow over (nothing else can be done from here).
     */
    private fun rollbackCreatedDocument(targetUri: Uri) {
        val deleted = runCatching {
            android.provider.DocumentsContract.deleteDocument(contentResolver, targetUri)
        }.getOrElse { false }
        if (!deleted) {
            runCatching { contentResolver.delete(targetUri, null, null) }
                .onFailure { android.util.Log.w("MainActivity", "crash zip rollback failed: ${it.message}") }
        }
    }

    /**
     * Apply (or release) the activity window's `FLAG_KEEP_SCREEN_ON` based on
     * the user's "Keep Screen Awake" toggle and whether any session has an
     * active task right now. Idempotent — flipping with the same desired
     * state is a no-op at the WindowManager level.
     */
    private fun applyKeepScreenAwakeFlag(hasActiveSession: Boolean) {
        val want = keepScreenAwakeEnabled(this) && hasActiveSession
        if (want) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            AppLogger.info("KeepScreenAwake", "screen-on lock acquired (active sessions present)")
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            AppLogger.info(
                "KeepScreenAwake",
                "screen-on lock released (toggle=${keepScreenAwakeEnabled(this)}, active=$hasActiveSession)",
            )
        }
    }

    private fun applySavedLanguage() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val code = getSharedPreferences(PREF_APPEARANCE, MODE_PRIVATE).getString(KEY_LANGUAGE, "") ?: ""
        val localeManager = getSystemService(LocaleManager::class.java) ?: return
        val desired = if (code.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(code)
        if (localeManager.applicationLocales.toLanguageTags() != desired.toLanguageTags()) {
            localeManager.applicationLocales = desired
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // T51: warm-start share — ShareReceiverActivity re-launches with
        // FLAG_ACTIVITY_CLEAR_TOP, which delivers the new intent here when
        // MainActivity is already alive. Process the buffered share before
        // touching the deep-link path so the share coordinator sees it.
        val sharedContent = intent.getBooleanExtra("shared_content", false)
        if (sharedContent) {
            com.rikkaminis.app.share.ShareCoordinator.processPendingShare(this)
            // [W1118-T6 D11 F-05] A warm start lands on whatever route the user
            // left behind. Only ChatScreen drains ShareCoordinator's buffer, and
            // the share re-launch intent carries no data URI, so a share that
            // arrived while the user stood on settings used to expire unread
            // after 30 s. Arm the route; the effect in setContent decides
            // whether a navigation is actually needed (a chat may already be on
            // screen).
            pendingShareChatRoute.value = Routes.chat(
                com.rikkaminis.app.data.ComposerDraftStore.nextDraftId(this),
            )
        }
        // [r5-d2 D-F-06] A warm-start intent that carries its own destination
        // owns the back stack: the branch below navigates to it, and the
        // ON_START that follows a wake-up would otherwise queue a New-Chat
        // reroute on top and replace it with a blank draft (report D-F-06).
        // The flag is armed only while this activity is NOT resumed — a
        // foreground `onNewIntent` (already-resumed activity) has no following
        // ON_START, so arming it there would just sit until the next genuine
        // background return and swallow that reroute instead.
        val action = DeepLinkHandler.parse(intent.data)
        if ((sharedContent || action !is DeepLinkAction.Unknown) &&
            !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
        ) {
            incomingWakeIntent = true
            pendingLaunchSessionRoute = null
        }
        handleDeepLink(intent.data)
    }

    /**
     * [r5-d2 D-F-06] Every `ActivityResultLauncher` launch funnels through
     * here: `ActivityResultRegistry` submits its `StartActivityForResult`
     * contract via `ActivityCompat.startActivityForResult`, and both
     * `startActivity(…)` overloads end in this three-argument method. One
     * override therefore covers the camera, the photo picker, SAF document
     * pickers, and any settings page we open — the whole set of "we left on
     * purpose" transitions the New-Chat reroute must ignore.
     *
     * Set AFTER `super` on purpose: a launch that throws
     * (`ActivityNotFoundException` on a device without a picker) never left
     * the app, so it must not arm the suppressor.
     */
    @Deprecated("Deprecated in Java")
    override fun startActivityForResult(intent: Intent, requestCode: Int, options: Bundle?) {
        super.startActivityForResult(intent, requestCode, options)
        selfLaunchedExternalUi = true
    }

    private fun handleDeepLink(uri: Uri?) {
        val action = DeepLinkHandler.parse(uri)
        val nav = navController ?: return
        when (action) {
            is DeepLinkAction.OpenTerminal -> {
                // [da1032-D] Terminal sessions are bound to the chat session id
                // (minis-sessions/<sid>/ bind mounts + MINIS_CHAT_SESSION_ID),
                // so a hot deep link must carry the *resolved* id of the chat
                // currently on screen — not the raw field, which can still be a
                // draft key, and not nothing, which binds the terminal to the
                // global workspace while the user is inside a chat. Same alias
                // hop as AppNavigation's onOpenTerminal.
                val terminalSessionId = currentChatSessionId
                    ?.let { ChatViewModelStore.resolveSessionId(it) }
                nav.navigate(Routes.terminal(action.initCommand, sessionId = terminalSessionId))
            }
            is DeepLinkAction.OpenSession -> {
                // T-double-chat-fix (secondary): mirror AppNavigation's
                // OpenSession options so a runtime deep-link (notification /
                // shortcut / onNewIntent) can't stack a duplicate chat on
                // top of the same chat that's already showing.
                nav.navigate(Routes.chat(action.sessionId)) {
                    popUpTo(nav.graph.startDestinationId) {
                        inclusive = true
                        saveState = true
                    }
                    launchSingleTop = true
                    restoreState = true
                }
            }
            is DeepLinkAction.CreateEnvironmentVariable -> {
                DeepLinkCoordinator.setPendingEnvVarCreate(action.key, action.value, action.note)
                nav.navigate(Routes.ENV_VARS)
            }
            // T183: any settings screen reachable by route string.
            // [da1020-F] The route builders now percent-encode their ids (the
            // root-cause fix), so a malformed route should be impossible — this
            // runCatching is the "never crash on a deep link" backstop for
            // future routes that forget to encode. On failure fall back to
            // Settings home (always a valid destination), never crash.
            is DeepLinkAction.OpenSettingsScreen -> {
                runCatching { nav.navigate(action.route) }
                    .onFailure {
                        AppLogger.warning("DeepLink", "OpenSettingsScreen: navigate failed; falling back to Settings home")
                        runCatching { nav.navigate(Routes.SETTINGS) }
                    }
            }
            is DeepLinkAction.OpenPermissionSettings -> {
                nav.navigate(Routes.PERMISSIONS)
            }
            is DeepLinkAction.OpenHtmlPreview -> {
                DeepLinkCoordinator.setPendingHtmlPreview(
                    action.sessionId,
                    action.resourcePath,
                    action.title,
                )
                // [audit-0917] Mirror the OpenSession branch above. Without the
                // popUpTo/launchSingleTop options this pushed a SECOND copy of
                // the same chat route onto the stack, so Back walked through
                // duplicate entries before leaving the chat.
                nav.navigate(Routes.chat(action.sessionId)) {
                    popUpTo(nav.graph.startDestinationId) {
                        inclusive = true
                        saveState = true
                    }
                    launchSingleTop = true
                    restoreState = true
                }
            }
            // App-icon quick actions (mirrors iOS QuickActionRouter). All
            // both open a fresh draft chat; camera additionally seeds
            // DeepLinkCoordinator.pendingChatAction so ChatScreen auto-fires
            // the camera on first compose. (Voice shortcut removed with the
            // mic button.)
            is DeepLinkAction.NewChat,
            is DeepLinkAction.NewCameraChat -> {
                when (action) {
                    is DeepLinkAction.NewCameraChat -> DeepLinkCoordinator
                        .setPendingChatAction(DeepLinkCoordinator.ChatAction.OPEN_CAMERA)
                    else -> {}
                }
                // [da1029-A] Same single-source rule as onStart(): reuse the
                // live draft id so the composer's existing text survives the
                // quick-action hop (bare uuid → orphaned slot → dropped text).
                val newRoute = Routes.chat(com.rikkaminis.app.data.ComposerDraftStore.nextDraftId(this))
                nav.navigate(newRoute) {
                    popUpTo(nav.graph.startDestinationId) { inclusive = true }
                    launchSingleTop = true
                }
            }
            is DeepLinkAction.OpenAlarmList -> {
                // T297: minis://views/alarm now opens the system Clock app
                // directly via AlarmClock.ACTION_SHOW_ALARMS — the in-app
                // AlarmListScreen was a one-button passthrough that did the
                // exact same thing. The android-alarm tool envelope still
                // emits this view_url so existing chat cards keep working.
                val showAlarms = Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    startActivity(showAlarms)
                } catch (_: android.content.ActivityNotFoundException) {
                    AppLogger.warning("DeepLink", "OpenAlarmList: no Clock app handles SHOW_ALARMS")
                }
            }
            else -> {}
        }
    }
}

/**
 * [R2 F-11] Pure core of "may this Activity window accept a dialog right now?".
 *
 * The crash: `onCreate` collected two background-tool prompt flows
 * (`OffloadPermissionManager.pendingSettingsGate`,
 * `AccessibilityRecoveryManager.pendingPrompt`) inside a bare
 * `lifecycleScope.launch` and called `AlertDialog.show()` unconditionally.
 * `lifecycleScope` is only cancelled at ON_DESTROY, so an event that lands while
 * the Activity is finishing / already destroyed — or in the window between the
 * window token dying and the scope being cancelled — reaches `show()` on an
 * invalid token and the platform throws `WindowManager.BadTokenException` on
 * the main thread: process death, and (the tool turn was mid-flight) a stalled
 * agent loop on the next launch.
 *
 * "Cannot show right now" must mean *do not consume*: the pending slot keeps
 * its value and `repeatOnLifecycle(STARTED)` re-collects it when the user
 * returns, so a deferred prompt is handed back rather than silently dropped.
 *
 * Three independent facts have to hold before a dialog is legal, and each is a
 * plain boolean at the call site, so the decision is a pure function. It lives
 * in this file (same house pattern as `StreamErrorFlags` in
 * `SessionActivityTracker.kt`) because only this Activity uses it and a JVM
 * test cannot instantiate an Activity.
 */
internal object DialogShowGate {

    /**
     * @param isFinishing `Activity.isFinishing` at call time.
     * @param isDestroyed `Activity.isDestroyed` at call time (API 17+).
     * @param startedOrBeyond `lifecycle.currentState.isAtLeast(STARTED)` —
     *   passed in as a plain boolean so this object carries no Android type
     *   and its truth table is exercisable from a plain JVM.
     */
    fun shouldShow(
        isFinishing: Boolean,
        isDestroyed: Boolean,
        startedOrBeyond: Boolean,
    ): Boolean = !isFinishing && !isDestroyed && startedOrBeyond
}
