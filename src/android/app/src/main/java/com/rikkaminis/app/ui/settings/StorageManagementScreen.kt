package com.rikkaminis.app.ui.settings

import com.rikkaminis.app.R
import com.rikkaminis.app.data.storage.SessionFileStore
import com.rikkaminis.app.ui.components.MinisTextButton

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import com.rikkaminis.app.data.db.ChatDao
import com.rikkaminis.app.data.db.ChatSessionEntity
import com.rikkaminis.app.data.storage.StorageDomain
import com.rikkaminis.app.data.storage.StorageDomainStatus
import com.rikkaminis.app.data.storage.RefreshOutcome
import com.rikkaminis.app.data.storage.RefreshResult
import com.rikkaminis.app.data.storage.StorageInventory
import com.rikkaminis.app.data.storage.StorageObservationRuntime
import com.rikkaminis.app.data.storage.StorageRefreshGeneration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import com.rikkaminis.app.ui.theme.ChatColors

private data class SessionStorageInfo(
    val id: String,
    val title: String?,
    val sessionDirSize: Long,
    val mediaSize: Long,
    val topSubdir: Pair<String, Long>?, // largest component inside session dir, e.g. workspace→1.9GB
) {
    val minisSize: Long get() = sessionDirSize
    val totalSize: Long get() = sessionDirSize + mediaSize
}

/**
 * [rc-1114 U-08] Everything the session detail page needs from one IO hop.
 *
 * The media DIRECTORY LIST travels with the sizes on purpose: the Media row
 * both displays [mediaBytes] and browses to [mediaDirs]'s shared root, so
 * measuring one and opening the other from a second scan would let the two
 * disagree (a scan running while a draft attachment is written/removed).
 */
private data class LoadedSession(
    val session: ChatSessionEntity?,
    val minisBytes: Long,
    val mediaBytes: Long,
    val mediaDirs: List<File>,
)

/** Immutable snapshot of one full Storage-page scan, kept across
 *  composable re-entries (process lifetime) so re-visits render instantly. */
private data class StorageSnapshot(
    val shellSize: Long,
    val shellBreakdown: List<com.rikkaminis.app.sandbox.RootfsUsageScanner.Entry>,
    val dbSize: Long,
    val sessionCount: Int,
    val sessions: List<SessionStorageInfo>,
    val orphanInfo: SessionFileStore.ReclaimReport?,
    // [storage-rescan-jank] When this scan was taken — the freshness gate reads
    // it to decide whether a re-entry needs a background rescan at all.
    val scannedAt: Long,
)

// [storage-rescan-jank] Rescan budget constants.
// Re-entering Storage re-runs a full scan (~125k rootfs lstat entries + a
// recursive walk of EVERY session dir, incl. multi-GB workspaces with tens of
// thousands of files). The walk runs on Dispatchers.IO, but its allocation
// storm (hundreds of thousands of short-lived objects) and syscall/CPU load
// compete with the main thread exactly while the nav enter/exit transition
// animates — the reported jank. These two constants keep that storm off the
// transition and out of re-entries that don't need fresh data.
//
// SNAPSHOT_STALE_MS: a re-entry within this window renders the cached snapshot
// and skips the rescan entirely (sizes this fresh are not worth the storm).
private const val SNAPSHOT_STALE_MS = 3 * 60 * 1000L
// RESCAN_DELAY_MS: when the cached snapshot IS stale, wait this long before
// starting the background rescan so it never overlaps the transition frames.
private const val RESCAN_DELAY_MS = 500L

// SESSION_LIST_MAX_HEIGHT: cap for the bounded LazyColumn of session rows.
// The value is a plain viewport budget (≈9 rows of the ~48dp row height), not
// a tuned constant — it exists so the nested LazyColumn gets a bounded
// max-height (required inside a verticalScroll Column) while staying tall
// enough that most users never see the inner scrollbar. Plain `val` — Dp is
// not allowed as a `const val` (only primitives and String are).
private val SESSION_LIST_MAX_HEIGHT = 432.dp

/** Process-lifetime holder for the latest [StorageSnapshot]. SWR cache:
 *  no age gate — re-entry always renders the last scan immediately and a
 *  background rescan replaces it. Only a first visit this process misses. */
private object StorageSnapshotCache {
    @Volatile
    var snapshot: StorageSnapshot? = null
}

