package com.rikkaminis.app.ui.settings

import androidx.activity.compose.BackHandler

import com.rikkaminis.app.R
import com.rikkaminis.app.ui.components.MinisMenu
import com.rikkaminis.app.ui.components.MinisTextButton
import com.rikkaminis.app.ui.components.SettingsModelChoice
import com.rikkaminis.app.ui.components.SettingsModelPickerDialog
import com.rikkaminis.app.ui.components.SettingsModelPickerRow
import com.rikkaminis.app.ui.components.settingsModelIdentity
import com.rikkaminis.app.ui.settings.maintenanceDiagnosticTextRes
import com.rikkaminis.app.ui.settings.maintenanceReleaseTextRes

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.collectAsState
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
    // Local disclosure only: reopening this screen starts collapsed; it never
    // schedules maintenance, mutates consent or consumes a provider call.
    var statusExpanded by remember { mutableStateOf(false) }
    var fallbackIds by remember {
        mutableStateOf(com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.memoryMaintenanceFallbackEntryIds())
    }
    val config = app?.providerRepository?.config?.collectAsState()?.value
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
                key == com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.KEY_MEMORY_MAINT_PRIMARY_ENTRY_ID ||
                key == com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.KEY_MEMORY_MAINT_FALLBACK_IDS
            ) {
                // Prime first, then read: the getters return @Volatile caches
                // and listener order between this screen and the prefs object's
                // own self-sync listener is unspecified.
                com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.prime(context.applicationContext)
                aiEnabled = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.memoryMaintenanceAiEnabled()
                primaryId = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.memoryMaintenancePrimaryEntryId()
                fallbackIds = com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.memoryMaintenanceFallbackEntryIds()
            }
        }
        val prefs = context.applicationContext.getSharedPreferences(
            com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.PREFS,
            android.content.Context.MODE_PRIVATE,
        )
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    // Both settings pickers derive identities from the live configuration.
    val choices = remember(config) {
        config?.modelEntries?.mapNotNull { entry ->
            val inst = config.instances.firstOrNull { it.id == entry.providerInstanceId }
                ?: return@mapNotNull null
            SettingsModelChoice(
                entryId = entry.id,
                displayName = entry.model.displayName,
                providerLabel = inst.label.ifEmpty { entry.model.provider },
                modelId = entry.model.id,
            )
        }.orEmpty()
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
        SettingsModelPickerRow(
            title = stringResource(R.string.memory_maint_primary_title),
            description = stringResource(R.string.memory_maint_primary_subtitle),
            selectionLabel = settingsModelIdentity(
                primaryId, choices,
                stringResource(R.string.memory_maint_primary_none),
                stringResource(R.string.model_group_model_unavailable),
            ),
            onClick = { showPicker = true },
        )
        // Existing ordered fallbacks remain active and read-only here.
        SettingsRow(
            title = stringResource(R.string.memory_maint_status_title),
            subtitle = maintenanceStatusLabel(status),
            onClick = { statusExpanded = !statusExpanded },
            modifier = Modifier.settingsExpansionState(statusExpanded),
            trailing = { SettingsExpansionIndicator(statusExpanded) },
            showDivider = false,
        )
        if (statusExpanded) {
            Text(
                text = maintenanceStatusDetails(status, choices, fallbackIds),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }

    if (showPicker) {
        SettingsModelPickerDialog(
            title = stringResource(R.string.memory_maint_dialog_title),
            selectedEntryId = primaryId,
            choices = choices,
            clearTitle = stringResource(R.string.memory_maint_dialog_clear),
            clearDescription = stringResource(R.string.memory_maint_dialog_clear_subtitle),
            onDismiss = { showPicker = false },
            onPick = { id ->
                primaryId = id
                com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.save(
                    context, memoryMaintenancePrimaryEntryId = id,
                )
                showPicker = false
            },
        )
    }
}

/** Status, storage health and per-source disposition remain separate. */
@Composable
private fun maintenanceStatusLabel(state: com.rikkaminis.app.workspace.MemoryMaintenanceCoordinatorSnapshot): String =
    when {
        state.maintenance.storageHealth !in setOf("valid", "missing", "write_failed") ->
            stringResource(R.string.memory_status_unknown) + " · " + maintenanceReasonText(state.maintenance.lastError)
        state.status == "partial" -> stringResource(R.string.memory_status_partial)
        state.status == "checked_no_rules" -> stringResource(R.string.memory_status_checked)
        state.status == "blocked" -> stringResource(R.string.memory_status_blocked) + " · " + maintenanceReasonText(state.maintenance.lastError)
        state.status == "published" -> stringResource(R.string.memory_maint_status_published_plain)
        state.status == "accumulating" -> stringResource(R.string.memory_maint_status_accumulating, "—")
        state.status == "running" -> stringResource(R.string.memory_maint_status_running)
        state.status == "waiting-model" -> stringResource(R.string.memory_maint_status_waiting)
        state.status == "disabled" -> stringResource(R.string.memory_maint_status_disabled)
        state.status == "backoff" -> stringResource(R.string.memory_maint_status_backoff, maintenanceReasonText(state.maintenance.lastError))
        state.status == "budget-exhausted" -> stringResource(R.string.memory_maint_status_budget)
        state.status == "failed" -> stringResource(R.string.memory_maint_status_failed, maintenanceReasonText(state.maintenance.lastError))
        state.status == "parked" -> stringResource(R.string.memory_maint_status_parked, state.maintenance.blockedCount ?: 0)
        state.status == "never" -> stringResource(R.string.memory_maint_status_never)
        else -> stringResource(R.string.memory_status_unknown)
    }

@Composable
private fun maintenanceReasonText(code: String?): String =
    if (code.isNullOrBlank()) stringResource(R.string.maint_diag_unknown)
    else stringResource(maintenanceDiagnosticTextRes(code))

@Composable
private fun maintenanceStatusDetails(
    s: com.rikkaminis.app.workspace.MemoryMaintenanceCoordinatorSnapshot,
    choices: List<SettingsModelChoice>,
    fallbackIds: List<String>,
): String {
    val m = s.maintenance
    fun n(value: Any?): String = value?.toString() ?: "?"
    fun at(value: Long?): String = value?.let {
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it))
    } ?: "—"
    val none = stringResource(R.string.memory_maint_primary_none)
    val unavailable = stringResource(R.string.model_group_model_unavailable)
    val primary = settingsModelIdentity(m.primaryEntryId, choices, none, unavailable)
    val actual = if (m.actualEntryId.isNullOrBlank()) "—"
        else settingsModelIdentity(m.actualEntryId, choices, none, unavailable)
    val fallbackLines = fallbackIds.mapIndexed { index, id ->
        "${index + 1}. ${settingsModelIdentity(id, choices, none, unavailable)}"
    }.joinToString("\n").ifBlank { "—" }
    // [maint-visibility-1205] "1 blocked" without a name is not actionable: the
    // user cannot edit a file they cannot identify. List the parked sources and
    // their mapped reason (codes only, never the raw provider text).
    //
    // A plain loop, not map/flatMap lambdas: `stringResource` is @Composable and
    // may only be called from the composable body, never from inside a lambda.
    val stuck = m.sources.filter {
        it.disposition in setOf("invalid_output", "partial", "blocked", "outcome_unknown")
    }
    val stuckShown = ArrayList<String>()
    for ((index, src) in stuck.withIndex()) {
        if (index >= 5) break
        val why = src.reasons.firstOrNull()?.takeIf { it.isNotBlank() }
        stuckShown.add(
            if (why == null) src.name
            else "${src.name}（${stringResource(maintenanceDiagnosticTextRes(why))}）",
        )
    }
    val stuckNames = stuckShown.joinToString("，") + if (stuck.size > 5) " …" else ""
    val stuckLine = if (stuck.isEmpty()) "" else
        stringResource(R.string.memory_status_blocked_sources, stuckNames)
    return listOf(
        stringResource(R.string.memory_status_sources, n(m.pendingCount), n(m.partialCount), n(m.blockedCount)),
        stuckLine,
        stringResource(R.string.memory_status_phase,
            stringResource(maintenanceDiagnosticTextRes(m.phase)),
            stringResource(maintenanceDiagnosticTextRes(m.storageHealth))),
        stringResource(R.string.memory_status_checked_time, at(m.lastCheckedAtMs), at(m.lastPublishAtMs)),
        stringResource(R.string.memory_status_due_time, at(m.nextDueAtMs), at(m.retryAtMs)),
        stringResource(R.string.memory_status_budget, n(s.effectiveCallsRemaining), at(s.budgetResetAtMs)),
        stringResource(R.string.maint_detail_primary, primary),
        stringResource(R.string.maint_detail_fallbacks, fallbackLines),
        stringResource(R.string.maint_detail_actual, actual),
        stringResource(R.string.memory_status_hot, n(s.hot?.count), n(s.hot?.total), n(s.hot?.bytes), n(s.hot?.omitted)),
        // [maint-coverage-1205] "distilled" must not silently mean "heading only":
        // 120 dates on this device carry no rule, so the number is shown instead
        // of leaving the user with a coverage figure that cannot be checked.
        // Pass the Int itself: the resource is `%1$d`, and a String here throws
        // IllegalFormatConversionException inside Resources.getString — which is
        // a CRASH on the compose frame, not a wrong label (seen on device).
        if ((s.hot?.emptyLedgerDates ?: 0) > 0)
            stringResource(R.string.memory_status_empty_dates, s.hot?.emptyLedgerDates ?: 0) else "",
        stringResource(R.string.memory_status_reason,
            if (m.lastError.isNullOrBlank()) "—" else maintenanceReasonText(m.lastError),
            stringResource(maintenanceReleaseTextRes(s.releaseCondition))),
        stringResource(R.string.memory_status_semantic_unknown),
        stringResource(R.string.memory_status_foreground_only),
    ).filter { it.isNotEmpty() }.joinToString("\n")
}
