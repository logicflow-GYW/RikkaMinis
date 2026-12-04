package com.rikkaminis.app.ui.settings

import androidx.activity.compose.BackHandler

import com.rikkaminis.app.R
import com.rikkaminis.app.ui.components.MinisMenu
import com.rikkaminis.app.ui.components.MinisTextButton

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.rikkaminis.app.data.repository.MemoryRepository
import com.rikkaminis.app.ui.components.EditWindow
import com.rikkaminis.app.ui.components.MEMORY_EDIT_WINDOW_MARGIN_CHUNKS
import com.rikkaminis.app.ui.components.MemoryFileEditorContent
import com.rikkaminis.app.ui.components.MemoryFileViewerContent
import com.rikkaminis.app.ui.components.buildEditWindow
import com.rikkaminis.app.ui.components.chunkText
import com.rikkaminis.app.ui.components.spliceEditWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * [FIX-6 / F-224] Reserved file name that lives in the memory directory but is
 * NOT a user-manageable daily log. Mirrors the filter in
 * `MemoryRepository.listAllFiles()` (the data-layer owner of the same rule) —
 * this copy is the UI-side guard so a future listing change can't silently
 * re-arm the delete button on the user's persona file.
 */
private const val SOUL_FILE_NAME = com.rikkaminis.app.agent.SoulStore.FILE_NAME