/**
 * [deep-audit-1045 B-03] The ONLY way to drop the cached scan.
 *
 * Everything that changes what this page measures has to come through here, and
 * one family of them did not: installing / repairing / resetting the rootfs
 * rewrites the entire shell tree, but nothing told the Storage screen. Inside
 * the freshness window the re-entry rendered the stale snapshot and returned
 * without scanning; past it, the rescan STILL reused it (the old rootfs gate was
 * `StorageSnapshotCache.snapshot != null`), copying the cached `shellSize` into
 * the new snapshot by reading it back out of Compose state — so the "Terminal
 * Shell" row was pinned for the life of the process. Install a 200 MB rootfs
 * over an empty one and it kept reading "0 B".
 *
 * `internal` rather than `private` on purpose: `RootfsManagementViewModel` lives
 * in `ui.sandbox` and must reach it, while the cache object itself stays private
 * to this file. Keeping this the single clearing site is the point — a second
 * `StorageSnapshotCache.snapshot = null` somewhere is how the next mutation path
 * would come to miss it.
 */
internal fun invalidateStorageSnapshot() {
    StorageSnapshotCache.snapshot = null
    // [storage-reclaim-observation-1201 B] The same invalidation has to reach
    // the SHARED inventory (the number the agent prompt and the budget
    // notification quote) and any scan already in flight: bumping the
    // generation makes a walk that started before this cleanup unable to
    // publish over the sample taken after it. Kept in this one function so a
    // future mutation path cannot invalidate half the picture.
    StorageRefreshGeneration.bump()
}

