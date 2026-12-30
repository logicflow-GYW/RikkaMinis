package com.rikkaminis.app.ui.settings

import com.rikkaminis.app.R
import com.rikkaminis.app.config.AttachActionCatalog
import com.rikkaminis.app.config.ChatActionCatalog
import com.rikkaminis.app.config.ChatMenuPrefs

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * Chat action customization — dedicated screen reached from
 * Settings → Appearance → Chat Menu.
 *
 * The top bar, composer and history drawer header have fixed switches.
 * The reorderable menus and footer are independent of those switches:
 *   (A) Top-right menu — the twelve menu-renderable actions each have a
 *       visibility Switch; the order defines the "..." menu rendering. The
 *       two footer-only actions (Token Usage, Settings) are intentionally
 *       absent: the menu's rendering loop has no branch for them, so a
 *       switch would be a dead control.
 *   (B) History drawer footer — all fourteen pool entries have a pin Switch; the order
 *       defines the footer FlowRow rendering. SETTINGS, when pinned, is
 *       always anchored last (its row is non-draggable + shows a "fixed
 *       right" hint; it is also a *wall* for the other rows' drags, so no
 *       gesture can swap it out of that slot — F-12); the row is always
 *       listed so it can always be re-pinned.
 *   (C) Composer attach menu — each attachment action has a visibility Switch.
 *
 * Each movable row has a drag handle (≡) to grab and reorder (long-press + drag,
 * live swap as you cross the half-row boundary). Order and visibility / pin
 * are persisted to appearance_prefs via ChatMenuPrefs, so they round-trip
 * through minis-config and every local backup automatically.
 */
