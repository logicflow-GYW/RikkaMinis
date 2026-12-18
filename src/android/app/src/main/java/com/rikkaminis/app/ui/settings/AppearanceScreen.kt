package com.rikkaminis.app.ui.settings

import com.rikkaminis.app.R
import com.rikkaminis.app.data.ChatTuningPrefs
import com.rikkaminis.app.ui.components.MinisTextButton

import android.content.Context
import android.content.SharedPreferences
import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardReturn
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Construction
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.FormatSize
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Numbers
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.ScreenLockPortrait
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import kotlin.math.roundToInt
import com.rikkaminis.app.ui.theme.ChatColors

// -- Preference Keys --
const val PREF_APPEARANCE = "appearance_prefs"
const val KEY_THEME_MODE = "theme_mode"            // 0=System, 1=Light, 2=Dark
const val KEY_LAUNCH_SESSION = "launch_session"    // 0=Auto, 1=LastSession, 2=NewChat, 3=Safe
// iOS-aligned key names — match `@AppStorage("returnKeyBehavior")` and
// `@AppStorage("keepScreenAwakeDuringTasks")` in ContentView.swift so
// future cross-platform sync (if it ever lands) reads the same values.
const val KEY_RETURN_KEY_BEHAVIOR = "returnKeyBehavior"  // Int 0=Newline (default), 1=Send
const val KEY_KEEP_SCREEN_AWAKE = "keepScreenAwakeDuringTasks"  // Boolean, default false
const val KEY_TOOL_PREVIEW = "tool_preview"        // Boolean, default false
// Whole floating tool-status bar visibility. When false the entire
// FloatingToolStatusBar (status text, spinner, thumbnail) is hidden and its
// height reserve is skipped. Independent of KEY_TOOL_PREVIEW (which only
// controls the thumbnail window ON the bar). Default ON keeps existing
// behavior. Key name mirrors iOS `appearance.show_tool_status_bar` for future
// cross-platform sync.
const val KEY_TOOL_STATUS_BAR = "appearance.show_tool_status_bar"  // Boolean, default true
// T-chat-title-pill: shows a sticky session-title pill above the chat list
// while the user scrolls back through history. Cross-platform key name
// (matches iOS @AppStorage("appearance.show_chat_title")) so future config
// sync reads the same value.
const val KEY_SHOW_CHAT_TITLE = "appearance.show_chat_title"  // Boolean, default true
// [T-thinking-auto-expand-toggle] When true a NEW streaming thinking block
// auto-expands while the model reasons; when false (default) it stays
// collapsed until tapped. Default is collapsed — the historical auto-expand
// behavior was flipped to collapsed-by-default (commit c2666e72). Key name
// mirrors iOS `@AppStorage("chat.autoExpandThinking")` so future config sync
// reads the same value. Read at block-mount time in ThinkingBlock.
const val KEY_AUTO_EXPAND_THINKING = "chat.autoExpandThinking"  // Boolean, default false (thinking starts collapsed)
// [T-thinking-header-toggles] Which extras a thinking block header shows on
// its right edge. Independent booleans, both read at block-mount time in
// ThinkingBlock. Length (a char count, e.g. `9K`) defaults ON — it is the
// detail users asked to keep; the phase duration defaults OFF — it is only
// available in-session (never persisted), so it is opt-in. Key names follow
// the iOS `@AppStorage` dot-notation used by autoExpandThinking above.
const val KEY_THINKING_SHOW_CHAR_COUNT = "chat.thinkingShowCharCount"  // Boolean, default true
const val KEY_THINKING_SHOW_DURATION = "chat.thinkingShowDuration"     // Boolean, default false
const val KEY_FONT_CHAT_INPUT = "font_chat_input"  // Int scale level -2..3
const val KEY_FONT_MESSAGE = "font_message"        // Int scale level -2..3
const val KEY_FONT_APP_BASE = "font_app_base"      // Int scale level -2..3
const val KEY_LANGUAGE = "app_language"             // "" = system, "en", "zh", "ja", "ko", "fr", "de", "ru"

/** True when Enter (without Shift) should send the message. iOS calls this
 *  `returnKeyBehavior == 1`. Default 0 = Enter inserts a newline (matches
 *  iOS shipping default + most desktop chat clients). */
fun returnKeySendsMessage(context: Context): Boolean =
    getAppearancePrefs(context).getInt(KEY_RETURN_KEY_BEHAVIOR, 0) == 1