/** The coordinator owns freshness; the page only accepts a still-current result. */
internal suspend fun refreshStoragePageInventory(
    refresh: suspend () -> RefreshResult,
    publish: (StorageInventory) -> Unit,
) {
    val shared = refresh()
    currentCoroutineContext().ensureActive()
    // SUPERSEDED may carry an OLD payload labelled with the CURRENT generation.
    if (shared.outcome != RefreshOutcome.SUPERSEDED &&
        shared.generation == StorageRefreshGeneration.current()
    ) {
        shared.inventory?.let(publish)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageManagementScreen(
    chatRepository: com.rikkaminis.app.data.repository.ChatRepository,
    onBack: () -> Unit,
    onRootfsClick: () -> Unit,
    onSessionClick: (sessionId: String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessionFiles = remember { SessionFileStore(context) }

    var isSizingSessions by remember { mutableStateOf(true) }
    var shellSize by remember { mutableLongStateOf(0L) }
    var shellBreakdown by remember { mutableStateOf<List<com.rikkaminis.app.sandbox.RootfsUsageScanner.Entry>>(emptyList()) }
    var dbSize by remember { mutableLongStateOf(0L) }
    var sessionCount by remember { mutableStateOf(0) }
    var sessions by remember { mutableStateOf<List<SessionStorageInfo>>(emptyList()) }
    // [storage-reclaim-observation-1201 B] The SHARED inventory — the same
    // measurement the agent prompt and the budget notification quote — plus the
    // device reading it carried. Shown as a breakdown with its sample time so
    // "partial" and "unknown" are visible instead of being read as 0 B.
    var inventory by remember { mutableStateOf<StorageInventory?>(null) }

    // [B: orphan reclamation] Auto-scanned on entry; surfaced as a banner that
    // the user explicitly confirms before anything is deleted. Never silent.
    var orphanInfo by remember {
        mutableStateOf<SessionFileStore.ReclaimReport?>(null)
    }
    var isScanningOrphans by remember { mutableStateOf(false) }
    var isReclaiming by remember { mutableStateOf(false) }
    var showReclaimDialog by remember { mutableStateOf(false) }

    suspend fun refreshInventory() {
        refreshStoragePageInventory(
            refresh = { StorageObservationRuntime.refresh(context = context, force = false) },
            publish = { inventory = it },
        )
    }

    fun reload(force: Boolean = false) {
        scope.launch {
            // [SWR] Render the last known snapshot immediately if we have one,
            // so re-entering Storage never stares at a spinner while ~125k
            // rootfs entries are lstat'ed. First visit this process still
            // shows the skeleton.
            // [storage-rescan-jank] A re-entry inside the freshness window now
            // SKIPS the rescan entirely — the old code re-ran a full scan
            // (~125k rootfs lstat entries + a recursive walk of EVERY session
            // dir, incl. multi-GB workspaces) on every enter AND every exit,
            // and the storm's allocation churn + syscall load competed with
            // the nav transition exactly at the moment of the reported jank.
            // ponytail: no visible "refreshing…" indicator; shown values can
            // be up to SNAPSHOT_STALE_MS old | 天花板: deleted sessions /
            // cleared files may linger up to 3 min | 升级触发: user reports
            // confusion over stale sizes (reclaim/clear flows bypass the gate
            // via force=true).
            val cached = StorageSnapshotCache.snapshot
            if (cached != null && !force) {
                shellSize = cached.shellSize
                shellBreakdown = cached.shellBreakdown
                dbSize = cached.dbSize
                sessionCount = cached.sessionCount
                sessions = cached.sessions
                orphanInfo = cached.orphanInfo
                isSizingSessions = false
                isScanningOrphans = false
            } else {
                // Reset state so a first entry / forced scan shows a skeleton.
                isSizingSessions = true
                sessions = emptyList()
                isScanningOrphans = true
                orphanInfo = null
            }
            // [deep-audit-1045 B-03] The freshness gate moved into
            // [decideScan] (pure, JVM-testable) — the 3-minute contract and the
            // "stale re-entry waits out the transition" timing are its arms.
            when (decideScan(
                cachedAt = cached?.scannedAt,
                force = force,
                now = System.currentTimeMillis(),
                staleMs = SNAPSHOT_STALE_MS,
            )) {
                StorageScanDecision.Reuse -> {
                    // Skip only the legacy walk, not the new instance's inventory.
                    refreshInventory()
                    return@launch
                }
                // Stale: wait out the nav transition before the background
                // rescan so it never overlaps the animation frames.
                StorageScanDecision.RescanDeferred -> delay(RESCAN_DELAY_MS)
                StorageScanDecision.RescanNow -> Unit
            }
            // [deep-audit-1045 B-03] The IO block now only COMPUTES the next
            // snapshot and returns it as a value; every Compose state write is
            // below it, on this coroutine's own dispatcher (the composition
            // Main dispatcher, via rememberCoroutineScope). The defect was
            // exactly the opposite: six `mutableState*` variables were assigned
            // from inside `withContext(Dispatchers.IO)`. Compose state has no
            // cross-thread happens-before with the frame that renders it, and
            // two overlapping reloads could interleave their assignments, so
            // the rows, the totals and the cached snapshot could each belong to
            // a different scan. House shape: LogManagementScreen /
            // UsageStatsScreen ("IO computes, Main publishes").
            // [storage-reclaim-observation-1201 B] The generation this scan
            // started from. `invalidateStorageSnapshot()` bumps it before every
            // known cleanup, so a walk that began before the cleanup must NOT
            // publish its pre-clean totals afterwards (user clears a session,
            // goes back, and the list still shows the old size — the exact
            // "晚到扫描覆盖清后样本" case). Captured on Main, compared below.
            val scanGeneration = StorageRefreshGeneration.current()
            val scanned = withContext(Dispatchers.IO) {
                // [rootfs-usage-v1] Real on-disk footprint (lstat + st_blocks,
                // no symlink following, hardlink dedupe). The old recursive
                // walkTopDown()+length() double-counted versioned .so symlinks
                // and followed symlinked dirs (e.g. default-jvm), overstating
                // the "Terminal Shell" row by ~50%+.
                // [storage-rescan-jank] The ~125k-entry walk only runs when
                // this process has no cached rootfs values; a refresh reuses
                // them (installed packages / scaffolding change slowest on the
                // page). ROOTFS_MANAGEMENT shows its own live scan.
                // Carried from the CACHE and never from the state published
                // above: that state is still 0 until this screen instance has
                // published once, so reading it here is what zeroed the shell
                // row when a forced refresh arrived with a warm cache.
                // Re-read the cache instead of reusing the `cached` captured
                // before the delay: a rootfs install / repair / reset that
                // invalidated it during RESCAN_DELAY_MS must win, or the stale
                // total would be carried into the snapshot this scan is about
                // to publish. A read of the @Volatile holder — no state write.
                val shell: Pair<Long, List<com.rikkaminis.app.sandbox.RootfsUsageScanner.Entry>> =
                    StorageSnapshotCache.snapshot?.let { it.shellSize to it.shellBreakdown }
                        ?: com.rikkaminis.app.sandbox.RootfsUsageScanner.scan(
                            File(context.filesDir, "alpine-rootfs"),
                            com.rikkaminis.app.sandbox.RootfsUsageScanner.androidStat(),
                        ).let { report ->
                            // Only surface buckets that can actually explain a
                            // large footprint. A rootfs has ~15 top-level dirs
                            // and most are filesystem scaffolding (/bin, /etc,
                            // /run, /srv … a few KB to 1 MB); listing them all
                            // buries the two that matter (/tmp scratch files and
                            // /usr installed packages).
                            report.totalBytes to report.entries
                                .filter { it.bytes >= 8L * 1024 * 1024 }
                                .take(8)
                        }
                val dbBytes = databaseSize(context)

                val allSessions = chatRepository.dao.listSessions()
                val liveIds = allSessions.map { it.id }.toSet()
                // [storage-rescan-jank] ONE media-tree walk for both the
                // per-session sizes and the orphan media half — the old code
                // walked the whole media tree twice per entry.
                val mediaScan = sessionFiles.scanMediaOnce(liveIds)
                val mediaSizes = mediaScan.liveSizes

                // [B] Scan for leftover dirs whose session no longer exists
                // (measure only — nothing is deleted until the user confirms).
                // Session-root part here; the media part came from the walk
                // above.
                val orphanSessionPart = sessionFiles.scanOrphanSessionDirs(liveIds)
                // [§1025-D R1] Same three-kind scope as SessionFileStore.scanOrphans:
                // session dirs + media leaves + browser_tabs/<sid>.json state files.
                // Assembled here (not via scanOrphans) so the media tree is walked
                // ONCE — the banner's count/bytes must still equal what
                // reclaimOrphans() deletes, which is why the tab half is measured
                // with the same predicate the delete path uses.
                val orphanTabsPart = sessionFiles.scanOrphanBrowserTabFiles(liveIds)
                // [P1-D FINDING-26] Same empty-live-set floor the delete half
                // applies: with no DB sessions, these candidates are not proven
                // residue, and the banner must not offer them as reclaimable.
                val orphans = sessionFiles.withEmptyLiveFloor(
                    SessionFileStore.ReclaimReport(
                        sessionIds = orphanSessionPart.sessionIds,
                        sessionDirs = orphanSessionPart.sessionDirs,
                        sessionBytes = orphanSessionPart.sessionBytes,
                        mediaDirs = mediaScan.orphanDirs,
                        mediaBytes = mediaScan.orphanBytes,
                        browserTabsDirs = orphanTabsPart.browserTabsDirs,
                        browserTabsBytes = orphanTabsPart.browserTabsBytes,
                    ),
                    liveIds,
                )

                // Size every session directory in parallel (async) instead of
                // the previous serial map, so the whole list appears roughly
                // as fast as the slowest single session. Bound the fan-out with
                // a Semaphore: hundreds of sessions would otherwise launch an
                // equal number of concurrent recursive walks (one per IO thread
                // up to the dispatcher pool), causing a sizing IO storm on
                // entry. Capping at 8 keeps the list fast without saturating IO.
                val sized = coroutineScope {
                    val gate = Semaphore(8)
                    allSessions.map { session ->
                        async {
                            gate.withPermit {
                                val subdirs = sessionFiles.sessionSubdirSizes(session.id)
                                val top = subdirs.maxByOrNull { it.value }?.toPair()
                                SessionStorageInfo(
                                    id = session.id,
                                    title = session.title,
                                    sessionDirSize = subdirs.values.sum(),
                                    mediaSize = mediaSizes[session.id] ?: 0L,
                                    topSubdir = top?.takeIf { it.second > 0 },
                                )
                            }
                        }
                    }.awaitAll()
                }.sortedByDescending { it.totalSize }

                StorageSnapshot(
                    shellSize = shell.first,
                    shellBreakdown = shell.second,
                    dbSize = dbBytes,
                    sessionCount = allSessions.size,
                    sessions = sized,
                    orphanInfo = orphans,
                    scannedAt = System.currentTimeMillis(),
                )
            }
            // [storage-reclaim-observation-1201 B] Drop a walk that a cleanup
            // invalidated while it ran. The screen keeps the older snapshot
            // (still labelled with its own time) rather than publishing
            // pre-clean numbers as if they were fresh.
            if (scanGeneration != StorageRefreshGeneration.current()) {
                isSizingSessions = false
                isScanningOrphans = false
                return@launch
            }
            // Cache the fresh scan so the next re-entry renders instantly, then
            // publish it. Both on Main, in one place, from ONE scan.
            StorageSnapshotCache.snapshot = scanned
            shellSize = scanned.shellSize
            shellBreakdown = scanned.shellBreakdown
            dbSize = scanned.dbSize
            sessionCount = scanned.sessionCount
            sessions = scanned.sessions
            orphanInfo = scanned.orphanInfo
            isScanningOrphans = false
            isSizingSessions = false
            // [storage-reclaim-observation-1201 B] Refresh the SHARED inventory
            // in the same pass: this is the number the agent prompt and the
            // budget notification quote, so the page must not show a different
            // one. NOT forced — the coordinator already rescans when a cleanup
            // bumped the generation, so an ordinary re-entry reuses the sample
            // instead of walking filesDir a second time.
            refreshInventory()
        }
    }

    LaunchedEffect(Unit) { reload() }

    val totalSessionSize = sessions.sumOf { it.totalSize }

    // top-level page: rely on system back gesture / bottom nav (no back arrow)
    SettingsScaffold(title = stringResource(R.string.storage_title), onBack = null) {
        SettingsSection(header = stringResource(R.string.storage_section_overview)) {
            StorageOverviewRow(
                color = Color(0xFF8E8E93),
                label = stringResource(R.string.storage_overview_shell),
                value = Formatter.formatFileSize(context, shellSize),
                onClick = onRootfsClick,
                showDivider = true,
            )
            StorageOverviewRow(
                color = ChatColors.link,
                label = stringResource(R.string.storage_overview_database),
                value = Formatter.formatFileSize(context, dbSize),
                showDivider = true,
            )
            StorageOverviewRow(
                color = Color(0xFF5856D6),
                label = stringResource(R.string.storage_overview_sessions),
                value = Formatter.formatFileSize(context, totalSessionSize),
                showDivider = false,
            )
        }

        if (shellBreakdown.isNotEmpty()) {
            SettingsSection(header = stringResource(R.string.storage_section_shell_detail)) {
                shellBreakdown.forEachIndexed { index, entry ->
                    StorageOverviewRow(
                        color = ChatColors.success,
                        label = "/${entry.name}",
                        value = Formatter.formatFileSize(context, entry.bytes),
                        showDivider = index != shellBreakdown.lastIndex,
                    )
                }
            }
        }

        // [storage-reclaim-observation-1201 B] The shared inventory: the same
        // numbers the agent prompt and the budget notification quote, with the
        // sample time and the "this is a floor" marker attached. A domain that
        // could not be read shows "—", never "0 B".
        inventory?.let { inv -> StorageInventorySection(context = context, inventory = inv) }

        // [B: orphan reclamation] Auto-scanned banner. Discovery is automatic,
        // deletion is always an explicit user confirmation — never silent.
        if (orphanInfo != null && orphanInfo!!.totalBytes > 0) {
            // [P1-D FINDING-26] A blocked report is still shown (the space is
            // real and the user deserves to know why it cannot be freed), but it
            // is NOT clickable: the sweep would refuse anyway, and offering the
            // action would end in a no-op that reads as success.
            val orphanBlocked = orphanInfo!!.blocked
            SettingsSection(header = stringResource(R.string.storage_section_orphans)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !orphanBlocked && !isScanningOrphans && !isReclaiming) {
                            showReclaimDialog = true
                        }
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (orphanBlocked) {
                            stringResource(
                                R.string.storage_orphan_banner_blocked,
                                orphanInfo!!.totalDirs,
                                Formatter.formatFileSize(context, orphanInfo!!.totalBytes),
                            )
                        } else {
                            stringResource(
                                R.string.storage_orphan_banner,
                                orphanInfo!!.totalDirs,
                                Formatter.formatFileSize(context, orphanInfo!!.totalBytes),
                            )
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    if (!orphanBlocked) {
                        if (!isScanningOrphans && !isReclaiming) {
                            Text(
                                stringResource(R.string.storage_reclaim_button),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                            )
                        } else {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
        }

        SettingsSection(header = stringResource(R.string.storage_section_sessions)) {
            when {
                // Phase 2 still loading: show skeleton rows matching the
                // known session count so the user sees the page structure
                // immediately instead of a spinner.
                isSizingSessions && sessionCount > 0 -> {
                    val skeletonAlpha = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f)
                    sessionCount.coerceAtMost(20).let { count ->
                        // Show at most 20 skeletons so a user with hundreds
                        // of sessions doesn't scroll forever before the real
                        // data arrives.
                        repeat(count) { index ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(16.dp)
                                        .clip(MaterialTheme.shapes.small)
                                        .background(skeletonAlpha),
                                )
                                Spacer(Modifier.width(12.dp))
                                Box(
                                    modifier = Modifier
                                        .width(64.dp)
                                        .height(16.dp)
                                        .clip(MaterialTheme.shapes.small)
                                        .background(skeletonAlpha),
                                )
                            }
                            if (index < count - 1) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(0.5.dp)
                                        .padding(start = 16.dp)
                                        .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.08f)),
                                )
                            }
                        }
                    }
                }
                isSizingSessions -> Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
                sessions.isEmpty() -> Text(
                    stringResource(R.string.storage_no_sessions),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
                else -> {
                    // [storage-lazy-session-list] The session list previously
                    // composed EVERY row eagerly (`forEachIndexed` inside the
                    // page's verticalScroll Column) — with hundreds of
                    // sessions that is hundreds of composables in one frame,
                    // on the main thread, on every entry to this screen. A
                    // LazyColumn with a bounded height only composes visible
                    // rows; `heightIn` coerces the unbounded max-height the
                    // scrolling Column passes down, which is what lets a
                    // LazyColumn nest inside it at all.
                    // ponytail: inner list scrolls independently of the page |
                    // 天花板: swiping on the list scrolls the list, not the
                    // page | 升级触发: user reports the page being hard to
                    // scroll by touching the list (then convert the whole
                    // SettingsScaffold content to a LazyColumn).
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = SESSION_LIST_MAX_HEIGHT),
                    ) {
                        itemsIndexed(sessions, key = { _, session -> session.id }) { index, session ->
                            val valueLabel = buildString {
                                append(Formatter.formatFileSize(context, session.totalSize))
                                val top = session.topSubdir
                                if (top != null) {
                                    val ratio = if (session.totalSize > 0) top.second.toFloat() / session.totalSize else 0f
                                    if (ratio >= 0.15f) {
                                        append(" (${top.first}: ${Formatter.formatFileSize(context, top.second)})")
                                    }
                                }
                            }
                            SettingsValueRow(
                                title = session.title ?: "Untitled",
                                value = valueLabel,
                                onClick = { onSessionClick(session.id) },
                                showDivider = index < sessions.size - 1,
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }

    if (showReclaimDialog) {
        AlertDialog(
            onDismissRequest = { showReclaimDialog = false },
            title = { Text(stringResource(R.string.storage_reclaim_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.storage_reclaim_confirm_text,
                        orphanInfo?.totalDirs ?: 0,
                        Formatter.formatFileSize(context, orphanInfo?.totalBytes ?: 0L),
                    ),
                )
            },
            confirmButton = {
                MinisTextButton(onClick = {
                    showReclaimDialog = false
                    isReclaiming = true
                    scope.launch {
                        // [P1-D FINDING-26] The sweep can REFUSE (empty live set):
                        // keep its report instead of assuming it deleted, so a
                        // refusal is shown as a refusal and not as "reclaimed".
                        val outcome = withContext(Dispatchers.IO) {
                            val live = chatRepository.dao.listSessions().map { it.id }.toSet()
                            sessionFiles.reclaimOrphans(live)
                        }
                        isReclaiming = false
                        if (outcome.blocked) {
                            // Nothing was touched: keep the banner (now rendered
                            // as blocked) and skip the rescan — nothing on disk
                            // changed, and the snapshot still lists the same
                            // candidates.
                            orphanInfo = outcome
                        } else {
                            orphanInfo = null
                            // [storage-rescan-jank] force=true + drop the cached
                            // snapshot: the pre-reclaim scan must not be re-rendered
                            // by the freshness gate (it still lists the just-reclaimed
                            // orphans), and the rescan must not be skipped.
                            invalidateStorageSnapshot()
                            reload(force = true)
                        }
                    }
                }) {
                    Text(stringResource(R.string.storage_reclaim_confirm_button))
                }
            },
            dismissButton = {
                MinisTextButton(onClick = { showReclaimDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionStorageDetailScreen(
    sessionId: String,
    chatDao: ChatDao,
    onBack: () -> Unit,
    // [rc-1114 U-08] The guest-visible prefix travels WITH the request instead
    // of being hardcoded in the nav callback: the workspace tree maps onto
    // /var/minis/* but the media tree (filesDir/media/<yyyy>/<MM>/<dd>/<sid>/)
    // has no guest counterpart, so "Copy Absolute Path" there must emit the
    // host path rather than a /var/minis/... path that does not exist in the
    // sandbox. null = no rewriting.
    onBrowseFiles: (rootPath: String, displayPrefix: String?) -> Unit = { _, _ -> },
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sessionFiles = remember { SessionFileStore(context) }

    var session by remember { mutableStateOf<ChatSessionEntity?>(null) }
    var minisSize by remember { mutableLongStateOf(0L) }
    var mediaSize by remember { mutableLongStateOf(0L) }
    // [rc-1114 U-08] Where the Media row browses to. Measured alongside the
    // bytes (same IO hop) so the row cannot show a size from one scan and open
    // a directory from another.
    var mediaDirs by remember { mutableStateOf<List<File>>(emptyList()) }
    var isClearing by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }

    fun reload() {
        scope.launch {
            // [deep-audit-1045 B-03] IO computes, Main publishes — same shape as
            // the list screen's scan above. All three of these are Compose
            // state, and all three used to be assigned from the IO dispatcher.
            val loaded = withContext(Dispatchers.IO) {
                val dirs = sessionFiles.mediaSessionDirs(sessionId)
                LoadedSession(
                    session = chatDao.getSession(sessionId),
                    minisBytes = sessionFiles.sizeOf(sessionFiles.sessionDir(sessionId)),
                    mediaBytes = dirs.sumOf { sessionFiles.sizeOf(it) },
                    mediaDirs = dirs,
                )
            }
            session = loaded.session
            minisSize = loaded.minisBytes
            mediaSize = loaded.mediaBytes
            mediaDirs = loaded.mediaDirs
        }
    }

    LaunchedEffect(Unit) { reload() }

    val totalSize = minisSize + mediaSize
    val hasFiles = totalSize > 0

    SettingsScaffold(title = session?.title ?: "Session", onBack = onBack) {
        SettingsSection(header = stringResource(R.string.storage_section_minis_files)) {
            if (minisSize > 0) {
                SettingsValueRow(
                    title = stringResource(R.string.storage_browse_files),
                    value = Formatter.formatFileSize(context, minisSize),
                    onClick = {
                        onBrowseFiles(
                            sessionFiles.sessionDir(sessionId).absolutePath,
                            "/var/minis",
                        )
                    },
                    valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    showDivider = false,
                )
            } else {
                Text(
                    stringResource(R.string.storage_no_minis_files),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }

        SettingsSection(header = stringResource(R.string.storage_section_media)) {
            if (mediaSize > 0) {
                // [rc-1114 U-08] This row used to display the bytes and do
                // nothing: the session browser is rooted at
                // `minis-sessions/<sid>`, which does not contain `media/`, so
                // the only way to free a single big image was "Clear session"
                // — which also deletes the workspace. It now browses the media
                // tree (see [mediaBrowseRoot] for which directory, and why).
                SettingsValueRow(
                    title = stringResource(R.string.storage_media_browse),
                    value = Formatter.formatFileSize(context, mediaSize),
                    subtitle = stringResource(R.string.storage_media_browse_subtitle),
                    onClick = {
                        onBrowseFiles(
                            mediaBrowseRoot(mediaDirs, sessionFiles.mediaRootDir).absolutePath,
                            // [rc-1114 U-08] No guest mapping for media: the
                            // sandbox sees /var/minis/{workspace,attachments,
                            // offloads,browser} only, never filesDir/media.
                            // Emitting a /var/minis/... path here would hand
                            // the user a path that resolves to nothing.
                            null,
                        )
                    },
                    valueColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    showDivider = false,
                )
            } else {
                Text(
                    stringResource(R.string.storage_no_media_files),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }

        SettingsSection(
            footer = stringResource(R.string.storage_clear_session_footer),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = hasFiles && !isClearing) { showClearDialog = true }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isClearing) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        stringResource(R.string.storage_clearing_status),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        stringResource(R.string.storage_clear_session_button),
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (hasFiles) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                        modifier = Modifier.weight(1f),
                    )
                    if (hasFiles) {
                        Text(
                            Formatter.formatFileSize(context, totalSize),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text(stringResource(R.string.storage_clear_confirm_title)) },
            text = {
                Text(stringResource(R.string.storage_clear_confirm_text, Formatter.formatFileSize(context, totalSize)))
            },
            confirmButton = {
                MinisTextButton(onClick = {
                    showClearDialog = false
                    isClearing = true
                    scope.launch {
                        // [Bug 4] Re-measure from disk after delete instead of
                        // blindly zeroing — if a file was held open (or a mount
                        // read-only) and deleteRecursively() partially failed,
                        // the sizes stay truthful rather than showing a fake 0 B.
                        val (minisBytes, mediaBytes) = withContext(Dispatchers.IO) {
                            sessionFiles.deleteSessionFiles(sessionId)
                            sessionFiles.sizeOf(sessionFiles.sessionDir(sessionId)) to
                                sessionFiles.mediaSize(sessionId)
                        }
                        minisSize = minisBytes
                        mediaSize = mediaBytes
                        // [storage-rescan-jank] Same invalidation the orphan
                        // reclaim flow does above, for the same reason: the list
                        // screen's freshness gate renders the cached snapshot for
                        // up to SNAPSHOT_STALE_MS on re-entry, so without this the
                        // session kept showing its pre-clear size after going back
                        // (user report: cleared a 70 MB session, list still said
                        // 70 MB). Only on the success path — a failed delete leaves
                        // the snapshot alone, since it is still accurate.
                        invalidateStorageSnapshot()
                        isClearing = false
                    }
                }) {
                    Text(
                        "Clear ${Formatter.formatFileSize(context, totalSize)}",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                MinisTextButton(onClick = { showClearDialog = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@Composable
private fun StorageOverviewRow(
    color: Color,
    label: String,
    value: String,
    onClick: (() -> Unit)? = null,
    showDivider: Boolean,
) {
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(21.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Spacer(Modifier.width(12.dp))
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (onClick != null) {
                Spacer(Modifier.width(4.dp))
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
        if (showDivider) {
            val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp)
                    .height(0.5.dp)
                    .background(divider),
            )
        }
    }
}

@Composable
private fun StorageInventorySection(context: Context, inventory: StorageInventory) {
    val time = remember(inventory.sampledAt) {
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(inventory.sampledAt))
    }
    SettingsSection(
        header = stringResource(R.string.storage_section_inventory),
        footer = buildString {
            append(context.getString(R.string.storage_inventory_sampled_at, time))
            if (!inventory.complete) {
                append("\n")
                append(context.getString(R.string.storage_inventory_partial_footer))
            }
            if (inventory.mounts.isNotEmpty()) {
                append("\n")
                append(context.getString(R.string.storage_inventory_mounts_footer))
            }
        },
    ) {
        val rows = inventory.domains
        rows.forEachIndexed { index, reading ->
            StorageOverviewRow(
                color = domainColor(reading.domain),
                label = stringResource(domainLabel(reading.domain)),
                value = domainValueLabel(context, reading.status, reading.bytes),
                showDivider = index != rows.lastIndex || inventory.l2sBacking != null,
            )
            if (reading.domain == StorageDomain.CONTAINER) {
                inventory.l2sBacking?.let { l2s ->
                    StorageOverviewRow(
                        // Child row: the bytes are already inside the container
                        // row above, so it is indented and never added again.
                        color = MaterialTheme.colorScheme.outline,
                        label = "  " + stringResource(
                            R.string.storage_inventory_l2s,
                            if (inventory.l2sNeedsReview()) {
                                stringResource(R.string.storage_inventory_l2s_review)
                            } else {
                                ""
                            },
                        ),
                        value = domainValueLabel(context, l2s.status, l2s.bytes),
                        showDivider = index != rows.lastIndex,
                    )
                }
            }
        }
        inventory.mounts.forEach { mount ->
            StorageOverviewRow(
                color = MaterialTheme.colorScheme.outlineVariant,
                label = stringResource(R.string.storage_inventory_mount, mount.name),
                value = stringResource(R.string.storage_inventory_not_measured),
                showDivider = mount != inventory.mounts.last(),
            )
        }
    }
}

@Composable
private fun domainColor(domain: StorageDomain): Color = when (domain) {
    StorageDomain.CONTAINER -> Color(0xFF8E8E93)
    StorageDomain.SESSIONS -> Color(0xFF5856D6)
    StorageDomain.SHARED -> ChatColors.link
    StorageDomain.LOGS -> Color(0xFFC98A00)
    StorageDomain.CACHE -> Color(0xFF8E8E93)
    StorageDomain.OTHER -> MaterialTheme.colorScheme.outline
}

private fun domainLabel(domain: StorageDomain): Int = when (domain) {
    StorageDomain.CONTAINER -> R.string.storage_domain_container
    StorageDomain.SESSIONS -> R.string.storage_domain_sessions
    StorageDomain.SHARED -> R.string.storage_domain_shared
    StorageDomain.LOGS -> R.string.storage_domain_logs
    StorageDomain.CACHE -> R.string.storage_domain_cache
    StorageDomain.OTHER -> R.string.storage_domain_other
}

/**
 * A domain's size, or a marker that says why there is none. UNKNOWN (exists,
 * nothing readable) must never render as "0 B" — that is the confusion this
 * whole model exists to remove.
 */
@Composable
private fun domainValueLabel(context: Context, status: StorageDomainStatus, bytes: Long): String =
    when (status) {
        StorageDomainStatus.UNKNOWN -> stringResource(R.string.storage_inventory_unknown)
        StorageDomainStatus.PARTIAL ->
            Formatter.formatFileSize(context, bytes) + " +"
        StorageDomainStatus.ABSENT -> Formatter.formatFileSize(context, 0L)
        StorageDomainStatus.MEASURED -> Formatter.formatFileSize(context, bytes)
    }

private fun databaseSize(context: Context): Long {
    val dbFile = context.getDatabasePath("minis.db")
    var size = if (dbFile.exists()) dbFile.length() else 0L
    val wal = File(dbFile.path + "-wal")
    val shm = File(dbFile.path + "-shm")
    if (wal.exists()) size += wal.length()
    if (shm.exists()) size += shm.length()
    return size
}