/**
 * Settings-level memory file management.
 * Lists GLOBAL.md + daily logs in grouped card style.
 * Tapping a file navigates to a full-page viewer (read-only by default,
 * with an Edit action to switch into the text editor).
 * GLOBAL.md cannot be deleted.
 * Mirrors iOS MemoryManagementView.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryManagementScreen(
    memoryRepository: MemoryRepository,
    onBack: () -> Unit,
    onFileClick: (fileName: String, isGlobal: Boolean) -> Unit = { _, _ -> },
) {
    var files by remember { mutableStateOf<List<MemoryRepository.MemoryFileInfo>>(emptyList()) }
    var deleteFileName by remember { mutableStateOf<String?>(null) }
    // [Mem-list] File list "View more": files are fully listed but when there
    // are many (daily logs accrete one file/day), cap the visible rows and let
    // the user expand — prevents the section growing unboundedly tall.
    var showAllFiles by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    // [T-memory-global-toggle-settings-ui-android] Global default for
    // newly-created sessions. Stored separately from per-session
    // memoryEnabled (which lives in the sessions DB row) so toggling
    // here never retroactively rewrites existing chats. Read once on
    // entry; the Switch's onCheckedChange writes back synchronously
    // and updates the local state mirror.
    var globalMemoryOn by remember {
        mutableStateOf(com.rikkaminis.app.data.MemoryGlobalPrefs.isGlobalEnabled(context))
    }

    // [FIX-6 / F-241] Re-read the snapshot when `memory.global.enabled` is
    // written OUTSIDE this screen — `minis-config set memory.enabled …`
    // (ConfigBuiltins registers the same prefs+key) or a backup-restore.
    // Without it the Switch keeps rendering the value captured at open time.
    DisposableEffect(context) {
        // Literals rather than MemoryGlobalPrefs.PREFS / .KEY_GLOBAL_ENABLED
        // because both are private and that file is outside this batch's
        // ownership (see FIX-6 REPORT.md — flagging it as the single-source
        // follow-up). ConfigBuiltins already spells the same pair literally in
        // its registerMemory(), so this matches the existing convention.
        val prefs = context.applicationContext.getSharedPreferences(
            "minis_memory_prefs",
            android.content.Context.MODE_PRIVATE,
        )
        val listener =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key == "memory.global.enabled") {
                    globalMemoryOn = com.rikkaminis.app.data.MemoryGlobalPrefs.isGlobalEnabled(context)
                }
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val scope = rememberCoroutineScope()

    // [deep-audit-1023 ISSUE-07] listAllFiles()/deleteFile() are plain blocking
    // file IO (MemoryRepository has no suspend surface), and they used to run on
    // the composition thread here — with 76+ daily logs this reads every file's
    // first line inside the frame. Same rule now applies to the delete path below.
    LaunchedEffect(Unit) {
        files = withContext(Dispatchers.IO) { memoryRepository.listAllFiles() }
    }

    // top-level page: rely on system back gesture / bottom nav (no back arrow)
    SettingsScaffold(title = stringResource(R.string.memory_title), onBack = null) {
        // Always-visible global toggle — sits above the file list so the
        // user finds it whether or not any memory files exist yet.
        SettingsSection(
            header = stringResource(R.string.settings_memory_global_header),
            footer = stringResource(R.string.settings_memory_global_footer),
        ) {
            SettingsSwitchRow(
                title = stringResource(R.string.settings_memory_global_enabled_title),
                subtitle = stringResource(R.string.settings_memory_global_enabled_subtitle),
                checked = globalMemoryOn,
                onCheckedChange = { newValue ->
                    globalMemoryOn = newValue
                    com.rikkaminis.app.data.MemoryGlobalPrefs.setGlobalEnabled(context, newValue)
                },
                showDivider = false,
            )
        }

        // [maintenance-ux-1203] Automatic maintenance sits BETWEEN the global
        // toggle and the file list: it is a setting about the whole memory
        // system (like the toggle), not a property of one file. It used to live
        // below the list, where a 20-row file table pushed the consent switch
        // off screen — the user had to scroll past their own logs to find the
        // one switch that decides whether those logs leave the device.
        MemoryMaintenanceSection(memoryRepository = memoryRepository)

        Spacer(modifier = Modifier.height(16.dp))

        if (files.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(stringResource(R.string.memory_empty_title), style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    stringResource(R.string.memory_empty_description),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            SettingsSection(
                header = stringResource(R.string.memory_section_files),
                footer = stringResource(R.string.memory_section_footer),
            ) {
                // [Mem-list] Cap visible file rows at 20 to keep the section from
                // growing unboundedly tall as daily logs accrete; a "View more"
                // button discloses the full list.
                val fileCap = 20
                val visibleFiles = if (showAllFiles) files else files.take(fileCap)
                visibleFiles.forEachIndexed { index, file ->
                    MemoryFileRow(
                        file = file,
                        onClick = { onFileClick(file.name, file.isGlobal) },
                        // [FIX-6 / F-224] SOUL.md lives in this same directory
                        // (SoulStore.fileLocation) but is NOT a daily log: it
                        // holds the user's persona, and deleting it makes
                        // SoulStore.ensureExists re-seed DEFAULT_CONTENT on the
                        // next launch — a silent reset with no undo. The
                        // repository now excludes it from listAllFiles() too;
                        // this is the belt-and-braces guard on the UI side.
                        onDelete = if (!file.isGlobal && file.name != SOUL_FILE_NAME) {
                            { deleteFileName = file.name }
                        } else {
                            null
                        },
                    )
                    if (index < visibleFiles.size - 1) {
                        HorizontalDivider(
                            modifier = Modifier.padding(start = 16.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                    }
                }
                if (files.size > fileCap) {
                    TextButton(
                        onClick = { showAllFiles = !showAllFiles },
                        modifier = Modifier.padding(start = 8.dp),
                    ) {
                        Text(
                            stringResource(
                                if (showAllFiles) R.string.memory_section_view_less
                                else R.string.memory_section_view_more
                            )
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(16.dp))
        }

        Spacer(modifier = Modifier.height(16.dp))
    }

    // Delete confirmation
    if (deleteFileName != null) {
        AlertDialog(
            onDismissRequest = { deleteFileName = null },
            title = { Text(stringResource(R.string.memory_delete_confirm_title, deleteFileName!!)) },
            text = { Text(stringResource(R.string.memory_delete_confirm_text)) },
            confirmButton = {
                MinisTextButton(onClick = {
                    // [deep-audit-1023 ISSUE-07] Two defects in one block: the
                    // confirm used to run blocking delete + full re-list on the
                    // main thread, and — because `deleteFileName` was only
                    // cleared after the IO finished — a second tap re-entered
                    // the same delete. Clear the dialog state first, then do the
                    // IO on Dispatchers.IO and publish the refreshed list back
                    // on the composition thread (scope is tied to this screen,
                    // so leaving the screen cancels the pending work).
                    val name = deleteFileName
                    deleteFileName = null
                    if (name != null) {
                        scope.launch {
                            val refreshed = withContext(Dispatchers.IO) {
                                memoryRepository.deleteFile(name)
                                memoryRepository.listAllFiles()
                            }
                            files = refreshed
                        }
                    }
                }) {
                    Text(stringResource(R.string.common_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                MinisTextButton(onClick = { deleteFileName = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }


}

@Composable
private fun MemoryFileRow(
    file: MemoryRepository.MemoryFileInfo,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        file.name,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (file.fileSize.isNotBlank()) {
                        Text(
                            file.fileSize,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        )
                    }
                }
                Text(
                    file.modifiedDate,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (file.preview.isNotBlank()) {
                Text(
                    file.preview,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        // [gpt62-memory-1204 / ADD-memory-ui] No `>` here any more: the row
        // opens a file, it does not navigate to a child screen, and with an
        // action control on the same edge a chevron read as "> ⋮" — two
        // trailing marks, one of them lying. The affordance for "this opens"
        // is the row's own tap plus the file name; the trailing slot belongs to
        // the actions menu alone.
        //
        // [deep-audit-1023 ISSUE-07] `onDelete` was a parameter this row never
        // consumed: the caller builds a real callback for every non-global,
        // non-SOUL file and the screen has a full delete confirmation dialog,
        // but nothing rendered a handle for it — the daily-log delete feature
        // was 100% unreachable. `null` still means "not deletable"
        // (GLOBAL.md / SOUL.md), so the data-layer and UI-layer protections
        // keep their exact shape: NO menu is rendered at all, not an empty one.
        //
        // [gpt62-memory-1204] The handle is now the SAME affordance as the
        // model-member rows (MoreVert + MinisMenu + one destructive
        // DropdownMenuItem), not a bare trash icon: a destructive action
        // directly under the finger, one slip from opening the file, is the
        // pattern the rest of this app already replaced.
        if (onDelete != null) {
            var showMenu by remember(file.name) { mutableStateOf(false) }
            Box {
                IconButton(onClick = { showMenu = true }) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.memory_file_more_options),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
                MinisMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(R.string.common_delete),
                                color = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            // Close FIRST, then hand off to the existing
                            // confirmation flow: the dialog must not open on
                            // top of a still-expanded menu, and cancelling the
                            // dialog must leave nothing behind.
                            showMenu = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}


/**
 * Full-page memory file viewer/editor, matching iOS MemoryFileEditView.
 * Monospaced text.
 *
 * [T-android-memory-file-jank] Opens READ-ONLY by default; the user taps Edit
 * to switch to the text field. This is the fix for the reported jank: memory
 * files grow past 200KB, and the editor path handed the whole string to one
 * text field, which Compose re-measures in full on every scroll frame
 * (measured: 60KB -> 26ms/frame, 110KB -> 200ms/frame with the rendered-frame
 * count collapsing ~6x). The read-only path renders a virtualized LazyColumn
 * ([MemoryFileViewerContent]) so cost is O(viewport) instead of O(file).
 *
 * Opening read-only is also the honest default for these files: GLOBAL.md is
 * read-mostly, and daily logs are written by the agent, so "browse then
 * optionally edit" matches how the file is actually used.
 *
 * [T-global-memory-save-always-visible] Once editing, the Save button stays
 * ALWAYS visible. Previously Save was gated on a `hasChanges` flag that only
 * flipped true inside the field's onValueChange. Programmatic content changes
 * (paste, IME commit, state restore) don't always route through onValueChange,
 * so Save could fail to appear after a paste until the user typed another key
 * — the exact symptom reported on iOS/macOS (XIN msg 41384). Keeping Save
 * permanently visible removes the dependency entirely; saveFile is idempotent
 * so a no-op Save on unchanged content is harmless.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryFileEditScreen(
    fileName: String,
    isGlobal: Boolean,
    memoryRepository: MemoryRepository,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    // [fix-memory-editor-windowed-edit] Windowed editing on 200KB+ files:
    // fullBase is the file text captured at entry (source of truth for the
    // read-only viewer AND for splice-back); the editor state only holds the
    // chunk window built at Edit tap from the viewer's visible range, so text
    // layout stays O(window) instead of O(file).
    //
    // [deep-audit-1029 ISSUE-03 裂口 A] The read used to run inside this
    // `remember { }` — i.e. on the composition thread of the first frame, and
    // this screen exists precisely for 200KB+ files. MemoryRepository has no
    // suspend surface, so the blocking `readFile()` now rides a
    // `withContext(Dispatchers.IO)` inside a `LaunchedEffect(fileName)` (which
    // also re-reads on file switch, matching the old `remember(fileName)` key).
    var fullBase by remember(fileName) { mutableStateOf("") }
    // [deep-audit-1029 ISSUE-03] With the read now async, `fullBase` is "" for
    // the first frame(s). Without a gate, a tap on Edit before the read lands
    // would open the editor against the empty base and a Save would splice the
    // user's keystrokes into "" and overwrite the real file. Deliberately a
    // single flag (no state machine): it only disables the Edit action until
    // the load completes; the viewer already renders "" harmlessly.
    var isLoaded by remember(fileName) { mutableStateOf(false) }
    LaunchedEffect(fileName) {
        fullBase = withContext(Dispatchers.IO) { memoryRepository.readFile(fileName) }
        isLoaded = true
    }
    val chunks = remember(fullBase) { chunkText(fullBase) }
    val listState = remember(fileName) { LazyListState() }
    val state = remember(fileName) { TextFieldState() }
    var editWindow by remember(fileName) { mutableStateOf<EditWindow?>(null) }
    var saveError by remember { mutableStateOf<String?>(null) }
    // [T-android-memory-file-jank] false = virtualized read-only viewer.
    var isEditing by remember(fileName) { mutableStateOf(false) }
    val context = LocalContext.current
    // [deep-audit-1029 ISSUE-03] Save runs through this scope so the blocking
    // saveFile() can be moved to Dispatchers.IO while the Toast / state writes
    // stay on the composition (Main) dispatcher. Tied to the screen, so
    // leaving cancels any in-flight write.
    val scope = rememberCoroutineScope()
    // [T-memory-save-toast-feedback] Confirm Save actually committed by
    // flashing a toast — previously the Save tap silently closed nothing,
    // showed no state change, and the user had no signal that the edit
    // landed (user-reported confusion). Reuses the existing
    // memory_save_toast string already wired for the per-chat memory
    // detail editor's SavedToast so the wording stays consistent.
    val savedToastText = stringResource(R.string.memory_save_toast)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(fileName) },
                actions = {
                    // [T-android-memory-file-jank] Edit <-> Save swap. In
                    // read-only mode we show the pencil; while editing we show
                    // Save (always visible — see the KDoc note above).
                    if (!isEditing) {
                        // [deep-audit-1029 ISSUE-03] Gated on the async read:
                        // the edit window is built from `fullBase`/`chunks`, so
                        // entering before the load would edit an empty base.
                        IconButton(enabled = isLoaded, onClick = {
                            // [fix-memory-editor-windowed-edit] Window = the
                            // chunks the user was looking at ± margin
                            // (clamped inside buildEditWindow). The editor
                            // holds only the window, so text layout stays
                            // O(window) on files that grow past 200KB.
                            val visible = listState.layoutInfo.visibleItemsInfo
                            val first = visible.firstOrNull()?.index ?: 0
                            val last = (visible.lastOrNull()?.index ?: first) +
                                MEMORY_EDIT_WINDOW_MARGIN_CHUNKS
                            editWindow = buildEditWindow(
                                chunks,
                                first - MEMORY_EDIT_WINDOW_MARGIN_CHUNKS,
                                last,
                            )
                            state.edit { replace(0, length, editWindow?.text ?: fullBase) }
                            isEditing = true
                        }) {
                            Icon(
                                Icons.Default.Edit,
                                contentDescription = stringResource(R.string.memory_action_edit),
                            )
                        }
                    } else {
                        // [T-global-memory-save-always-visible] Always render Save —
                        // no hasChanges gate (see KDoc above).
                        MinisTextButton(onClick = {
                            // [deep-audit-1029 ISSUE-03 裂口 A] saveFile() is
                            // blocking file IO on a screen built for 200KB+
                            // files; it used to run on the click thread. The
                            // splice + write now ride Dispatchers.IO, while the
                            // Toast / state writes stay on the composition
                            // thread (scope is Main-dispatched) so the visible
                            // sequence is unchanged.
                            //
                            // [deep-audit-1029 ISSUE-03 裂口 B] A SOUL.md write
                            // through this raw saveFile() bypasses
                            // SoulStore.save(), so refresh the cache here —
                            // exactly like the twin chat memory sheet does —
                            // otherwise cachedMetadata / writeVersion stay on
                            // the pre-edit values for the chat header and the
                            // Settings → Soul editors.
                            val newText = state.text.toString()
                            val window = editWindow
                            val base = fullBase
                            scope.launch {
                                try {
                                    // [fix-memory-editor-windowed-edit] Splice
                                    // the edited window back into the full file
                                    // (byte-exact, offsets captured at edit
                                    // entry), then refresh the viewer's source.
                                    val full = window
                                        ?.let {
                                            spliceEditWindow(base, it.startOffset, it.endOffset, newText)
                                        }
                                        ?: newText
                                    withContext(Dispatchers.IO) {
                                        memoryRepository.saveFile(fileName, full)
                                        if (fileName == SOUL_FILE_NAME) {
                                            com.rikkaminis.app.agent.SoulStore.refreshCache(context)
                                        }
                                    }
                                    fullBase = full
                                    saveError = null
                                    android.widget.Toast.makeText(
                                        context,
                                        savedToastText,
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                    isEditing = false
                                } catch (e: Exception) {
                                    saveError = e.message
                                }
                            }
                        }) {
                            Text(stringResource(R.string.common_save))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                // [T-android-ime-occlusion-0920] Bare Scaffold does NOT consume
                // WindowInsets.ime (contentWindowInsets = systemBars only), and
                // edge-to-edge + adjustResize no longer resizes the window for
                // the keyboard. Without this the full-height BasicTextField's
                // own "scroll caret into view" logic scrolls the caret behind
                // the IME. Host-layer fix — do NOT push this into the leaf
                // editor (it would double up inside ModalBottomSheet).
                .imePadding()
                .padding(horizontal = 16.dp),
        ) {
            Spacer(modifier = Modifier.height(8.dp))

            // [T-android-memory-file-jank] Read-only mode renders the
            // virtualized viewer (hoisted list state feeds the edit window);
            // edit mode keeps the shared monospace editor holding the window.
            // The IME padding above stays on the host Column so the caret
            // scroll-into-view inside the editor behaves as before.
            if (isEditing) {
                // [P3-shared-editor] Shared monospace editor, also used by
                // SessionMemorySheet auto-file detail.
                MemoryFileEditorContent(
                    state = state,
                    errorMessage = saveError,
                    modifier = Modifier.weight(1f),
                )
            } else {
                // No emptyText here: an empty-state label would flash "Empty"
                // on every open of a non-empty file.
                MemoryFileViewerContent(
                    text = fullBase,
                    listState = listState,
                    modifier = Modifier.weight(1f),
                    // [perf/memory-chunk-once] Hand the viewer the chunks this
                    // screen already split for its edit window; without this the
                    // 200 KB–1 MB file was walked a second time on the main thread.
                    precomputedChunks = chunks,
                )
            }

            // Footer text
            if (isGlobal) {
                Text(
                    stringResource(R.string.memory_global_footer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
    }
}

// ── [memory-maintenance-batch-1203] Automatic maintenance section ─────────

/**
 * Consent, model choice and status for the automatic daily-log maintenance
 * loop.
 *
 * Three deliberate shapes:
 *
 *  - the AI switch is the CONSENT, so it is off by default and its subtitle
 *    says what turning it on means (memory content leaves the device for the
 *    selected provider);
 *  - the model row never offers "follow the session": a user who has not
 *    picked a maintenance model gets `Not selected`, and the loop reports
 *    `waiting-model` instead of quietly borrowing the chat or compaction model;
 *  - the status row is read from the loop's own state file, so "why is it not
 *    doing anything" has an answer on screen (accumulating / waiting for a
 *    model / backing off / budget spent) rather than only in logcat.
 */