fun keepScreenAwakeEnabled(context: Context): Boolean =
    getAppearancePrefs(context).getBoolean(KEY_KEEP_SCREEN_AWAKE, false)

/** Default ON — pill shows up on scroll for everyone unless explicitly disabled. */
fun showChatTitleEnabled(context: Context): Boolean =
    getAppearancePrefs(context).getBoolean(KEY_SHOW_CHAT_TITLE, true)

const val KEY_TOOL_PROCESS_DISPLAY = "chat.toolProcessDisplay"
const val KEY_TOOL_FOLD_ENABLED = "chat.toolFoldEnabled" // legacy read-only migration key
const val DEFAULT_TOOL_PROCESS_DISPLAY = "folded"

    /** Resolve the three-state process presentation, including the legacy boolean. */
fun readProcessDisplay(prefs: SharedPreferences): com.rikkaminis.app.ui.chat.ProcessDisplay =
    com.rikkaminis.app.ui.chat.resolveProcessDisplay(
        stored = prefs.getString(KEY_TOOL_PROCESS_DISPLAY, null),
        legacyPresent = prefs.contains(KEY_TOOL_FOLD_ENABLED),
        legacyValue = prefs.getBoolean(KEY_TOOL_FOLD_ENABLED, false),
    )


/** [T-thinking-auto-expand-toggle] Default OFF = collapsed by default: a new
 *  streaming thinking block starts collapsed. ON = it opens expanded while the
 *  model reasons, then collapses when it ends. The user taps to expand either way. */
fun autoExpandThinkingEnabled(context: Context): Boolean =
    getAppearancePrefs(context).getBoolean(KEY_AUTO_EXPAND_THINKING, false)

/** [T-thinking-header-toggles] Default ON — a thinking block header shows its
 *  content length (e.g. `9K`) next to the label unless the user turns it off. */
fun thinkingCharCountVisibleEnabled(context: Context): Boolean =
    getAppearancePrefs(context).getBoolean(KEY_THINKING_SHOW_CHAR_COUNT, true)

/** [T-thinking-header-toggles] Default OFF — the phase duration is opt-in: it
 *  exists only in-session (AssistantBlock is not persisted), so a reloaded
 *  conversation can never show it. */
fun thinkingDurationVisibleEnabled(context: Context): Boolean =
    getAppearancePrefs(context).getBoolean(KEY_THINKING_SHOW_DURATION, false)

/** Font scale levels matching iOS: XS(-2) Small(-1) Default(0) Medium(1) Large(2) XL(3) */
private val fontScaleLabels = listOf("XS", "Small", "Default", "Medium", "Large", "XL")
private val fontScaleValues = listOf(-2, -1, 0, 1, 2, 3)
private val fontScaleMultipliers = listOf(0.88f, 0.94f, 1.0f, 1.06f, 1.12f, 1.21f)

private data class LanguageOption(val code: String, val flag: String, val label: String)
// "System" label is resolved at call-site via stringResource so it follows
// the user's chosen UI language. The remaining entries are language self-names
// and stay as literals \u2014 Chinese is always "\u7B80\u4F53\u4E2D\u6587", regardless of UI locale.
private val languageOptions = listOf(
    LanguageOption("", "\uD83C\uDF10", ""),
    LanguageOption("en", "\uD83C\uDDFA\uD83C\uDDF8", "English"),
    LanguageOption("zh", "\uD83C\uDDE8\uD83C\uDDF3", "简体中文"),
    LanguageOption("ja", "\uD83C\uDDEF\uD83C\uDDF5", "日本語"),
    LanguageOption("ko", "\uD83C\uDDF0\uD83C\uDDF7", "한국어"),
    LanguageOption("fr", "\uD83C\uDDEB\uD83C\uDDF7", "Français"),
    LanguageOption("de", "\uD83C\uDDE9\uD83C\uDDEA", "Deutsch"),
    // ru: flag \uD83C\uDDF7\uD83C\uDDFA (RU), self-name \u0420\u0443\u0441\u0441\u043A\u0438\u0439 (Russkiy)
    LanguageOption("ru", "\uD83C\uDDF7\uD83C\uDDFA", "\u0420\u0443\u0441\u0441\u043A\u0438\u0439"),
)

fun getAppearancePrefs(context: Context): SharedPreferences =
    context.getSharedPreferences(PREF_APPEARANCE, Context.MODE_PRIVATE)