@Composable
fun ChatMenuSettingsScreen(
    onBack: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { getAppearancePrefs(context) }
    val rowHeight = 56.dp
    val rowHeightPx = with(LocalDensity.current) { rowHeight.toPx() }

    // Section A: top-right menu order — only the twelve menu-renderable
    // actions. TOKEN_USAGE / SETTINGS are footer-only: the "..." menu's
    // rendering loop (ChatScreen) has no branch for them, so a visibility
    // switch would be a dead control that silently does nothing AND could
    // resurrect the empty-"..."-button bug (menu visible while its content
    // list stays empty). Filtering here keeps the section and the rendering
    // loop in lock-step; writeOrder's sanitizeForWrite re-appends the two
    // footer-only keys at their default (trailing) position on save.
    var menuOrder by remember {
        mutableStateOf(
            ChatMenuPrefs.resolveOrder(prefs)
                .filter { it in ChatMenuPrefs.DEFAULT_ORDER },
        )
    }
    // Section B: footer pin order (all 10 entries, with SETTINGS anchored)
    // via settingsPinOrder — the settings list must always contain all ten
    // rows so SETTINGS stays re-pinnable even after it was unpinned (an
    // anchorSettingsLast-filtered list would drop the row and leave no way
    // back).
    var footerOrder by remember {
        mutableStateOf(
            ChatMenuPrefs.settingsPinOrder(prefs),
        )
    }
    // Section C: composer attach ("+") menu — the three attach actions each
    // have a visibility Switch; the order defines the "+" menu rendering.
    // Unlike sections A/B this list is a plain order over AttachActionCatalog.
    var attachOrder by remember {
        mutableStateOf(
            ChatMenuPrefs.resolveAttachOrder(prefs),
        )
    }
    var draggingEntry by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    // Tick to trigger Switch state re-read on external prefs changes
    var prefsTick by remember { mutableStateOf(0) }

    // [FIX-6 / F-241] Bump the tick when `appearance_prefs` is written OUTSIDE
    // this screen — `minis-config set appearance.topBar.inputHistory …` /
    // `appearance.composer.modelPickerButton …` (both registered in
    // ConfigBuiltins) or a backup-restore. `prefsTick` already exists as the
    // recomposition trigger for the in-screen switches; without a listener it
    // never moved for external writes, so the switches kept rendering the
    // values read at first composition.
    //
    // [da1021-D] Two gaps closed here:
    //  1. The guard used to match ONLY `key.startsWith("chatMenu.")`, but the
    //     two top-bar/composer keys are `topBar.inputHistory.visible` and
    //     `composer.modelPickerButton.visible` — they never fired the tick, so
    //     the two switches this KDoc names kept rendering stale values on
    //     external writes. The predicate now matches the self-contained set:
    //     the chatMenu.* prefix OR the two fixed keys (referenced via
    //     ChatMenuPrefs constants — single source, no second string copy).
    //  2. The three order States (menuOrder / footerOrder / attachOrder) were
    //     never re-read either: an external restore of `chatMenu.order` /
    //     `chatMenu.pinOrder` / `chatMenu.attachOrder` left the lists stale,
    //     and a subsequent in-screen drag would write the stale order back.
    //     The re-read expressions are VERBATIM copies of the first-composition
    //     reads (resolveOrder + defaultMenuVisible filter / settingsPinOrder /
    //     resolveAttachOrder) so an external restore renders exactly the list
    //     a fresh open would. Guarded by `draggingEntry == null` so an async
    //     listener notification can't interrupt an in-flight drag gesture or
    //     overwrite the commit* write-back path (which is idempotent: the
    //     re-read reproduces the same list the commit wrote).
    DisposableEffect(context) {
        val prefs = context.applicationContext
            .getSharedPreferences(ChatMenuPrefs.PREFS, android.content.Context.MODE_PRIVATE)
        val listener =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                // Android 11+ sends a null key when all preferences are cleared.
                if (key == null || key.startsWith("chatMenu.") ||
                    key == ChatMenuPrefs.TOP_BAR_INPUT_HISTORY_PREF ||
                    key == ChatMenuPrefs.COMPOSER_MODEL_PICKER_BUTTON_PREF
                ) {
                    prefsTick++
                    if (draggingEntry == null) {
                        menuOrder = ChatMenuPrefs.resolveOrder(prefs)
                            .filter { it in ChatMenuPrefs.DEFAULT_ORDER }
                        footerOrder = ChatMenuPrefs.settingsPinOrder(prefs)
                        attachOrder = ChatMenuPrefs.resolveAttachOrder(prefs)
                    }
                }
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun commitMenuOrder(newOrder: List<String>) {
        menuOrder = newOrder
        ChatMenuPrefs.writeOrder(prefs, newOrder)
    }

    fun commitFooterOrder(newOrder: List<String>) {
        footerOrder = newOrder
        ChatMenuPrefs.writePinOrder(prefs, newOrder)
    }

    fun commitAttachOrder(newOrder: List<String>) {
        attachOrder = newOrder
        ChatMenuPrefs.writeAttachOrder(prefs, newOrder)
    }

    fun moveMenuEntryBy(entryKey: String, delta: Int): Boolean {
        val moved = moveEntryByDelta(menuOrder, entryKey, delta) ?: return false
        commitMenuOrder(moved)
        return true
    }

    fun moveAttachEntryBy(entryKey: String, delta: Int): Boolean {
        val moved = moveEntryByDelta(attachOrder, entryKey, delta) ?: return false
        commitAttachOrder(moved)
        return true
    }

    fun moveFooterEntryBy(entryKey: String, delta: Int): Boolean {
        val from = footerOrder.indexOf(entryKey)
        if (from < 0) return false
        val target = chatMenuDragTargetIndex(footerOrder, from, delta, setOf(ChatMenuPrefs.SETTINGS))
        if (target == from) return false
        commitFooterOrder(chatMenuDragSwap(footerOrder, from, target))
        return true
    }

    SettingsScaffold(
        title = stringResource(R.string.appearance_section_chat_menu),
        onBack = onBack,
        navigation = {},
    ) {
        // Section 0: fixed composer/top-bar button visibility — high-frequency
        // fixed slots, each with a single Switch (few options, kept near the
        // top). Independent of the "..." menu pool below.
        SettingsSection(
            header = stringResource(R.string.appearance_chat_menu_section_topbar),
            footer = null,
        ) {
            // Read prefsTick to establish re-composition dependency when prefs
            // change (same technique DraggableActionRow uses) — otherwise
            // toggling the switch below updates the value but the switch's
            // checked state would not re-render after the callback fires.
            @Suppress("UNUSED_EXPRESSION")
            prefsTick
            SettingsSwitchRow(
                title = stringResource(R.string.input_history_title),
                subtitle = stringResource(R.string.input_history_topbar_description),
                checked = ChatMenuPrefs.isTopBarInputHistoryVisible(prefs),
                onCheckedChange = { newValue ->
                    ChatMenuPrefs.setTopBarInputHistoryVisible(prefs, newValue)
                    prefsTick++
                },
            )
            SettingsSwitchRow(
                title = stringResource(R.string.composer_model_picker_button_title),
                subtitle = stringResource(R.string.composer_model_picker_button_description),
                checked = ChatMenuPrefs.isComposerModelPickerVisible(prefs),
                onCheckedChange = { newValue ->
                    ChatMenuPrefs.setComposerModelPickerVisible(prefs, newValue)
                    prefsTick++
                },
            )
        }

        SettingsSection(
            header = stringResource(R.string.appearance_chat_menu_section_drawer_header),
            footer = stringResource(R.string.appearance_chat_menu_footer_drawer_header),
        ) {
            // Re-read both switches on external config writes and restores.
            @Suppress("UNUSED_EXPRESSION")
            prefsTick
            DrawerHeaderSwitch(
                icon = Icons.Default.Checklist,
                title = stringResource(R.string.task_list_title),
                checked = ChatMenuPrefs.isDrawerHeaderTasksVisible(prefs),
                onCheckedChange = { ChatMenuPrefs.setDrawerHeaderTasksVisible(prefs, it) },
            )
            DrawerHeaderSwitch(
                icon = Icons.Default.Search,
                title = stringResource(R.string.message_search_title),
                checked = ChatMenuPrefs.isDrawerHeaderSearchVisible(prefs),
                onCheckedChange = { ChatMenuPrefs.setDrawerHeaderSearchVisible(prefs, it) },
                showDivider = false,
            )
        }

        // Section C: composer attach ("+") menu
        SettingsSection(
            header = stringResource(R.string.appearance_chat_menu_section_attach),
            footer = stringResource(R.string.appearance_chat_menu_footer_attach),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                attachOrder.forEachIndexed { index, entryKey ->
                    key(entryKey) {
                        AttachActionCatalog.spec(entryKey)?.let { spec ->
                            DraggableActionRow(
                                entryKey = entryKey,
                                icon = spec.icon,
                                title = stringResource(spec.titleRes),
                                index = index,
                                isLast = index == attachOrder.lastIndex,
                                draggable = true,
                                rowHeightPx = rowHeightPx,
                                order = attachOrder,
                                moveUpLabel = stringResource(R.string.thinking_rules_move_up),
                                onMoveUp = if (index > 0) ({ key -> moveAttachEntryBy(key, -1) }) else null,
                                moveDownLabel = stringResource(R.string.thinking_rules_move_down),
                                onMoveDown = if (index < attachOrder.lastIndex) ({ key -> moveAttachEntryBy(key, 1) }) else null,
                                draggingEntry = draggingEntry,
                                dragOffset = dragOffset,
                                onDragStart = { draggingEntry = it; dragOffset = 0f },
                                onDragEnd = { draggingEntry = null; dragOffset = 0f },
                                onDragOffsetChange = { dragOffset = it },
                                onCommitOrder = ::commitAttachOrder,
                                prefsTick = prefsTick,
                            ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(
                                    checked = ChatMenuPrefs.isAttachVisible(prefs, entryKey),
                                    onCheckedChange = { newValue ->
                                        ChatMenuPrefs.setAttachVisible(prefs, entryKey, newValue)
                                        prefsTick++
                                    },
                                )
                            }
                            }
                        }
                    }
                }
            }
        }
        // Section A: top-right "..." menu
        SettingsSection(
            header = stringResource(R.string.appearance_chat_menu_section_menu),
            footer = stringResource(R.string.appearance_chat_menu_footer),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                menuOrder.forEachIndexed { index, entryKey ->
                    key(entryKey) {
                        ChatActionCatalog.spec(entryKey)?.let { spec ->
                            DraggableActionRow(
                                entryKey = entryKey,
                                icon = spec.icon,
                                title = stringResource(spec.titleRes),
                                index = index,
                                isLast = index == menuOrder.lastIndex,
                                draggable = true,
                                rowHeightPx = rowHeightPx,
                                order = menuOrder,
                                moveUpLabel = stringResource(R.string.thinking_rules_move_up),
                                onMoveUp = if (index > 0) ({ key -> moveMenuEntryBy(key, -1) }) else null,
                                moveDownLabel = stringResource(R.string.thinking_rules_move_down),
                                onMoveDown = if (index < menuOrder.lastIndex) ({ key -> moveMenuEntryBy(key, 1) }) else null,
                                draggingEntry = draggingEntry,
                                dragOffset = dragOffset,
                                onDragStart = { draggingEntry = it; dragOffset = 0f },
                                onDragEnd = { draggingEntry = null; dragOffset = 0f },
                                onDragOffsetChange = { dragOffset = it },
                                onCommitOrder = ::commitMenuOrder,
                                prefsTick = prefsTick,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(
                                    checked = ChatMenuPrefs.isVisible(prefs, entryKey),
                                    onCheckedChange = { newValue ->
                                        ChatMenuPrefs.setVisible(prefs, entryKey, newValue)
                                        prefsTick++
                                    },
                                )
                            }
                            }
                        }
                    }
                }
            }
        }

        // Section B: history-drawer footer
        SettingsSection(
            header = stringResource(R.string.appearance_chat_menu_section_footer),
            footer = null,
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                footerOrder.forEachIndexed { index, entryKey ->
                    key(entryKey) {
                        val isSettings = entryKey == ChatMenuPrefs.SETTINGS
                        ChatActionCatalog.spec(entryKey)?.let { spec ->
                            DraggableActionRow(
                                entryKey = entryKey,
                                icon = spec.icon,
                                title = stringResource(spec.titleRes),
                                index = index,
                                isLast = index == footerOrder.lastIndex,
                                draggable = !isSettings,
                                // [F-12] SETTINGS is non-draggable AND a wall:
                                // without this the entry directly above it
                                // could swap with it, which (a) left the list
                                // showing SETTINGS mid-order while the drawer
                                // re-anchored it last and (b) persisted an
                                // order that disagreed with both.
                                lockedKeys = setOf(ChatMenuPrefs.SETTINGS),
                                rowHeightPx = rowHeightPx,
                                order = footerOrder,
                                moveUpLabel = stringResource(R.string.thinking_rules_move_up),
                                onMoveUp = if (!isSettings && index > 0) ({ key -> moveFooterEntryBy(key, -1) }) else null,
                                moveDownLabel = stringResource(R.string.thinking_rules_move_down),
                                onMoveDown = if (!isSettings && index < footerOrder.lastIndex - 1) ({ key -> moveFooterEntryBy(key, 1) }) else null,
                                draggingEntry = draggingEntry,
                                dragOffset = dragOffset,
                                onDragStart = { draggingEntry = it; dragOffset = 0f },
                                onDragEnd = { draggingEntry = null; dragOffset = 0f },
                                onDragOffsetChange = { dragOffset = it },
                                onCommitOrder = ::commitFooterOrder,
                                prefsTick = prefsTick,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isSettings && ChatMenuPrefs.isPinned(prefs, entryKey)) {
                                    // SETTINGS does not participate in drag; keep the
                                    // "fixed last" hint that says why its row has no
                                    // long-press gesture.
                                    Text(
                                        text = stringResource(R.string.chat_menu_settings_always_last),
                                        fontSize = 12.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(end = 8.dp),
                                    )
                                }
                                Switch(
                                    checked = ChatMenuPrefs.isPinned(prefs, entryKey),
                                    onCheckedChange = { newValue ->
                                        ChatMenuPrefs.setPinned(prefs, entryKey, newValue)
                                        prefsTick++
                                        // Re-anchor SETTINGS after pin state change:
                                        // always keep all ten rows listed (settingsPinOrder),
                                        // never let the SETTINGS row disappear.
                                        footerOrder = ChatMenuPrefs.settingsPinOrder(prefs)
                                    },
                                )
                            }
                            }
                        }
                    }
                }
            }
        }

    }
}

