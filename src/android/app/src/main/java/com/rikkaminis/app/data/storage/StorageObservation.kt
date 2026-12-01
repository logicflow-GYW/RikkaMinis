package com.rikkaminis.app.data.storage

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * [storage-reclaim-observation-1201 B] The two SENSE/DECIDE edges that were
 * missing around storage, kept free of Android types so both run on a plain JVM.
 *
 * 1. [StorageRefreshGeneration] + [StorageSnapshotCoordinator] — ONE published
 *    inventory plus a refresh generation. `PLAN.md` §B requires that a scan
 *    started BEFORE a cleanup can never publish over the sample taken after it,
 *    that concurrent readers share one scan (single flight), and that a failure
 *    shows up as stale/partial instead of being papered over by re-publishing
 *    the old number as if it were new.
 *
 * 2. [LowSpaceLatch] — device free space is a DIFFERENT risk from "the app is
 *    over its soft budget": the device can have 64 MiB left while the app sits
 *    far under `max(6 GiB, partition/20)`. It gets its own hysteresis (fire at
 *    <= 2 GiB, re-arm at >= 3 GiB) so a device hovering on the line does not
 *    notify on every 30 s heartbeat, and an unreadable reading is UNKNOWN —
 *    never "recovered", which would silently re-arm the notification.
 */

/** Fire the low-space reminder at or below this (inclusive). */
internal const val LOW_SPACE_FLOOR_BYTES = 2L * 1024 * 1024 * 1024

/** Re-arm once free space is back at or above this (inclusive); band = 2–3 GiB. */
internal const val LOW_SPACE_REARM_BYTES = 3L * 1024 * 1024 * 1024

/**
 * Minimum spacing between delivery attempts while the device stays LOW and the
 * last attempt was not delivered. The heartbeat runs every 30 s; without this a
 * disabled notification channel would be retried 2,880 times a day.
 */
internal const val LOW_SPACE_NOTIFY_RETRY_MS = 60L * 60 * 1000

/**
 * Process-wide storage refresh generation.
 *
 * Bumped by every KNOWN mutation of app-owned bytes — before the mutation, so a
 * scan already walking is doomed to be dropped rather than publish a pre-change
 * total after the change. Readers snapshot [current] before a scan and compare
 * after it; [StorageSnapshotCoordinator] does this for the inventory, and the
 * Storage page does the same for its own (larger, per-session) snapshot.
 *
 * A plain object rather than a constructor-injected value on purpose: the
 * mutation sites live in three unrelated UI/ViewModel files that already call
 * `invalidateStorageSnapshot()`, and threading a generation through them would
 * be a wider change than the bug deserves.
 */
internal object StorageRefreshGeneration {
    @Volatile
    private var generation: Long = 0L

    fun current(): Long = generation

    /** Invalidates everything measured so far; returns the new generation. */
    fun bump(): Long = synchronized(this) {
        generation += 1
        generation
    }

    /** Test seam — only tests may move it backwards. */
    internal fun resetForTest(value: Long = 0L) {
        synchronized(this) { generation = value }
    }
}

internal enum class LowSpaceState {
    /** No readable reading yet, or the last read failed. */
    UNKNOWN,

    /** Free space is at or above the re-arm line. */
    NORMAL,

    /** Free space is at or below the floor. */
    LOW,
}

internal data class LowSpaceObservation(
    val state: LowSpaceState,
    val freeBytes: Long?,
    val sampledAt: Long,
    /** True exactly once per crossing: the caller should try to notify now. */
    val notifyNow: Boolean,
    /** True when the previous reading was LOW and this one is back at/over the re-arm line. */
    val recoveredNow: Boolean = false,
)

/**
 * Hysteresis latch for the low-space signal.
 *
 * Truth table (inclusive on both boundaries, per the task book):
 *  - `free <= 2 GiB` and not yet notified → LOW, notify.
 *  - `free <= 2 GiB` and already notified → LOW, silent.
 *  - `2 GiB < free < 3 GiB` → keep the previous state: a reading inside the
 *    band never recovers a LOW device and never re-arms one.
 *  - `free >= 3 GiB` → NORMAL, re-arm (`recoveredNow` when it was LOW).
 *  - `free == null` (permission refused / StatFs threw) → UNKNOWN, and the
 *    latch is left exactly as it was: an unreadable number is not evidence of
 *    recovery.
 *
 * [notified] ("the user has been told") is deliberately separate from the state
 * so a caller whose post was refused can clear it again ([markNotDelivered]).
 * [retryMs] then throttles the retry: the heartbeat fires every 30 s, and a
 * disabled notification channel must not turn into 2,880 `notify()` attempts a
 * day — the reminder stays owed, it just does not hammer.
 */