@Composable
private fun MemoryMaintenanceSection(memoryRepository: MemoryRepository) {
    val context = LocalContext.current
    val app = context.applicationContext as? com.rikkaminis.app.MinisApp

    var aiEnabled by remember {
        mutableStateOf(com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.memoryMaintenanceAiEnabled())
    }
    var primaryId by remember {
        mutableStateOf(com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.memoryMaintenancePrimaryEntryId())
    }
    var showPicker by remember { mutableStateOf(false) }
    val status by com.rikkaminis.app.workspace.MemoryMaintenanceHost.snapshots().collectAsStateWithLifecycle()

    // Re-read when someone else writes these keys (minis-config set, a backup
    // restore). The listener is bound to a name and registered inside the
    // effect, the same shape ModelGroupsScreen uses — SharedPreferencesImpl
    // holds listeners weakly, so an inline lambda would be collected and the
    // row would keep rendering the value captured at open time.
    DisposableEffect(context) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null ||
                key == com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.KEY_MEMORY_MAINT_AI_ENABLED ||
                key == com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.KEY_MEMORY_MAINT_PRIMARY_ENTRY_ID
            ) {
                // Prime first, then read: the getters return @Volatile caches
                // and listener order between this screen and the prefs object's
                // own self-sync listener is unspecified.
                com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.prime(context.applicationContext)
                aiEnabled = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.memoryMaintenanceAiEnabled()
                primaryId = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.memoryMaintenancePrimaryEntryId()
            }
        }
        val prefs = context.applicationContext.getSharedPreferences(
            com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.PREFS,
            android.content.Context.MODE_PRIVATE,
        )
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // Choices come from the live provider config so a model added or removed in
    // this session is reflected; the loop resolves ids against the same list.
    val choices = remember(app) {
        val config = app?.providerRepository?.config?.value
        config?.modelEntries?.mapNotNull { entry ->
            val inst = config.instances.firstOrNull { it.id == entry.providerInstanceId }
                ?: return@mapNotNull null
            MaintenanceModelChoice(
                entryId = entry.id,
                displayName = entry.model.displayName,
                providerLabel = inst.label.ifEmpty { entry.model.provider },
            )
        }.orEmpty()
    }

    val known = choices.map { it.entryId }.toSet()
    val primaryChoice = choices.firstOrNull { it.entryId == primaryId }

    // [maintenance-ux-1203] One-tap default: the model the user is already
    // chatting with. Most users have exactly one configured provider, so this
    // turns "pick a maintenance model" into one tap instead of a scroll through
    // a list. It is only a SUGGESTION inside the dialog — the choice is still
    // stored explicitly, because the consent model requires the user to name
    // the destination.
    val suggested = remember(app) {
        val repo = app?.providerRepository
        if (repo == null) {
            null
        } else {
            repo.lastUsedVisibleEntry()?.let { entry ->
                val label = repo.config.value.instances
                    .firstOrNull { it.id == entry.providerInstanceId }
                    ?.label?.ifEmpty { entry.model.provider }
                    ?: entry.model.provider
                MaintenanceModelChoice(
                    entryId = entry.id,
                    displayName = entry.model.displayName,
                    providerLabel = label,
                )
            }
        }
    }

    SettingsSection(
        header = stringResource(R.string.memory_maint_header),
        footer = stringResource(R.string.memory_maint_footer),
    ) {
        SettingsSwitchRow(
            title = stringResource(R.string.memory_maint_ai_title),
            subtitle = stringResource(R.string.memory_maint_ai_subtitle),
            checked = aiEnabled,
            onCheckedChange = { on ->
                aiEnabled = on
                com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.save(
                    context, memoryMaintenanceAiEnabled = on,
                )
            },
        )
        SettingsValueRow(
            title = stringResource(R.string.memory_maint_primary_title),
            value = when {
                primaryId.isBlank() -> stringResource(R.string.memory_maint_primary_none)
                primaryChoice != null -> primaryChoice.displayName
                else -> stringResource(R.string.memory_maint_primary_missing, primaryId.take(8))
            },
            subtitle = stringResource(R.string.memory_maint_primary_subtitle),
            onClick = { showPicker = true },
            showDivider = true,
            // [gpt62-memory-1204 / ADD-memory-ui] This row opens a DIALOG; it
            // does not navigate to a child screen. The chevron said otherwise
            // and promised a page that does not exist. Row tap and the shown
            // value are untouched.
            showChevron = false,
        )
        // [maintenance-ux-1203] The fallback row is gone on purpose.
        //
        // The old UI put primary and fallbacks in ONE list where a tap meant
        // "primary", a long-press meant "toggle fallback", and a `+` icon
        // appeared on some rows only — three gestures, no labels, and the
        // dialog closed on the primary pick so adding a fallback needed a
        // second trip. Users reported it as unusable, and the payoff is small:
        // a transferable failure already retries the same batch after backoff,
        // so a fallback model only saves one wait.
        //
        // The stored fallback ids are deliberately NOT cleared — a user who
        // configured them keeps that behaviour, and the runner still walks
        // them. Only the editing surface is gone.
        SettingsValueRow(
            title = stringResource(R.string.memory_maint_status_title),
            value = maintenanceStatusLabel(status),
            onClick = null,
            showDivider = false,
        )
        // SettingsRow subtitles are capped at three lines. This existing status
        // area needs the full diagnostics, not ten lines silently ellipsized.
        Text(
            text = maintenanceStatusDetails(status),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
        )
    }

    if (showPicker) {
        MaintenanceModelPickerDialog(
            primaryId = primaryId,
            choices = choices,
            suggested = suggested?.takeIf { it.entryId != primaryId },
            stalePrimary = primaryId.isNotBlank() && primaryId !in known,
            onDismiss = { showPicker = false },
            onPickPrimary = { id ->
                primaryId = id
                com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.save(
                    context, memoryMaintenancePrimaryEntryId = id,
                )
                showPicker = false
            },
        )
    }
}