/** Expose the whole row as one labelled switch to accessibility services. */
@Composable
private fun DrawerHeaderSwitch(
    title: String,
    icon: ImageVector,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    showDivider: Boolean = true,
) {
    SettingsRow(
        title = title,
        icon = icon,
        modifier = Modifier.toggleable(checked, role = Role.Switch, onValueChange = onCheckedChange),
        trailing = { Switch(checked = checked, onCheckedChange = null) },
        showDivider = showDivider,
    )
}

/**
 * A single action row in the customization list: icon + title on the left,
 * [trailing] content on the right (drag handle + Switch, composed by caller).
 * Long-press anywhere on the row to lift it, then drag vertically — crossing
 * the half-row boundary swaps the entry with its neighbour, with the offset
 * corrected live so the gesture stays 1:1 with the finger.
 */
@Composable
private fun DraggableActionRow(
    entryKey: String,
    icon: ImageVector,
    title: String,
    index: Int,
    isLast: Boolean,
    draggable: Boolean,
    /**
     * Keys that must not move even though a draggable row is being dragged
     * across them ("walls", see [chatMenuDragTargetIndex]). [draggable]
     * decides whether THIS row can be grabbed; this set decides whether a
     * grab elsewhere may land on top of another row. The footer passes
     * `SETTINGS`, whose row is composed non-draggable but was still swappable
     * by its neighbour's gesture before F-12.
     */
    lockedKeys: Set<String> = emptySet(),
    rowHeightPx: Float,
    order: List<String>,
    moveUpLabel: String,
    onMoveUp: ((String) -> Boolean)?,
    moveDownLabel: String,
    onMoveDown: ((String) -> Boolean)?,
    draggingEntry: String?,
    dragOffset: Float,
    onDragStart: (String) -> Unit,
    onDragEnd: () -> Unit,
    onDragOffsetChange: (Float) -> Unit,
    onCommitOrder: (List<String>) -> Unit,
    prefsTick: Int,
    trailing: @Composable () -> Unit,
) {
    val currentOrder by rememberUpdatedState(order)
    // pointerInput's coroutine freezes captured locals at launch, so dragging
    // state must be read through rememberUpdatedState — otherwise onDrag keeps
    // seeing the initial null / 0f and the reorder logic never fires.
    val currentDraggingEntry by rememberUpdatedState(draggingEntry)
    val currentDragOffset by rememberUpdatedState(dragOffset)
    // Same freeze rule as the two above: `lockedKeys` is captured by the
    // pointerInput coroutine at launch, and the footer builds it inline
    // (`setOf(ChatMenuPrefs.SETTINGS)`), so a fresh instance per recomposition
    // must not be able to leave the handler holding a stale set.
    val currentLockedKeys by rememberUpdatedState(lockedKeys)
    val currentMoveUp by rememberUpdatedState(onMoveUp)
    val currentMoveDown by rememberUpdatedState(onMoveDown)
    val haptics = LocalHapticFeedback.current
    val isDragging = draggingEntry == entryKey

    // Read prefsTick to establish re-composition dependency when prefs change
    @Suppress("UNUSED_EXPRESSION")
    prefsTick

    val accessibility = if (draggable) {
        Modifier.reorderAccessibilityActions(
            moveUpLabel = moveUpLabel,
            onMoveUp = currentMoveUp?.let { callback -> { callback(entryKey) } },
            moveDownLabel = moveDownLabel,
            onMoveDown = currentMoveDown?.let { callback -> { callback(entryKey) } },
        )
    } else {
        Modifier
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .offset { IntOffset(0, if (isDragging) dragOffset.roundToInt() else 0) }
            .then(accessibility)
            .then(
                if (draggable) {
                    Modifier.pointerInput(entryKey) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = {
                                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                                onDragStart(entryKey)
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                val newOffset = currentDragOffset + amount.y
                                onDragOffsetChange(newOffset)
                                val currentIndex = currentOrder.indexOf(currentDraggingEntry)
                                if (currentIndex < 0) return@detectDragGesturesAfterLongPress
                                val delta = (newOffset / rowHeightPx).roundToInt()
                                if (delta != 0) {
                                    // [F-12] The landing slot is clamped to the
                                    // draggable run: a locked row (footer
                                    // SETTINGS) is a wall, so the swap can no
                                    // longer push it out of its slot and the
                                    // committed order stays equal to the order
                                    // the list renders.
                                    val targetIndex = chatMenuDragTargetIndex(
                                        order = currentOrder,
                                        currentIndex = currentIndex,
                                        delta = delta,
                                        lockedKeys = currentLockedKeys,
                                    )
                                    if (targetIndex != currentIndex) {
                                        onDragOffsetChange(newOffset - (targetIndex - currentIndex) * rowHeightPx)
                                        onCommitOrder(chatMenuDragSwap(currentOrder, currentIndex, targetIndex))
                                    }
                                }
                            },
                            onDragEnd = {
                                haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                onDragEnd()
                            },
                            onDragCancel = {
                                haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                                onDragEnd()
                            },
                        )
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        SettingsRow(
            icon = icon,
            iconColor = MaterialTheme.colorScheme.primary,
            title = title,
            onClick = null,
            showChevron = false,
            showDivider = !isLast,
            trailing = trailing,
        )
    }
}