fun getThemeMode(context: Context): Int =
    getAppearancePrefs(context).getInt(KEY_THEME_MODE, 0)

fun getFontScale(context: Context, key: String): Float =
    fontScaleForLevel(getAppearancePrefs(context).getInt(key, 0))

fun fontScaleForLevel(level: Int): Float {
    val idx = fontScaleValues.indexOf(level)
    return if (idx < 0) 1.0f else fontScaleMultipliers[idx]
}

/**
 * [da1034-B1 / B-02] The single place that turns a language code into "the app
 * is now in this language": persist it, then push it into the running process.
 *
 * Both halves are load-bearing and they must not drift apart. The pref alone
 * only moves the switch in Settings → Appearance; on API 33+ the live app
 * locale is `LocaleManager.applicationLocales` (see
 * [com.rikkaminis.app.MainActivity.applySavedLanguage], which re-asserts the
 * stored value on every onCreate) and on API < 33 it is read from this same
 * pref by [com.rikkaminis.app.i18n.LocaleWrap.wrap] from `attachBaseContext`.
 *
 * Why it is a named function: the two halves used to live inline in the
 * in-screen language chooser, so a write to [KEY_LANGUAGE] from *outside* that
 * chooser — backup restore, `minis-config set appearance.language`, a WebDAV
 * restore — moved the row's checkmark and left the process in the previous
 * language until the user tapped a language row again. Every writer now calls
 * this one function, so "the stored language changed" and "the app is in that
 * language" cannot disagree.
 */
internal fun applyLanguageChange(context: Context, prefs: SharedPreferences, code: String) {
    // Order matters and is asserted by AppearanceLocaleSyncTest: persist first,
    // then apply. On API < 33 the recreate() below re-reads the pref from
    // attachBaseContext, so applying before writing would re-create the Activity
    // in the OLD language.
    prefs.edit().putString(KEY_LANGUAGE, code).apply()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val lm = context.getSystemService(LocaleManager::class.java)
        val desired = if (code.isEmpty()) {
            LocaleList.getEmptyLocaleList()
        } else {
            LocaleList.forLanguageTags(code)
        }
        // Pushing the locale we already have is not free — a real change makes
        // the framework re-create every Activity's resources — and the listener
        // path calls this for every external write of the same key, so compare
        // first. (Same shape as MainActivity.applySavedLanguage.)
        if (lm != null && lm.applicationLocales.toLanguageTags() != desired.toLanguageTags()) {
            lm.applicationLocales = desired
        }
    } else {
        // T-n01-andmenu-l10n: pre-Tiramisu has no
        // LocaleManager. The new language is read
        // from SharedPreferences by
        // [LocaleWrap.wrap] on the next
        // attachBaseContext call, so recreate the
        // Activity so its base Configuration picks
        // up the change immediately.
        (context as? android.app.Activity)?.recreate()
    }
}