internal class LowSpaceLatch(
    private val floorBytes: Long = LOW_SPACE_FLOOR_BYTES,
    private val rearmBytes: Long = LOW_SPACE_REARM_BYTES,
    private val retryMs: Long = LOW_SPACE_NOTIFY_RETRY_MS,
) {
    private var state: LowSpaceState = LowSpaceState.UNKNOWN
    private var notified: Boolean = false
    private var lastAttemptAt: Long = 0L

    val currentState: LowSpaceState get() = state
    val currentNotified: Boolean get() = notified

    fun observe(freeBytes: Long?, now: Long): LowSpaceObservation {
        if (freeBytes == null) {
            // Deliberately does NOT touch state/notified.
            return LowSpaceObservation(LowSpaceState.UNKNOWN, null, now, notifyNow = false)
        }
        if (freeBytes >= rearmBytes) {
            val wasLow = state == LowSpaceState.LOW
            state = LowSpaceState.NORMAL
            notified = false
            lastAttemptAt = 0L
            return LowSpaceObservation(
                state = LowSpaceState.NORMAL,
                freeBytes = freeBytes,
                sampledAt = now,
                notifyNow = false,
                recoveredNow = wasLow,
            )
        }
        if (freeBytes <= floorBytes) {
            val fire = !notified && (lastAttemptAt == 0L || now - lastAttemptAt >= retryMs)
            state = LowSpaceState.LOW
            if (fire) {
                notified = true
                lastAttemptAt = now
            }
            return LowSpaceObservation(
                state = LowSpaceState.LOW,
                freeBytes = freeBytes,
                sampledAt = now,
                notifyNow = fire,
            )
        }
        // Inside the 2–3 GiB band: hysteresis, never fire and never un-fire.
        return LowSpaceObservation(
            state = if (state == LowSpaceState.UNKNOWN) LowSpaceState.NORMAL else state,
            freeBytes = freeBytes,
            sampledAt = now,
            notifyNow = false,
        )
    }

    /**
     * The caller could not deliver (notifications disabled / notify refused).
     * Keeps the reminder owed — [lastAttemptAt] stays set, so the next attempt
     * waits out [retryMs] instead of retrying on every heartbeat.
     */
    fun markNotDelivered() {
        if (state == LowSpaceState.LOW) notified = false
    }

    /** Restore across process death from the persisted "already told" fact. */
    fun restore(lowLatched: Boolean, now: Long = 0L) {
        notified = lowLatched
        state = if (lowLatched) LowSpaceState.LOW else LowSpaceState.UNKNOWN
        // A restored latch already told the user: no retry clock is needed.
        lastAttemptAt = if (lowLatched) now else 0L
    }
}

internal enum class RefreshOutcome {
    /** This call performed the scan and published it. */
    PUBLISHED,

    /** Another call's scan (still current) answered — no second walk. */
    COALESCED,

    /** The generation advanced during both attempts: the result was dropped. */
    SUPERSEDED,
}

internal data class RefreshResult(
    val inventory: StorageInventory?,
    val outcome: RefreshOutcome,
    val generation: Long,
)

/**
 * One published inventory, guarded by [StorageRefreshGeneration].
 *
 * The invariant that matters: a scan may only publish if the generation is
 * still the one it saw when it STARTED. A cleanup bumps the generation before
 * mutating, so anything already walking is dropped; its own post-clean refresh
 * then publishes normally. Without this, a slow pre-clean scan returning late
 * overwrote the fresh number with the pre-clean one.
 *
 * Single flight is the [Mutex]: a second caller arriving during a scan waits,
 * then finds the published generation current and returns [RefreshOutcome.COALESCED]
 * instead of walking the same tree again.
 */
internal class StorageSnapshotCoordinator {

    private val mutex = Mutex()

    @Volatile
    private var published: StorageInventory? = null

    @Volatile
    private var publishedGeneration: Long = -1L

    @Volatile
    private var publishedAt: Long = 0L

    @Volatile
    private var scans: Long = 0L

    /** Last successfully published inventory (may be older than the generation). */
    fun published(): StorageInventory? = published

    /** True when [published] predates the last invalidation — render it as stale. */
    fun isStale(): Boolean = published != null && publishedGeneration != StorageRefreshGeneration.current()

    /** How many walks this process actually performed (coalesced calls excluded). */
    fun scanCount(): Long = scans

    /**
     * Returns a fresh inventory, scanning at most once per [maxAgeMs] window.
     *
     * [now] is a parameter (not a clock read) so the freshness window is
     * testable; [scan] receives the generation captured at its start.
     */
    suspend fun refresh(
        maxAgeMs: Long,
        force: Boolean,
        now: Long,
        scan: suspend (generation: Long) -> StorageInventory,
    ): RefreshResult = mutex.withLock {
        val current = StorageRefreshGeneration.current()
        val cached = published
        if (!force && cached != null && publishedGeneration == current && now - publishedAt <= maxAgeMs) {
            return@withLock RefreshResult(cached, RefreshOutcome.COALESCED, current)
        }
        // Two attempts at most: a generation that keeps moving means a cleanup
        // loop is running, and spinning here would be worse than reporting
        // SUPERSEDED (the caller keeps its stale-but-labelled number).
        repeat(2) {
            val startGeneration = StorageRefreshGeneration.current()
            val scanned = scan(startGeneration)
            if (startGeneration == StorageRefreshGeneration.current()) {
                published = scanned
                publishedGeneration = startGeneration
                publishedAt = now
                scans += 1
                return@withLock RefreshResult(scanned, RefreshOutcome.PUBLISHED, startGeneration)
            }
        }
        RefreshResult(published, RefreshOutcome.SUPERSEDED, StorageRefreshGeneration.current())
    }

    /** Test seam: seed a published inventory without walking anything. */
    internal fun seedForTest(inventory: StorageInventory, at: Long) {
        published = inventory
        publishedGeneration = StorageRefreshGeneration.current()
        publishedAt = at
    }

    internal fun resetForTest() {
        published = null
        publishedGeneration = -1L
        publishedAt = 0L
        scans = 0L
    }
}
