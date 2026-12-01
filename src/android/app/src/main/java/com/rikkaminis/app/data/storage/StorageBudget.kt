package com.rikkaminis.app.data.storage

import android.content.Context
import com.rikkaminis.app.logging.AppLogger
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [feat/storage-budget-loop] The DECIDE edge of the storage loop.
 *
 * Why this exists (2026-10-27): the app could ALREADY measure itself — the
 * Storage Management screen runs the rootfs scanner over the whole tree and
 * every session dir — but that scan only happened when the user opened that
 * screen. `WorkManager`/periodic work: zero hits in the tree. So the loop was
 * SENSE-on-demand → (no DECIDE) → ACT-on-click, and the practical result was a
 * user discovering 14.45 GB of "user data" in Android Settings, where the app's
 * own vocabulary ("Terminal Shell") never appears.
 *
 * This object adds the two cheap pieces:
 *  - a daily, off-main-thread sample (cached in memory + a persisted timestamp
 *    so a process restart doesn't rescan), and
 *  - a budget verdict ([Usage.overBudget]) that a notification and the agent
 *    system prompt can both read.
 *
 * [storage-reclaim-observation-1201 B] The sample no longer walks the tree on
 * its own: it reads the SHARED inventory
 * ([StorageInventorySampler] via [StorageObservationRuntime]), so the agent
 * prompt, the budget notification and the Storage page report one number taken
 * at one time. The old private walk was a second opinion that could disagree
 * with the page, and a failed/truncated walk was indistinguishable from 0 B —
 * [Usage.partial] now carries that fact.
 *
 * Deliberately NOT done here: hard quotas (they would break `apk add` — the
 * core "the agent can install what it needs" experience, and packages have no
 * graceful degradation path) and automatic session deletion (silent data loss).
 * Registered as a negative decision in `shared/backlog.md` §2608.
 */
object StorageBudget {

    const val PREFS = "minis_storage_budget_prefs"
    internal const val KEY_LAST_SAMPLE_AT = "lastSampleAt"
    internal const val KEY_LAST_NOTIFIED_AT = "lastNotifiedAt"
    internal const val KEY_LAST_NOTIFIED_BYTES = "lastNotifiedBytes"
    internal const val KEY_USAGE_APP = "usageAppBytes"
    internal const val KEY_USAGE_SHELL = "usageShellBytes"
    internal const val KEY_USAGE_FREE = "usageFreeBytes"
    internal const val KEY_USAGE_TOTAL = "usageTotalBytes"
    /** 1 when the last sample could not read every domain (a floor, not a total). */
    internal const val KEY_USAGE_PARTIAL = "usagePartial"
    /** The low-space latch: 1 while the user has been told the device is nearly full. */
    internal const val KEY_LOW_SPACE_LATCHED = "lowSpaceLatched"

    /**
     * Warning floor: 6 GiB. A freshly installed app with a bare rootfs sits
     * well under 1 GiB, so 6 GiB means "something accumulated", not "the app
     * is big". Phones with a huge /data get a larger threshold via the 5% arm
     * below, so the warning never fires purely because the partition is large.
     *
     * [storage-reclaim-observation-1201 B] This stays a SOFT, whole-app hint. It
     * is not a failure threshold and must not be conflated with the device
     * low-space signal ([LowSpaceLatch]) — the device can be nearly full while
     * the app sits far under this number.
     */
    internal const val MIN_THRESHOLD_BYTES = 6L * 1024 * 1024 * 1024

    /** Sample at most once per day; the walk is seconds of IO. */
    internal const val SAMPLE_INTERVAL_MS = 24L * 60 * 60 * 1000

    /** Re-notify at most weekly unless the footprint grew by [RENOTIFY_GROWTH_RATIO]. */
    internal const val RENOTIFY_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000
    internal const val RENOTIFY_GROWTH_RATIO = 0.25

    private const val TAG = "StorageBudget"

    data class Usage(
        /** Everything this app owns under /data/data/<pkg> that we can measure. */
        val appBytes: Long,
        /** The Alpine rootfs subset of [appBytes] — the part the agent grows. */
        val shellBytes: Long,
        val freeBytes: Long,
        val totalBytes: Long,
        val sampledAt: Long,
        /**
         * True when at least one domain could not be fully read: [appBytes] is a
         * FLOOR. Consumers must say so instead of presenting it as the total.
         */
        val partial: Boolean = false,
    ) {
        val thresholdBytes: Long get() = thresholdFor(totalBytes)
        val overBudget: Boolean get() = appBytes >= thresholdBytes
        val freeRatio: Float get() = if (totalBytes <= 0L) 1f else freeBytes.toFloat() / totalBytes
    }

    /** 6 GiB floor, or 5% of the data partition when that is larger. */
    internal fun thresholdFor(totalBytes: Long): Long =
        if (totalBytes <= 0L) MIN_THRESHOLD_BYTES else maxOf(MIN_THRESHOLD_BYTES, totalBytes / 20)

    /**
     * Notification gate. First crossing notifies; afterwards a weekly nudge or a
     * 25% growth re-notify. Shrinking back under budget resets silently (the
     * next crossing notifies immediately because [lastNotifiedBytes] is stale —
     * it is only rewritten when a notification is actually posted).
     */
    internal fun shouldNotify(
        now: Long,
        lastNotifiedAt: Long,
        lastNotifiedBytes: Long,
        usage: Usage,
    ): Boolean {
        if (!usage.overBudget) return false
        if (lastNotifiedAt <= 0L) return true
        if (lastNotifiedBytes > 0L &&
            usage.appBytes >= lastNotifiedBytes + (lastNotifiedBytes * RENOTIFY_GROWTH_RATIO).toLong()
        ) {
            return true
        }
        return now - lastNotifiedAt >= RENOTIFY_INTERVAL_MS
    }

    /** Non-null once a sample has been taken in this process. */
    @Volatile
    private var cachedUsage: Usage? = null

    fun cached(): Usage? = cachedUsage

    /** Test seam: lets prompt/notify logic be exercised without a device walk. */
    internal fun setCachedForTest(usage: Usage?) {
        cachedUsage = usage
    }

    /**
     * One line for the agent system prompt — the cheapest of the three fixes
     * and the only one aimed at the actual producer.
     *
     * The agent is what creates the growth (`apk add`, builds, big offload
     * trees), yet it currently has no idea it is eating the user's disk. No IO
     * here: reads the cached sample only, so prompt assembly stays allocation-
     * cheap and byte-stable between the daily samples (prompt caching cares).
     *
     * [storage-reclaim-observation-1201 B] The old over-budget advice told the
     * agent to clean up unknown clone/build trees with `minis-fastio rm -r`.
     * That advice is now wrong on two counts and was replaced:
     *  - `minis-fastio` deletes paths on the HOST side, outside PRoot's
     *    link2symlink bookkeeping, so a faked hard link it removes can leave the
     *    carrier file behind (the reference count lives in the carrier name and
     *    only the guest's own `unlink` updates it);
     *  - "clean up trees you don't recognise" invites deleting the user's data.
     * The line now names the safe action (delete inside the sandbox, with the
     * guest's own tools) and asks the agent to say what is large instead of
     * guessing what is disposable.
     */
    fun promptLine(): String? {
        val u = cachedUsage ?: return null
        return promptLineFor(u)
    }

    /** Pure half of [promptLine] — lets a test feed a sample without the cache. */
    internal fun promptLineForTest(u: Usage): String = promptLineFor(u)

    private fun promptLineFor(u: Usage): String {
        val base = "- App storage: ${fmt(u.appBytes)}${if (u.partial) "+" else ""} used by this app " +
            "(sandbox shell ${fmt(u.shellBytes)}), device free ${fmt(u.freeBytes)}"
        return if (u.overBudget) {
            base + " — OVER the ${fmt(u.thresholdBytes)} budget. If you created large trees " +
                "(clones, builds, fixture dirs, apk caches), remove the ones you created " +
                "INSIDE the sandbox with the guest's own `rm -r`, and tell the user which " +
                "directory is large and what it is. Do not delete directories you did not " +
                "create and cannot identify."
        } else {
            base
        }
    }

    /**
     * Measure once, from the SHARED inventory.
     *
     * [storage-reclaim-observation-1201 B] This used to run its own
     * `RootfsUsageScanner.scan(filesDir)` + a separate database walk, i.e. a
     * second, differently-shaped opinion that could disagree with the Storage
     * page and could not report a partial read. It now reads
     * [StorageObservationRuntime]'s published inventory (refreshing it if it is
     * older than the coordinator's window), so every consumer quotes the same
     * measurement and the same `sampledAt`.
     */
    suspend fun sample(context: Context): Usage = withContext(Dispatchers.IO) {
        val result = StorageObservationRuntime.refresh(context = context, force = true)
        val inventory = result.inventory
        if (inventory != null) {
            usageOf(inventory)
        } else {
            // The coordinator only returns null before the first successful
            // scan; fall back to a direct inventory read so a first-run failure
            // still produces an honest (partial) number rather than nothing.
            usageOf(StorageInventorySampler.sample(context))
        }
    }

    /** Inventory → the prompt/notification shape. Pure; no IO. */
    internal fun usageOf(inventory: StorageInventory): Usage = Usage(
        appBytes = inventory.measuredBytes,
        shellBytes = inventory.domain(StorageDomain.CONTAINER)?.bytes ?: 0L,
        freeBytes = inventory.freeBytes ?: 0L,
        totalBytes = inventory.totalBytes ?: 0L,
        sampledAt = inventory.sampledAt,
        partial = !inventory.complete,
    )

    /**
     * Daily entry point, called from `MinisApp.onCreate` on `applicationScope`.
     * Fail-safe: a failed sample still stamps the timestamp (otherwise a
     * permanently failing walk would retry on every cold start, which is the
     * expensive outcome we are trying to avoid).
     */
    suspend fun runDailyCheck(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val last = prefs.getLong(KEY_LAST_SAMPLE_AT, 0L)
        // [fix/composer-paste-lifecycle F-A-03] Restore BEFORE the freshness
        // gate. The old flow only wrote the in-memory sample on the process
        // that actually sampled, so after the (very common) process recycle
        // every later process read cachedUsage == null and the agent — and the
        // notifier — lost its own bill for the rest of the day.
        if (cachedUsage == null) cachedUsage = restoreUsage(prefs, last)
        // [storage-reclaim-observation-1201 B] The low-space latch also has to
        // survive process death, or a device that stays full re-notifies on
        // every cold start.
        StorageObservationRuntime.restoreLowSpace(prefs.getBoolean(KEY_LOW_SPACE_LATCHED, false))
        if (last > 0L && now - last < SAMPLE_INTERVAL_MS) return
        try {
            val usage = sample(context)
            cachedUsage = usage
            prefs.edit()
                .putLong(KEY_LAST_SAMPLE_AT, now)
                .putLong(KEY_USAGE_APP, usage.appBytes)
                .putLong(KEY_USAGE_SHELL, usage.shellBytes)
                .putLong(KEY_USAGE_FREE, usage.freeBytes)
                .putLong(KEY_USAGE_TOTAL, usage.totalBytes)
                .putBoolean(KEY_USAGE_PARTIAL, usage.partial)
                .apply()
            AppLogger.info(
                TAG,
                "sample app=${fmt(usage.appBytes)}${if (usage.partial) "+" else ""} " +
                    "shell=${fmt(usage.shellBytes)} " +
                    "free=${fmt(usage.freeBytes)}/${fmt(usage.totalBytes)} " +
                    "threshold=${fmt(usage.thresholdBytes)} over=${usage.overBudget}",
            )
            val lastNotifiedAt = prefs.getLong(KEY_LAST_NOTIFIED_AT, 0L)
            val lastNotifiedBytes = prefs.getLong(KEY_LAST_NOTIFIED_BYTES, 0L)
            if (shouldNotify(now, lastNotifiedAt, lastNotifiedBytes, usage)) {
                com.rikkaminis.app.notification.StorageBudgetNotifier.post(context, usage)
                prefs.edit()
                    .putLong(KEY_LAST_NOTIFIED_AT, now)
                    .putLong(KEY_LAST_NOTIFIED_BYTES, usage.appBytes)
                    .apply()
                AppLogger.info(TAG, "over budget — notified ${fmt(usage.appBytes)}")
            }
        } catch (t: Throwable) {
            prefs.edit().putLong(KEY_LAST_SAMPLE_AT, now).apply()
            AppLogger.warning(TAG, "sample failed: ${t.message}")
        }
    }

    /** Persist the low-space latch after a delivered / refused reminder. */
    internal fun persistLowSpaceLatch(context: Context, latched: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_LOW_SPACE_LATCHED, latched)
            .apply()
    }

    /**
     * [fix/composer-paste-lifecycle F-A-03] Rebuild the in-memory sample from
     * the persisted one. Returns null when nothing usable is on file (no
     * sample ever taken, or a failed walk — its timestamp write carries no
     * usage numbers, so `usageTotalBytes` stays 0).
     *
     * Deliberately does NOT check freshness: the caller's 24h gate already
     * decided this sample is the freshest fact we have, and a 20-hour-old
     * bill is still a far better answer than "no idea" for the dozens of
     * processes this app spawns per day.
     */
    private fun restoreUsage(prefs: android.content.SharedPreferences, sampledAt: Long): Usage? =
        usageFromPersisted(
            appBytes = prefs.getLong(KEY_USAGE_APP, 0L),
            shellBytes = prefs.getLong(KEY_USAGE_SHELL, 0L),
            freeBytes = prefs.getLong(KEY_USAGE_FREE, 0L),
            totalBytes = prefs.getLong(KEY_USAGE_TOTAL, 0L),
            sampledAt = sampledAt,
            partial = prefs.getBoolean(KEY_USAGE_PARTIAL, false),
        )

    /**
     * [fix/composer-paste-lifecycle F-A-03] Pure half of the cold-start
     * restore: persisted numbers → the in-memory sample. Returns null when
     * nothing usable is on file (no sample ever taken, or a failed walk — its
     * timestamp write carries no usage numbers, so `totalBytes` stays 0).
     *
     * Deliberately does NOT check freshness: the caller's 24h gate already
     * decided this sample is the freshest fact we have, and a 20-hour-old
     * bill is still a far better answer than "no idea" for the dozens of
     * processes this app spawns per day.
     */
    internal fun usageFromPersisted(
        appBytes: Long,
        shellBytes: Long,
        freeBytes: Long,
        totalBytes: Long,
        sampledAt: Long,
        partial: Boolean = false,
    ): Usage? {
        if (sampledAt <= 0L) return null
        if (totalBytes <= 0L) return null
        return Usage(
            appBytes = appBytes,
            shellBytes = shellBytes,
            freeBytes = freeBytes,
            totalBytes = totalBytes,
            sampledAt = sampledAt,
            partial = partial,
        )
    }

    /** Test-facing formatter (pure; no android.text.format dependency). */
    internal fun fmt(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%d B", bytes)
    }
}