/** One pickable model entry for the maintenance picker. */
internal data class MaintenanceModelChoice(
    val entryId: String,
    val displayName: String,
    val providerLabel: String,
)

/** Status, storage health and per-source disposition remain separate. */
@Composable
private fun maintenanceStatusLabel(state: com.rikkaminis.app.workspace.MemoryMaintenanceCoordinatorSnapshot): String =
    when {
        state.maintenance.storageHealth !in setOf("valid", "missing", "write_failed") ->
            stringResource(R.string.memory_status_unknown)
        state.status == "partial" -> stringResource(R.string.memory_status_partial)
        state.status == "checked_no_rules" -> stringResource(R.string.memory_status_checked)
        state.status == "blocked" -> stringResource(R.string.memory_status_blocked)
        state.status == "published" -> stringResource(R.string.memory_maint_status_published_plain)
        state.status == "accumulating" -> stringResource(R.string.memory_maint_status_accumulating, "—")
        state.status == "running" -> stringResource(R.string.memory_maint_status_running)
        state.status == "waiting-model" -> stringResource(R.string.memory_maint_status_waiting)
        state.status == "disabled" -> stringResource(R.string.memory_maint_status_disabled)
        state.status == "backoff" -> stringResource(R.string.memory_maint_status_backoff, state.maintenance.lastError ?: "—")
        state.status == "budget-exhausted" -> stringResource(R.string.memory_maint_status_budget)
        state.status == "failed" -> stringResource(R.string.memory_maint_status_failed, state.maintenance.lastError ?: "—")
        state.status == "never" -> stringResource(R.string.memory_maint_status_never)
        else -> stringResource(R.string.memory_status_unknown)
    }