@Composable
fun AppearanceScreen(
    onBack: () -> Unit,
    onChatMenuClick: () -> Unit = {},
    onThemeChanged: (Int) -> Unit = {},
) {
    val context = LocalContext.current
    val prefs = remember { getAppearancePrefs(context) }

    var themeMode by remember { mutableIntStateOf(prefs.getInt(KEY_THEME_MODE, 0)) }
    var launchSession by remember { mutableIntStateOf(prefs.getInt(KEY_LAUNCH_SESSION, 0)) }
    var returnKeyBehavior by remember { mutableIntStateOf(prefs.getInt(KEY_RETURN_KEY_BEHAVIOR, 0)) }
    var keepScreenAwake by remember { mutableStateOf(prefs.getBoolean(KEY_KEEP_SCREEN_AWAKE, false)) }
    var toolPreview by remember { mutableStateOf(prefs.getBoolean(KEY_TOOL_PREVIEW, false)) }
    var toolStatusBar by remember { mutableStateOf(prefs.getBoolean(KEY_TOOL_STATUS_BAR, true)) }
    var autoExpandThinking by remember { mutableStateOf(prefs.getBoolean(KEY_AUTO_EXPAND_THINKING, false)) }
    var thinkingShowCharCount by remember { mutableStateOf(prefs.getBoolean(KEY_THINKING_SHOW_CHAR_COUNT, true)) }
    var thinkingShowDuration by remember { mutableStateOf(prefs.getBoolean(KEY_THINKING_SHOW_DURATION, false)) }
    var processDisplay by remember { mutableStateOf(readProcessDisplay(prefs)) }
    var showChatTitle by remember { mutableStateOf(prefs.getBoolean(KEY_SHOW_CHAT_TITLE, true)) }
    var chatInputLevel by remember { mutableIntStateOf(prefs.getInt(KEY_FONT_CHAT_INPUT, 0)) }
    var messageLevel by remember { mutableIntStateOf(prefs.getInt(KEY_FONT_MESSAGE, 0)) }
    var appBaseLevel by remember { mutableIntStateOf(prefs.getInt(KEY_FONT_APP_BASE, 0)) }
    var selectedLanguage by remember { mutableStateOf(prefs.getString(KEY_LANGUAGE, "") ?: "") }
    // [composer-glass-1115] The frosted-glass switch. Its value lives in
    // ChatTuningPrefs (the Chat Tuning page edits the two numbers), so it has
    // its own file + listener — `prefs` above is appearance_prefs and would
    // never see this key.
    var composerGlassEnabled by remember { mutableStateOf(ChatTuningPrefs.composerGlassEnabled(context)) }

    val fontsModified = chatInputLevel != 0 || messageLevel != 0 || appBaseLevel != 0

    // [T-backup-import-refresh] OnSharedPreferenceChangeListener drives the
    // Compose state back from SharedPreferences after a write outside this
    // composable (minis-config `set`, backup-restore). Without this, the
    // remember{} snapshot is stale forever and the UI shows the old value
    // even though the underlying prefs have changed.
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                KEY_THEME_MODE -> themeMode = prefs.getInt(key, 0)
                KEY_LAUNCH_SESSION -> launchSession = prefs.getInt(key, 0)
                KEY_RETURN_KEY_BEHAVIOR -> returnKeyBehavior = prefs.getInt(key, 0)
                KEY_KEEP_SCREEN_AWAKE -> keepScreenAwake = prefs.getBoolean(key, false)
                KEY_TOOL_PREVIEW -> toolPreview = prefs.getBoolean(key, false)
                KEY_TOOL_STATUS_BAR -> toolStatusBar = prefs.getBoolean(key, true)
                KEY_AUTO_EXPAND_THINKING -> autoExpandThinking = prefs.getBoolean(key, false)
                KEY_THINKING_SHOW_CHAR_COUNT -> thinkingShowCharCount = prefs.getBoolean(key, true)
                KEY_THINKING_SHOW_DURATION -> thinkingShowDuration = prefs.getBoolean(key, false)
                KEY_TOOL_PROCESS_DISPLAY, KEY_TOOL_FOLD_ENABLED -> processDisplay = readProcessDisplay(prefs)
                KEY_SHOW_CHAT_TITLE -> showChatTitle = prefs.getBoolean(key, true)
                KEY_FONT_CHAT_INPUT -> chatInputLevel = prefs.getInt(key, 0)
                KEY_FONT_MESSAGE -> messageLevel = prefs.getInt(key, 0)
                KEY_FONT_APP_BASE -> appBaseLevel = prefs.getInt(key, 0)
                KEY_LANGUAGE -> {
                    val code = prefs.getString(key, "") ?: ""
                    // [da1034-B1 / B-02] An external write (backup restore,
                    // `minis-config set appearance.language`, WebDAV restore)
                    // used to stop here: the row's checkmark moved and the
                    // process kept the old language until the user re-picked a
                    // row by hand. Apply it through the same single-source
                    // function the chooser uses.
                    // The guard is what keeps the chooser's own write from
                    // applying twice (onSelect already applied it, and on API <
                    // 33 a second pass would recreate the Activity again); a
                    // genuine external write always differs from the state we
                    // are showing, so it is never skipped.
                    if (code != selectedLanguage) {
                        selectedLanguage = code
                        applyLanguageChange(context, prefs, code)
                    }
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // External writes (`minis-config set chat.composerGlassEnabled`, a restored
    // backup) must move this switch too — same contract as the block above.
    DisposableEffect(context) {
        val glassPrefs = ChatTuningPrefs.prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == ChatTuningPrefs.KEY_COMPOSER_GLASS_ENABLED) {
                composerGlassEnabled = ChatTuningPrefs.composerGlassEnabled(context)
            }
        }
        glassPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { glassPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val tilePurple = Color(0xFF5856D6)
    val tileBlue = ChatColors.link
    val tileOrange = Color(0xFFFF9500)
    val tileGreen = ChatColors.success
    val tileTeal = Color(0xFF5AC8FA)

    // top-level page: rely on system back gesture / bottom nav (no back arrow)
    SettingsScaffold(title = stringResource(R.string.appearance_title), onBack = null) {

        // -- Theme --
        // Each row carries its own leading icon + tile colour, mirroring the
        // Provider / Permissions screens. Earlier only the first row had an
        // icon and rows 2–3 fell through to a 24dp Spacer, which read as a
        // visual hiccup at the section boundary.
        SettingsSection(
            header = stringResource(R.string.appearance_section_theme),
            footer = stringResource(R.string.appearance_theme_footer),
        ) {
            data class ThemeRow(val label: String, val icon: ImageVector, val tint: Color)
            val themeRows = listOf(
                ThemeRow(stringResource(R.string.appearance_theme_system), Icons.Outlined.BrightnessAuto, tilePurple),
                ThemeRow(stringResource(R.string.appearance_theme_light), Icons.Outlined.LightMode, tileOrange),
                ThemeRow(stringResource(R.string.appearance_theme_dark), Icons.Outlined.DarkMode, tilePurple),
            )
            themeRows.forEachIndexed { idx, row ->
                SettingsChoiceRow(
                    title = row.label,
                    selected = themeMode == idx,
                    onSelect = {
                        themeMode = idx
                        prefs.edit().putInt(KEY_THEME_MODE, idx).apply()
                        onThemeChanged(idx)
                    },
                    leading = {
                        androidx.compose.material3.Icon(
                            row.icon,
                            contentDescription = null,
                            tint = row.tint,
                        )
                    },
                    showDivider = idx < themeRows.size - 1,
                )
            }
        }

        // [composer-glass-1115] -- Glass --
        // Its own card: a Switch does not belong inside a card of radio rows
        // (the first attempt put it under Light/Dark and read as "a fourth
        // theme option"), and the row itself carries a TITLE ONLY — every
        // explanation lives in the card footer, like the Theme card above it.
        SettingsSection(
            header = stringResource(R.string.appearance_section_glass),
            footer = stringResource(R.string.appearance_glass_footer),
        ) {
            SettingsSwitchRow(
                icon = Icons.Outlined.ChatBubbleOutline,
                iconColor = tileBlue,
                title = stringResource(R.string.appearance_glass_title),
                checked = composerGlassEnabled,
                onCheckedChange = {
                    composerGlassEnabled = it
                    ChatTuningPrefs.prefs(context).edit()
                        .putBoolean(ChatTuningPrefs.KEY_COMPOSER_GLASS_ENABLED, it)
                        .apply()
                },
                showDivider = false,
            )
        }

        // -- Chat Menu --
        // Keep this immediately after the Theme / Glass pair: it controls the
        // chat action surface, while the remaining sections retain their prior
        // relative order.
        SettingsSection(
            header = stringResource(R.string.appearance_section_chat_menu),
        ) {
            SettingsRow(
                icon = Icons.Outlined.MoreVert,
                iconColor = tileTeal,
                title = stringResource(R.string.appearance_section_chat_menu),
                subtitle = stringResource(R.string.appearance_chat_menu_summary),
                onClick = onChatMenuClick,
                showChevron = false,
                showDivider = false,
            )
        }

        // -- Launch Session --
        // Same per-row icon treatment as the Theme section. Bolt = Auto
        // (system picks), History = Last Session (revisit), ChatBubble =
        // New Chat (compose; also re-fires on every foreground resume).
        // Mode 3 (Safe Start, formerly the deleted Home/session-list) has no
        // settings row — it survives only as the internal circuit-breaker
        // target; the stored value 3 remains valid via LaunchSessionMode.
        SettingsSection(
            header = stringResource(R.string.appearance_section_launch),
            footer = stringResource(R.string.appearance_launch_footer),
        ) {
            data class LaunchRow(val label: String, val icon: ImageVector, val tint: Color)
            val launchRows = listOf(
                LaunchRow(stringResource(R.string.appearance_launch_auto), Icons.Outlined.Bolt, tileBlue),
                LaunchRow(stringResource(R.string.appearance_launch_last), Icons.Outlined.History, tileTeal),
                LaunchRow(stringResource(R.string.appearance_launch_new), Icons.Outlined.ChatBubbleOutline, tileGreen),
            )
            launchRows.forEachIndexed { idx, row ->
                SettingsChoiceRow(
                    title = row.label,
                    selected = launchSession == idx,
                    onSelect = {
                        launchSession = idx
                        prefs.edit().putInt(KEY_LAUNCH_SESSION, idx).apply()
                    },
                    leading = {
                        androidx.compose.material3.Icon(
                            row.icon,
                            contentDescription = null,
                            tint = row.tint,
                        )
                    },
                    showDivider = idx < launchRows.size - 1,
                )
            }
        }

        // -- Return Key (mirrors iOS AppearanceSettingsView stringResource(R.string.appearance_section_return_key) section) --
        // 0=Newline (default), 1=Send. Hardware Shift+Enter always inserts a
        // newline regardless of this setting — matches iOS behavior and
        // overrides the read in ChatScreen's onKeyEvent handler.
        SettingsSection(
            header = stringResource(R.string.appearance_section_return_key),
            footer = stringResource(R.string.appearance_return_key_footer),
        ) {
            data class ReturnRow(val label: String, val value: Int)
            val returnRows = listOf(
                ReturnRow(stringResource(R.string.appearance_return_key_newline), 0),
                ReturnRow(stringResource(R.string.appearance_return_key_send), 1),
            )
            returnRows.forEachIndexed { idx, row ->
                SettingsChoiceRow(
                    title = row.label,
                    selected = returnKeyBehavior == row.value,
                    onSelect = {
                        returnKeyBehavior = row.value
                        prefs.edit().putInt(KEY_RETURN_KEY_BEHAVIOR, row.value).apply()
                    },
                    leading = {
                        if (idx == 0) {
                            androidx.compose.material3.Icon(
                                Icons.AutoMirrored.Outlined.KeyboardReturn,
                                contentDescription = null,
                                tint = tilePurple,
                            )
                        } else {
                            androidx.compose.material3.Icon(
                                Icons.AutoMirrored.Outlined.Send,
                                contentDescription = null,
                                tint = tileGreen,
                            )
                        }
                    },
                    showDivider = idx < returnRows.size - 1,
                )
            }
        }

        // -- Keep Screen Awake --
        // Holds FLAG_KEEP_SCREEN_ON on the activity window while any session
        // has an active task (mirrors iOS UIApplication.isIdleTimerDisabled
        // pattern in KeepScreenAwakeController). Default off — battery cost
        // is real and most users don't need it.
        SettingsSection(
            header = stringResource(R.string.appearance_section_keep_awake),
            footer = stringResource(R.string.appearance_keep_awake_footer),
        ) {
            SettingsSwitchRow(
                icon = Icons.Outlined.ScreenLockPortrait,
                iconColor = tileGreen,
                title = stringResource(R.string.appearance_keep_awake_title),
                checked = keepScreenAwake,
                onCheckedChange = {
                    keepScreenAwake = it
                    prefs.edit().putBoolean(KEY_KEEP_SCREEN_AWAKE, it).apply()
                },
                showDivider = false,
            )
        }

        // -- Tool Status Bar --
        SettingsSection(
            header = stringResource(R.string.appearance_section_tool_preview),
            footer = stringResource(R.string.appearance_tool_preview_footer),
        ) {
            // Whole-bar visibility. Independent of the preview-window toggle
            // below (which only hides the thumbnail ON this bar). When this is
            // off the entire floating status bar (text + spinner + thumbnail)
            // is hidden and reserves no space.
            SettingsSwitchRow(
                icon = Icons.Outlined.Construction,
                iconColor = tileTeal,
                title = stringResource(R.string.appearance_tool_status_bar_title),
                checked = toolStatusBar,
                onCheckedChange = {
                    toolStatusBar = it
                    prefs.edit().putBoolean(KEY_TOOL_STATUS_BAR, it).apply()
                },
                showDivider = true,
            )
            SettingsSwitchRow(
                icon = Icons.Outlined.Visibility,
                iconColor = tileTeal,
                title = stringResource(R.string.appearance_tool_preview_title),
                checked = toolPreview,
                onCheckedChange = {
                    toolPreview = it
                    prefs.edit().putBoolean(KEY_TOOL_PREVIEW, it).apply()
                },
                showDivider = false,
            )
        }

        // [T-thinking-auto-expand-toggle] -- Deep Thinking --
        // Whether a NEW streaming thinking block opens expanded while the model
        // reasons (ON) or stays collapsed (OFF, default). Only affects the
        // streaming auto-expand; manual taps always work either way. Mirrors iOS
        // AppearanceSettingsView "Deep Thinking" section.
        SettingsSection(
            header = stringResource(R.string.appearance_section_deep_thinking),
            footer = stringResource(R.string.appearance_auto_expand_thinking_footer),
        ) {
            SettingsSwitchRow(
                icon = Icons.Outlined.Psychology,
                iconColor = tilePurple,
                title = stringResource(R.string.appearance_auto_expand_thinking_title),
                checked = autoExpandThinking,
                onCheckedChange = {
                    autoExpandThinking = it
                    prefs.edit().putBoolean(KEY_AUTO_EXPAND_THINKING, it).apply()
                },
                showDivider = false,
            )
        }

        // Keep thinking and tool calls in a separate panel opened from the
        // assistant status line. OFF restores one inline row per block.
        SettingsSection(
            header = stringResource(R.string.appearance_section_tool_steps),
            footer = stringResource(R.string.appearance_tool_fold_footer),
        ) {
            SettingsChoiceRow(
                title = stringResource(R.string.appearance_tool_process_panel),
                selected = processDisplay == com.rikkaminis.app.ui.chat.ProcessDisplay.PANEL,
                onSelect = {
                    processDisplay = com.rikkaminis.app.ui.chat.ProcessDisplay.PANEL
                    prefs.edit().putString(KEY_TOOL_PROCESS_DISPLAY, processDisplay.wireToken).apply()
                },
            )
            SettingsChoiceRow(
                title = stringResource(R.string.appearance_tool_process_folded),
                selected = processDisplay == com.rikkaminis.app.ui.chat.ProcessDisplay.FOLDED,
                onSelect = {
                    processDisplay = com.rikkaminis.app.ui.chat.ProcessDisplay.FOLDED
                    prefs.edit().putString(KEY_TOOL_PROCESS_DISPLAY, processDisplay.wireToken).apply()
                },
            )
            SettingsChoiceRow(
                title = stringResource(R.string.appearance_tool_process_expanded),
                selected = processDisplay == com.rikkaminis.app.ui.chat.ProcessDisplay.EXPANDED,
                onSelect = {
                    processDisplay = com.rikkaminis.app.ui.chat.ProcessDisplay.EXPANDED
                    prefs.edit().putString(KEY_TOOL_PROCESS_DISPLAY, processDisplay.wireToken).apply()
                },
                showDivider = false,
            )
        }

        // [T-thinking-header-toggles] -- Thinking Header --
        // Which extras a thinking block header shows next to its title. Length
        // (a char count) is ON by default; the phase duration is opt-in because
        // it only exists in-session. Both are also settable from minis-config as
        // `chat.thinkingShowCharCount` / `chat.thinkingShowDuration`.
        SettingsSection(
            header = stringResource(R.string.appearance_section_thinking_header),
            footer = stringResource(R.string.appearance_thinking_header_footer),
        ) {
            SettingsSwitchRow(
                icon = Icons.Outlined.Numbers,
                iconColor = tilePurple,
                title = stringResource(R.string.appearance_thinking_show_chars_title),
                checked = thinkingShowCharCount,
                onCheckedChange = {
                    thinkingShowCharCount = it
                    prefs.edit().putBoolean(KEY_THINKING_SHOW_CHAR_COUNT, it).apply()
                },
            )
            SettingsSwitchRow(
                icon = Icons.Outlined.Timer,
                iconColor = tilePurple,
                title = stringResource(R.string.appearance_thinking_show_duration_title),
                checked = thinkingShowDuration,
                onCheckedChange = {
                    thinkingShowDuration = it
                    prefs.edit().putBoolean(KEY_THINKING_SHOW_DURATION, it).apply()
                },
                showDivider = false,
            )
        }

        // -- Chat Title (T-chat-title-pill) --
        // Sticky session-title pill that appears at the top of the chat
        // when the user scrolls back through history. Default ON; toggle
        // also reachable via `minis-config set appearance.show_chat_title`.
        SettingsSection(
            header = stringResource(R.string.appearance_section_chat_title),
            footer = stringResource(R.string.appearance_show_chat_title_footer),
        ) {
            SettingsSwitchRow(
                icon = Icons.Outlined.ChatBubbleOutline,
                iconColor = tileBlue,
                title = stringResource(R.string.appearance_show_chat_title),
                subtitle = stringResource(R.string.appearance_show_chat_title_subtitle),
                checked = showChatTitle,
                onCheckedChange = {
                    showChatTitle = it
                    prefs.edit().putBoolean(KEY_SHOW_CHAT_TITLE, it).apply()
                },
                showDivider = false,
            )
        }

        // -- Font Size --
        SettingsSection(
            header = stringResource(R.string.appearance_section_font_size),
            footer = stringResource(R.string.appearance_font_size_footer),
        ) {
            SettingsRow(
                icon = Icons.Outlined.FormatSize,
                iconColor = tileOrange,
                title = stringResource(R.string.appearance_font_scale_title),
                subtitle = stringResource(R.string.appearance_font_scale_subtitle),
                onClick = null,
                showChevron = false,
                showDivider = true,
            )
            FontScaleSliderRow(
                label = stringResource(R.string.appearance_font_chat_input),
                level = chatInputLevel,
                onLevelChange = {
                    chatInputLevel = it
                    prefs.edit().putInt(KEY_FONT_CHAT_INPUT, it).apply()
                },
                showDivider = true,
            )
            FontScaleSliderRow(
                label = stringResource(R.string.appearance_font_message),
                level = messageLevel,
                onLevelChange = {
                    messageLevel = it
                    prefs.edit().putInt(KEY_FONT_MESSAGE, it).apply()
                },
                showDivider = true,
            )
            FontScaleSliderRow(
                label = stringResource(R.string.appearance_font_app_base),
                level = appBaseLevel,
                onLevelChange = {
                    appBaseLevel = it
                    prefs.edit().putInt(KEY_FONT_APP_BASE, it).apply()
                },
                showDivider = fontsModified,
            )
            if (fontsModified) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    MinisTextButton(onClick = {
                        chatInputLevel = 0; messageLevel = 0; appBaseLevel = 0
                        prefs.edit()
                            .putInt(KEY_FONT_CHAT_INPUT, 0)
                            .putInt(KEY_FONT_MESSAGE, 0)
                            .putInt(KEY_FONT_APP_BASE, 0)
                            .apply()
                    }) {
                        Text(stringResource(R.string.appearance_font_reset), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        // -- Language --
        SettingsSection(
            header = stringResource(R.string.appearance_section_language),
            footer = stringResource(R.string.appearance_language_footer),
        ) {
            languageOptions.forEachIndexed { idx, lang ->
                SettingsChoiceRow(
                    title = if (lang.code.isEmpty()) stringResource(R.string.appearance_theme_system) else lang.label,
                    selected = selectedLanguage == lang.code,
                    onSelect = {
                        selectedLanguage = lang.code
                        // [da1034-B1 / B-02] One call, not two halves: the
                        // pref write and the live-locale push are shared with
                        // the external-write path in the prefs listener below.
                        applyLanguageChange(context, prefs, lang.code)
                    },
                    leading = {
                        Text(lang.flag, fontSize = 22.sp, modifier = Modifier.width(30.dp))
                    },
                    showDivider = idx < languageOptions.size - 1,
                )
            }
        }

        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun FontScaleSliderRow(
    label: String,
    level: Int,
    onLevelChange: (Int) -> Unit,
    showDivider: Boolean,
) {
    val idx = fontScaleValues.indexOf(level).coerceIn(0, fontScaleValues.lastIndex)
    var sliderPos by remember(level) { mutableFloatStateOf(idx.toFloat()) }
    val currentLabel = fontScaleLabels.getOrElse(sliderPos.roundToInt()) { "Default" }

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                currentLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Text("A", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(
                value = sliderPos,
                onValueChange = { sliderPos = it },
                onValueChangeFinished = {
                    val newIdx = sliderPos.roundToInt().coerceIn(0, fontScaleValues.lastIndex)
                    sliderPos = newIdx.toFloat()
                    onLevelChange(fontScaleValues[newIdx])
                },
                valueRange = 0f..5f,
                steps = 4,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = 8.dp),
            )
            Text("A", fontSize = 20.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (showDivider) {
        val dividerColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
        androidx.compose.foundation.layout.Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 14.dp)
                .height(0.5.dp)
                .background(dividerColor),
        )
    }
}
