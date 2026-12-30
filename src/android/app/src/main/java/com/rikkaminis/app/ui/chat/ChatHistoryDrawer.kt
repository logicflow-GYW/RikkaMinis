package com.rikkaminis.app.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rikkaminis.app.R
import com.rikkaminis.app.config.ChatActionSpec
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.repository.ChatRepository
import com.rikkaminis.app.provider.openai.stripOrphanThinkClosers
import com.rikkaminis.app.service.SessionActivityTracker
import com.rikkaminis.app.service.SessionBadgeStore
import com.rikkaminis.app.ui.components.MinisAlertDialog
import com.rikkaminis.app.ui.sessions.DatePeriod
import com.rikkaminis.app.ui.sessions.categoryStyle
import com.rikkaminis.app.ui.sessions.groupSessionsByDate
import com.rikkaminis.app.ui.sessions.relativeDate
import kotlinx.coroutines.launch

/**
 * RikkaHub-style chat-history drawer that slides out from the left of the
 * chat screen. Mirrors [com.rikkaminis.app.ui.sessions.SessionListScreen] but
 * in a slimmer, always-available form so the user can switch conversations
 * without leaving the current chat (the session list remains reachable as the
 * navigation start destination).
 *
 * Data comes straight off [ChatRepository.observeSessions] — the same Room
 * flow the full list uses — so pins, deletions, titles and last-message
 * previews stay live and consistent with the standalone list. Section
 * grouping, category icons and relative timestamps reuse the (now `internal`)
 * helpers exported by SessionListScreen so there is a single source of truth.
 *
 * @param currentSessionId the chat currently displayed, highlighted in the list.
 * @param headerTasksVisible whether to show the task manager button.
 * @param headerSearchVisible whether to show the cross-session search button.
 * @param draft the persisted unsent-draft snapshot (id + text) to surface as a
 *        "Draft" row; null hides the row. The row is hidden while the user is
 *        already inside that draft.
 * @param onOpenDraft resume the draft session (caller closes the drawer).
 * @param onDiscardDraft drop the persisted draft (user confirms in the dialog).
 * @param onSessionClick open another conversation (caller closes the drawer).
 * @param onMessageClick jump to a search result (session ID, message ID).
 * @param onNewChat start a fresh draft chat — used only as the fallback when
 *        the user deletes the chat they are currently viewing from the drawer
 *        (no visible button: creating a chat lives in the "..." menu and the
 *        session list).
 * @param footerActions the resolved, availability-filtered list of actions to
 *        render in the bottom bar. Empty list hides the footer entirely
 *        (divider + bar). Each spec carries the key, icon and title.
 * @param onAction single dispatcher for footer action taps — the caller
 *        resolves the key into the actual side effect (open sheet, navigate,
 *        toggle state).
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
fun ChatHistoryDrawer(
    chatRepository: ChatRepository,
    currentSessionId: String,
    headerTasksVisible: Boolean,
    headerSearchVisible: Boolean,
    draft: com.rikkaminis.app.data.ComposerDraftStore.DraftSnapshot? = null,
    onOpenDraft: () -> Unit = {},
    onDiscardDraft: () -> Unit = {},
    onSessionClick: (String) -> Unit,
    onMessageClick: (String, String) -> Unit,
    onNewChat: () -> Unit,
    footerActions: List<ChatActionSpec> = emptyList(),
    onAction: (String) -> Unit = {},
    // [chat-menu-model-toggles-1126] Persistent ON/OFF actions (Fast Mode,
    // Enhanced Cache) → their current state. A key present in this map IS a
    // toggle: its footer icon is tinted with the primary colour while ON and
    // announces on/off to TalkBack (the "..." menu shows a trailing Switch,
    // which has nowhere to live on a 22dp footer icon). Keys absent from the
    // map are plain one-shot actions and render exactly as before.
    actionStates: Map<String, Boolean> = emptyMap(),
    onPinSession: (String) -> Unit = {},
    // [feat/drawer-context-menu] Manual title regeneration. Only wire it for
    // the CURRENT session — the ChatViewModel has no per-session regeneration
    // path, so callers must ignore the id for non-current rows (the menu item
    // is only shown on the current session's row).
    onRegenerateTitle: (String) -> Unit = {},
) {
    val sessions by remember(chatRepository) { chatRepository.observeSessions() }
        .collectAsState(initial = emptyList())

    // [P0-1-drawer-title-visibility] Visibility must not depend on the
    // auto-generated title: a session that has real messages has to be
    // findable even while its title is still pending (or after title
    // generation failed), and message-less draft rows (the current unsent
    // chat, ghost rows from /memory or /thinking toggles) stay hidden.
    //
    // [dv24-b3] …nor may it depend on the row having `messages` rows yet. A
    // session whose body is known only through `last_message` (a promoted
    // draft — see `promoteDraftIfNeeded` — or a turn whose first assistant row
    // is not durable yet, [T-android-session-last-message-live-tool-call]) has
    // content the user typed and must be reachable. The ghost-row guard stays
    // exact: those rows are created by a settings toggle, carry no preview and
    // no message, so they fail all three terms.
    val nonEmptyIds by remember(chatRepository) { chatRepository.observeSessionIdsWithMessages() }
        .collectAsState(initial = emptySet())
    val visibleSessions = remember(sessions, nonEmptyIds) {
        sessions.filter { session ->
            isDrawerRowVisible(
                pinnedAt = session.pinnedAt,
                hasMessages = session.id in nonEmptyIds,
                lastMessage = session.lastMessage,
            )
        }
    }
    val grouped = remember(visibleSessions) { groupSessionsByDate(visibleSessions) }

    var deleteTarget by remember { mutableStateOf<ChatSessionEntity?>(null) }
    var searching by remember { mutableStateOf(false) }

    var showingTasks by remember { mutableStateOf(false) }
    if (showingTasks) {
        TaskManagerSheet(
            repository = chatRepository,
            sessions = sessions,
            currentSessionId = currentSessionId,
            onDismiss = { showingTasks = false },
            open = { sid, messageId ->
                showingTasks = false
                if (messageId == null) onSessionClick(sid) else onMessageClick(sid, messageId)
            },
        )
    }
    if (searching) {
        MessageSearchSheet(
            repository = chatRepository,
            sessions = visibleSessions,
            currentSessionId = currentSessionId,
            onDismiss = { searching = false },
            onSelect = { match ->
                searching = false
                onMessageClick(match.sessionId, match.messageId)
            },
        )
    }

    ModalDrawerSheet(
        // Preserve a scrim tap target beside the drawer, including in split screen.
        modifier = Modifier.width((LocalConfiguration.current.screenWidthDp - 56).coerceIn(256, 360).dp),
        drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            HistoryDrawerHeader(
                tasksVisible = headerTasksVisible,
                searchVisible = headerSearchVisible,
                onTasks = { showingTasks = true },
                onSearch = { searching = true },
            )

            // [composer-draft-v1] Persistent unsent-draft entry. Click resumes
            // the draft session; long-press discards it. Shown above the
            // session list, even when there are no sessions yet.
            var discardDraft by remember { mutableStateOf(false) }
            draft?.let { d ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp)
                        .combinedClickable(
                            onClick = onOpenDraft,
                            onLongClick = { discardDraft = true },
                        )
                        .padding(start = 20.dp, end = 20.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = d.text.trim(),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = stringResource(R.string.draft_label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 20.dp),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
            }
            if (discardDraft) {
                MinisAlertDialog(
                    onDismissRequest = { discardDraft = false },
                    title = stringResource(R.string.draft_label),
                    confirmText = stringResource(R.string.delete),
                    onConfirm = {
                        onDiscardDraft()
                        discardDraft = false
                    },
                    text = stringResource(R.string.draft_discard_confirm),
                    isDestructive = true,
                )
            }

            if (visibleSessions.isEmpty()) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.no_sessions),
                        fontSize = 14.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                // Share the two collectors across the list. Each row observes only
                // its indicator, with live activity winning over a stale pause.
                val activeSessions = SessionActivityTracker.activeSessions.collectAsState()
                val badges = SessionBadgeStore.byId.collectAsState()
                // weight(1f) is required: a bare LazyColumn inside the Column
                // would measure against the sheet's full maxHeight and push
                // the footer off-screen.
                LazyColumn(modifier = Modifier.weight(1f)) {
                    grouped.forEach { (period, group) ->
                        item(key = "header-${period.name}") {
                            DrawerSectionHeader(period)
                        }
                        items(group, key = { it.id }) { session ->
                            // [fix/drawer-row-slim] showTime only in the Today
                            // section (other section headers already carry the
                            // date) and showPin only in the Pinned section
                            // (the section header marks pinned state; the icon
                            // is the unpin entry).
                            //
                            // [feat/drawer-context-menu] The long-press menu is
                            // a compact DropdownMenu anchored to the pressed
                            // row, mirroring rikkahub ConversationList:
                            // per-row local open state (no hoisted
                            // menuTarget), items with leading icons, tapping
                            // outside dismisses — no cancel button, no title
                            // (the anchored row IS the context). Delete still
                            // routes through the confirm dialog (deleteTarget).
                            // Regenerate shows only on the current session's
                            // row: the ChatViewModel regenerates the CURRENT
                            // session's title, so wiring it for other rows
                            // would rewrite the wrong session.
                            val id = session.id
                            val indicator by remember(id, activeSessions, badges) {
                                derivedStateOf {
                                    sessionStatusIndicator(
                                        isRunning = id in activeSessions.value,
                                        isPaused = badges.value[id]?.firstOrNull() ==
                                            SessionBadgeStore.SessionBadgeState.PAUSED,
                                    )
                                }
                            }
                            var menuOpen by remember { mutableStateOf(false) }
                            Box {
                                DrawerSessionRow(
                                    indicator = indicator,
                                    session = session,
                                    selected = session.id == currentSessionId,
                                    onClick = { onSessionClick(session.id) },
                                    onLongClick = { menuOpen = true },
                                    showTime = period == DatePeriod.TODAY,
                                    showPin = period == DatePeriod.PINNED,
                                    onTogglePin = { onPinSession(session.id) },
                                )
                                if (menuOpen) {
                                    DropdownMenu(
                                        expanded = menuOpen,
                                        onDismissRequest = { menuOpen = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = stringResource(
                                                        if (session.pinnedAt != null) R.string.sessionlist_unpin
                                                        else R.string.sessionlist_pin,
                                                    ),
                                                )
                                            },
                                            onClick = {
                                                menuOpen = false
                                                onPinSession(session.id)
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = if (session.pinnedAt != null) Icons.Outlined.PushPin
                                                    else Icons.Filled.PushPin,
                                                    contentDescription = null,
                                                )
                                            },
                                        )
                                        if (session.id == currentSessionId) {
                                            DropdownMenuItem(
                                                text = {
                                                    Text(text = stringResource(R.string.sessionlist_regenerate_title))
                                                },
                                                onClick = {
                                                    menuOpen = false
                                                    onRegenerateTitle(session.id)
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        imageVector = Icons.Filled.Refresh,
                                                        contentDescription = null,
                                                    )
                                                },
                                            )
                                        }
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = stringResource(R.string.delete),
                                                    color = MaterialTheme.colorScheme.error,
                                                )
                                            },
                                            onClick = {
                                                menuOpen = false
                                                deleteTarget = session
                                            },
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = Icons.Filled.Delete,
                                                    contentDescription = null,
                                                    tint = MaterialTheme.colorScheme.error,
                                                )
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item { Spacer(modifier = Modifier.height(8.dp)) }
                }
            }

            // Footer: a configurable action bar rendered from the resolved pin
            // order, filtered by availability (Skills / MCPs / Memory only show
            // when their backing repository is present). FlowRow right-aligned
            // lets the icons wrap naturally when the user pins many actions,
            // while keeping the standard IconButton touch target. Empty list
            // (nothing pinned) hides the footer entirely — divider + bar both
            // gone — so the history list fills the drawer.
            if (footerActions.isNotEmpty()) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 12.dp),
                    thickness = 0.5.dp,
                    color = MaterialTheme.colorScheme.outlineVariant,
                )
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalArrangement = Arrangement.Center,
                ) {
                    footerActions.forEach { spec ->
                        val isToggle = spec.key in actionStates
                        val active = actionStates[spec.key] == true
                        val stateLabel = if (isToggle) {
                            stringResource(if (active) R.string.common_on else R.string.common_off)
                        } else {
                            null
                        }
                        IconButton(
                            onClick = { onAction(spec.key) },
                            modifier = if (stateLabel != null) {
                                Modifier.semantics { stateDescription = stateLabel }
                            } else {
                                Modifier
                            },
                        ) {
                            Icon(
                                imageVector = spec.icon,
                                contentDescription = stringResource(spec.titleRes),
                                tint = if (active) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    deleteTarget?.let { target ->
        MinisAlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = stringResource(R.string.sessionlist_delete_one_title),
            text = stringResource(R.string.sessionlist_delete_message),
            confirmText = stringResource(R.string.delete),
            isDestructive = true,
            onConfirm = {
                val id = target.id
                deleteTarget = null
                // deletion is a fire-and-forget DB write mirroring
                // SessionListViewModel.deleteSession (row + messages gone,
                // VM store released, badges cleared).
                deleteSessionAndCleanup(chatRepository, id)
                // If the user just deleted the chat they're viewing, drop back
                // to a fresh draft so the screen isn't showing a dead session.
                if (id == currentSessionId) onNewChat()
            },
        )
    }

    // [feat/drawer-context-menu] The long-press context menu moved to a
    // compact DropdownMenu anchored at each row (see the items loop above) —
    // the old full AlertDialog (title + option rows + redundant cancel) is
    // gone: menu items are natively full-row tappable and tapping outside
    // dismisses.
}

/** Only the launch buttons depend on visibility, so open sheets stay usable. */
@Composable
internal fun HistoryDrawerHeader(
    tasksVisible: Boolean,
    searchVisible: Boolean,
    onTasks: () -> Unit,
    onSearch: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 4.dp)
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.app_name),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (tasksVisible) {
            IconButton(onClick = onTasks, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Default.Checklist,
                    contentDescription = stringResource(R.string.task_list_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (searchVisible) {
            IconButton(onClick = onSearch, modifier = Modifier.size(48.dp)) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = stringResource(R.string.message_search_title),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * Delete a session and release its resources. Mirrors
 * SessionListViewModel.deleteSession so drawer deletions behave identically to
 * list deletions (row + messages gone, VM store released, badges cleared).
 */
private val drawerIoScope =
    kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO,
    )

private const val TAG = "ChatHistoryDrawer"

private fun deleteSessionAndCleanup(chatRepository: ChatRepository, id: String) {
    drawerIoScope.launch {
        // [dv27-B4 / deep-audit-1047 B-06] The sequence lives in
        // `sessionDeletePlan()` (release → delete → clear) and is executed, not
        // re-stated here. Releasing FIRST kills the producer before the tree it
        // produces into is removed: the resident ChatViewModel's streamJob and
        // its BrowserTabPool otherwise keep writing `minis-sessions/<id>/…` /
        // `browser_tabs/<id>.json` back into the just-deleted directory, and
        // the cancelled stream's own `finally` re-publishes an overlay excerpt
        // / badge AFTER the clear below — a deleted session that lights up
        // again. ChatMutationMethods.delete (headless entry) cancels first for
        // the exact same reason.
        //
        // [fix/audit-0917-b9] The cleanup stays UNCONDITIONAL: any throw from a
        // step (IO error, row already gone) is logged and the finally replays
        // the two idempotent steps, so the VM and the badge are still cleared
        // for a session that no longer exists. ChatViewModelStore.release
        // touches Compose state and must run on Main — hop back like
        // ChatViewModel.deleteSession does.
        try {
            for (step in sessionDeletePlan()) {
                when (step) {
                    SessionDeleteStep.RELEASE_VIEW_MODEL ->
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            ChatViewModelStore.release(id)
                        }
                    SessionDeleteStep.DELETE_ROW ->
                        chatRepository.deleteSession(id)
                    SessionDeleteStep.CLEAR_BADGE ->
                        com.rikkaminis.app.service.SessionBadgeStore.clear(id)
                }
            }
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "deleteSession($id) failed — releasing resources anyway", t)
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                ChatViewModelStore.release(id)
            }
            com.rikkaminis.app.service.SessionBadgeStore.clear(id)
        }
        // [deep-audit-1048 B-05] `deleteSession` reclaims the session's on-disk
        // tree (minis-sessions/<id>: workspace / attachments / offloads /
        // browser) and the Storage page caches a process-lifetime snapshot that
        // sizes exactly those directories — so without this the deleted
        // session's bytes stayed in the totals for the life of the process.
        // Unconditional on purpose: the reclamation can be partial (read-only
        // mount, IO error) and the cached numbers are stale either way.
        com.rikkaminis.app.ui.settings.invalidateStorageSnapshot()
    }
}