@Composable
private fun maintenanceStatusDetails(s: com.rikkaminis.app.workspace.MemoryMaintenanceCoordinatorSnapshot): String {
    val m = s.maintenance
    fun n(value: Any?): String = value?.toString() ?: "?"
    fun at(value: Long?): String = value?.let {
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it))
    } ?: "—"
    return listOf(
        stringResource(R.string.memory_status_sources, n(m.pendingCount), n(m.partialCount), n(m.blockedCount)),
        stringResource(R.string.memory_status_phase, m.phase, m.storageHealth),
        stringResource(R.string.memory_status_checked_time, at(m.lastCheckedAtMs), at(m.lastPublishAtMs)),
        stringResource(R.string.memory_status_due_time, at(m.nextDueAtMs), at(m.retryAtMs)),
        stringResource(R.string.memory_status_budget, n(s.effectiveCallsRemaining), at(s.budgetResetAtMs)),
        stringResource(R.string.memory_status_route, m.primaryEntryId?.ifBlank { "—" } ?: "?",
            n(m.fallbackCount), m.actualEntryId?.ifBlank { "—" } ?: "?"),
        stringResource(R.string.memory_status_hot, n(s.hot?.count), n(s.hot?.total), n(s.hot?.bytes), n(s.hot?.omitted)),
        stringResource(R.string.memory_status_reason, m.lastError ?: "—", s.releaseCondition),
        stringResource(R.string.memory_status_semantic_unknown),
        stringResource(R.string.memory_status_foreground_only),
    ).joinToString("\n")
}

