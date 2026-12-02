package com.rikkaminis.app.data.storage

import android.content.Context
import android.os.StatFs
import com.rikkaminis.app.data.MountedFoldersStore
import com.rikkaminis.app.logging.AppLogger
import com.rikkaminis.app.sandbox.RootfsUsageScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * [storage-reclaim-observation-1201 B] Android side of the inventory: where the
 * domains live on this device, and the two device readings that are NOT app
 * bytes (partition free/total).
 *
 * Everything that decides a number lives in the pure layer
 * ([StorageInventoryCollector], [StorageSnapshotCoordinator], [LowSpaceLatch]);
 * this file only resolves paths and calls `StatFs`.
 */
internal object StorageInventorySampler {

    private const val TAG = "StorageInventory"

    /**
     * Walk budget for one inventory. The Storage page has its own, larger,
     * per-session walk; this one feeds the daily sample and the agent prompt, so
     * it must stay bounded — a workspace with hundreds of thousands of files
     * must not turn a cold start into minutes of IO. Hitting it marks the
     * inventory PARTIAL (the prompt then says so) instead of silently reporting
     * less.
     */
    internal const val MAX_ENTRIES = 400_000L

    /** Roots for this install. Mirrors where the app actually writes. */
    fun roots(context: Context): StorageRoots = StorageRoots.of(
        filesDir = context.filesDir,
        cacheDir = context.cacheDir,
        databaseDir = context.getDatabasePath("minis.db")?.parentFile,
    )

    /** `StatFs` on the app data partition. null when the platform refuses. */
    fun partition(context: Context): Pair<Long, Long>? = try {
        val stat = StatFs(context.filesDir.path)
        stat.availableBytes to stat.totalBytes
    } catch (t: Throwable) {
        AppLogger.warning(TAG, "StatFs failed: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    /** Current device free space only — the cheap reading the 30 s heartbeat uses. */
    fun freeBytes(context: Context): Long? = partition(context)?.first

    suspend fun sample(
        context: Context,
        mounts: List<StorageMountReading> = emptyList(),
        limits: RootfsUsageScanner.Limits = RootfsUsageScanner.Limits(maxEntries = MAX_ENTRIES),
    ): StorageInventory = withContext(Dispatchers.IO) {
        val partition = partition(context)
        StorageInventoryCollector.collect(
            roots = roots(context),
            stat = RootfsUsageScanner.androidStat(),
            limits = limits,
            freeBytes = partition?.first,
            totalBytes = partition?.second,
            mounts = mounts,
        )
    }
}

/**
 * The process-wide observation state: ONE published inventory (shared by the
 * agent prompt, the budget check and the Storage page) plus the low-space latch.
 *
 * Everything else is deliberately absent — no timer, no WorkManager, no
 * database. The only schedules are the ones that already exist: the daily
 * budget check on app start and the 30 s `HostStatusSnapshot` heartbeat, which
 * feeds [onHeartbeatFreeBytes].
 */
internal object StorageObservationRuntime {

    private const val TAG = "StorageObservation"

    /** A published inventory younger than this is reused instead of re-walking. */
    internal const val FRESH_MS = 3L * 60 * 1000

    val coordinator = StorageSnapshotCoordinator()

    val lowSpace = LowSpaceLatch()

    /** Rebuild the low-space latch from the persisted "already told" flag. */
    fun restoreLowSpace(lowLatched: Boolean) {
        lowSpace.restore(lowLatched)
    }

    /**
     * Refresh the shared inventory (single flight, generation guarded).
     *
     * [force] is for callers that just changed bytes; the freshness window
     * keeps a page re-entry from re-walking a tree that was measured seconds
     * ago. A `SUPERSEDED` result means a cleanup landed mid-scan: the caller
     * keeps the older (still labelled) number rather than a pre-clean one.
     */
    suspend fun refresh(
        context: Context,
        mounts: List<MountedFoldersStore.Entry>? = null,
        force: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): RefreshResult {
        // [storage-reclaim-observation-1201 B] A null list means "ask the app
        // for the current mounts". The provider is registered by MinisApp
        // because this file must also compile in the JVM probe, where MinisApp
        // does not exist. Without this default the mount row was permanently
        // empty: every caller omitted the argument and nothing complained.
        val entries = mounts ?: storageMountProvider?.invoke().orEmpty()
        val readings = mountReadings(entries)
        val result = coordinator.refresh(FRESH_MS, force, now) {
            StorageInventorySampler.sample(context, readings)
        }
        if (result.outcome == RefreshOutcome.SUPERSEDED) {
            AppLogger.info(TAG, "refresh superseded by a storage mutation — keeping the older sample")
        }
        return result
    }

    /**
     * The 30 s device-free reading, evaluated against the low-space latch.
     *
     * Returns the observation so the caller can act on `notifyNow`. An
     * unreadable number (`null`) never recovers the latch — see [LowSpaceLatch].
     */
    fun onHeartbeatFreeBytes(freeBytes: Long?, now: Long = System.currentTimeMillis()): LowSpaceObservation =
        lowSpace.observe(freeBytes, now)
}

/**
 * External (SAF) mounts, described for the Storage page.
 *
 * They are LISTED and never measured: their bytes belong to the user's card or
 * another provider, not to this app, so folding them into the app total would be
 * a lie — and walking them would read files outside the app's own data.
 */
internal fun mountReadings(entries: List<MountedFoldersStore.Entry>): List<StorageMountReading> =
    entries.map { entry ->
        StorageMountReading(
            id = entry.id,
            name = entry.name,
            hostPath = entry.resolvedHostPath,
            writable = entry.effectiveWritable,
            notMeasuredReason = if (entry.resolvedHostPath == null) "unresolved" else "external",
        )
    }

/**
 * How the runtime finds the current SAF mounts.
 *
 * Set once by `MinisApp.onCreate` (it owns the store) rather than referenced
 * here: this file must compile in the JVM probe, where `MinisApp` does not
 * exist. Until it is set the mount row is simply empty — a display-only row
 * losing a line is far better than a startup dependency loop.
 */
internal var storageMountProvider: (() -> List<MountedFoldersStore.Entry>)? = null