@Composable
private fun DrawerSectionHeader(period: DatePeriod) {
    val title = when (period) {
        DatePeriod.PINNED -> stringResource(R.string.sessionlist_section_pinned)
        DatePeriod.TODAY -> stringResource(R.string.sessionlist_section_today)
        DatePeriod.YESTERDAY -> stringResource(R.string.sessionlist_section_yesterday)
        DatePeriod.THIS_WEEK -> stringResource(R.string.sessionlist_section_this_week)
        DatePeriod.THIS_MONTH -> stringResource(R.string.sessionlist_section_this_month)
        DatePeriod.EARLIER -> stringResource(R.string.sessionlist_section_earlier)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .semantics { heading() }
            .padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 6.dp),
    ) {
        if (period == DatePeriod.PINNED) {
            Icon(
                imageVector = Icons.Default.PushPin,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DrawerSessionRow(
    indicator: SessionStatusIndicator,
    session: ChatSessionEntity,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    showTime: Boolean,
    showPin: Boolean,
    onTogglePin: () -> Unit,
) {
    val style = remember(session.category) { categoryStyle(session.category) }
    val ctx = LocalContext.current
    val timeText = remember(session.updatedAt, ctx) { relativeDate(ctx, session.updatedAt) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .clip(MaterialTheme.shapes.medium)
            .semantics { this.selected = selected }
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer
                else androidx.compose.ui.graphics.Color.Transparent,
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // [fix/drawer-row-slim] The 34dp category-icon circle is gone: the
        // category style is already visible on the chat screen's sticky title
        // pill, so the circle was decorative here. The status markers it used
        // to carry move to a conditional leading indicator rendered ONLY when
        // active/paused — idle rows (the vast majority) have zero leading
        // footprint, while active/paused sessions become MORE visible than
        // they were as a corner overlay on the circle.
        // [gpt62-chat-state S1] The indicator is decided ABOVE (Running >
        // Paused > None) and rendered HERE, where the old
        // `if (badgePaused) … else if (isActive)` shape lived. Same slot, same
        // 8dp/12dp footprint — only the precedence changed, because the two
        // inputs come from different sources and are not mutually exclusive as
        // the old comment claimed.
        when (indicator) {
            SessionStatusIndicator.PAUSED -> Icon(
                imageVector = Icons.Filled.Pause,
                contentDescription = stringResource(R.string.sessionlist_badge_paused),
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.size(12.dp),
            )
            SessionStatusIndicator.RUNNING -> Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(style.color, CircleShape),
            )
            SessionStatusIndicator.NONE -> Unit
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = session.title ?: stringResource(R.string.chat_menu_new_chat),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // [fix/row-height-jump] Always render the preview line so every row
            // keeps the same two-line height. It used to be skipped whenever
            // lastMessage was empty/blank — exactly the state of a session whose
            // turn is still running (its assistant row is not durable yet) — and
            // then reappeared the moment a tool call pushed a live preview
            // ([T-android-session-last-message-live-tool-call]). Every tool
            // dispatch therefore flipped the row between one and two lines and
            // shifted the whole list. A blank preview renders a space, which
            // keeps the same line box.
            // ponytail: 空预览用空格占位，不新增文案键 | 天花板: 行高恒定但空行
            // 无信息量 | 升级触发: 产品要求空预览显示「正在处理…」类提示（需新 i18n 键）
            Text(
                // [T-think-tag-orphan-close] The preview column keeps its own
                // copy of the assistant text, written before the scanner
                // dropped orphan closers — clean it here too (same rule as the
                // transcript; see stripOrphanThinkClosers).
                text = session.lastMessage?.let { stripOrphanThinkClosers(it) }
                    ?.takeIf { it.isNotBlank() } ?: " ",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // [fix/drawer-row-slim] Relative time only in the Today section: in
        // every other section the header itself already carries the date
        // (Yesterday / This Week / This Month / Earlier), so the per-row label
        // repeated it verbatim.
        if (showTime) {
            Text(
                text = timeText,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        // [fix/drawer-row-slim] Pin toggle only in the Pinned section (the
        // section header already marks pinned state; the icon is the unpin
        // entry). Unpinned rows reach pin/unpin through the long-press menu.
        if (showPin) {
            IconButton(
                onClick = onTogglePin,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    imageVector = Icons.Filled.PushPin,
                    contentDescription = stringResource(R.string.sessionlist_unpin),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

/**
 * [dv24-b3] Which `sessions` rows the history drawer renders.
 *
 * Three independent reasons a row has content worth showing, in the order the
 * user would recognise them:
 *  - pinned: an explicit "keep this at hand" from the user;
 *  - has messages: the ordinary case;
 *  - has a preview: the body exists even though no `messages` row does yet
 *    (a promoted draft — see `promoteDraftIfNeeded` — or a turn whose first
 *    assistant row is not durable, `T-android-session-last-message-live-tool-call`).
 *
 * A row with none of the three is a ghost: the empty chat the user abandoned,
 * or one materialised by a `/memory` / `/thinking` toggle. Those stay hidden —
 * that is the `P0-1-drawer-title-visibility` contract, and it is why the
 * preview term tests BLANKNESS rather than merely "the column is non-null": a
 * whitespace-only preview carries no content either, and `isNullOrBlank` keeps
 * such a legacy row in the ghost bucket.
 *
 * Pure on purpose: the drawer is a @Composable (not JVM-testable), so the
 * decision lives here where `PromoteDraftVisibilityTest` can pin all four
 * cases — including the two ghost-row regressions.
 */
internal fun isDrawerRowVisible(
    pinnedAt: Long?,
    hasMessages: Boolean,
    lastMessage: String?,
): Boolean = pinnedAt != null || hasMessages || !lastMessage.isNullOrBlank()