/**
 * Picker for the maintenance primary + fallbacks.
 *
 * Primary is a single choice with an explicit "do not maintain automatically"
 * row (which clears the id rather than picking some default).
 *
 * [maintenance-ux-1203] One list, one gesture: tap = choose. The previous
 * version overloaded a row with tap (primary) / long-press (fallback) / a `+`
 * icon that appeared on some rows only, and it closed on the primary pick so
 * adding a fallback needed a second trip. Fallback editing is gone (the stored
 * ids still apply); what replaced it is a one-tap suggestion at the top — the
 * model the user is already chatting with — so the common case is one tap.
 */
@Composable
private fun MaintenanceModelPickerDialog(
    primaryId: String,
    choices: List<MaintenanceModelChoice>,
    suggested: MaintenanceModelChoice?,
    stalePrimary: Boolean,
    onDismiss: () -> Unit,
    onPickPrimary: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = if (query.isBlank()) {
        choices
    } else {
        choices.filter {
            it.displayName.contains(query, ignoreCase = true) ||
                it.providerLabel.contains(query, ignoreCase = true)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.memory_maint_dialog_title)) },
        text = {
            Column {
                androidx.compose.material3.OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.memory_maint_dialog_search)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                androidx.compose.foundation.lazy.LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                ) {
                    if (suggested != null && query.isBlank()) {
                        item(key = "suggested") {
                            PickerRow(
                                title = stringResource(
                                    R.string.memory_maint_dialog_use_chat_model,
                                    suggested.displayName,
                                ),
                                subtitle = suggested.providerLabel,
                                trailing = "",
                                onClick = { onPickPrimary(suggested.entryId) },
                            )
                        }
                    }
                    item(key = "clear") {
                        PickerRow(
                            title = stringResource(R.string.memory_maint_dialog_clear),
                            subtitle = stringResource(R.string.memory_maint_dialog_clear_subtitle),
                            trailing = if (primaryId.isBlank()) "✓" else "",
                            onClick = { onPickPrimary("") },
                        )
                    }
                    if (stalePrimary) {
                        item(key = "stale") {
                            PickerRow(
                                title = stringResource(R.string.memory_maint_primary_missing, primaryId.take(8)),
                                subtitle = null,
                                trailing = "✓",
                                onClick = { onPickPrimary(primaryId) },
                            )
                        }
                    }
                    items(filtered.size) { index ->
                        val choice = filtered[index]
                        PickerRow(
                            title = choice.displayName,
                            subtitle = choice.providerLabel,
                            trailing = if (choice.entryId == primaryId) "✓" else "",
                            onClick = { onPickPrimary(choice.entryId) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

/**
 * One row of the maintenance picker.
 *
 * Single tap = choose this model. That is the whole interaction: the previous
 * version overloaded the same row with a tap (primary), a long-press (toggle
 * fallback) and a `+` icon that only appeared on some rows, so a user could not
 * tell what a tap would do until they tried it.
 */
@Composable
private fun PickerRow(
    title: String,
    subtitle: String?,
    trailing: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (trailing.isNotEmpty()) {
            Text(trailing, style = MaterialTheme.typography.bodyLarge)
        }
    }
}
