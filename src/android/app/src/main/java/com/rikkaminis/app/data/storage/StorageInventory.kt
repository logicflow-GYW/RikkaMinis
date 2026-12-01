package com.rikkaminis.app.data.storage

import com.rikkaminis.app.sandbox.L2S_BACKING_DIR_NAME
import com.rikkaminis.app.sandbox.RootfsUsageScanner
import java.io.File

/**
 * [storage-reclaim-observation-1201 B] ONE measurement of what this app occupies.
 *
 * Why this exists (2026-12-01): the app had three separate answers to "how big
 * am I" — `StorageBudget` (a daily walk of filesDir, feeding the agent prompt
 * and the budget notification), the Storage screen (a richer walk of its own,
 * with its own process-lifetime cache), and `RootfsUsageScanner` callers that
 * each walked whatever subtree they cared about. They could disagree, none of
 * them could say "I could not read this", and a failed or truncated walk was
 * indistinguishable from "0 bytes". The plan review (`PLAN.md` §B) asked for a
 * single model that both the agent and the page read, with the incompleteness
 * made explicit.
 *
 * Deliberate properties:
 *  - **Domains never overlap.** Container (the Alpine rootfs, whose
 *    `.l2s-backing` child is reported as a SUB-item), sessions + media +
 *    database, local shared tree, logs, cache, and one residual "other app
 *    data" domain that holds everything else under `filesDir` — each entry
 *    under `filesDir` is visited exactly once. The L2S child is never added
 *    again.
 *  - **Real allocated bytes.** `lstat` + `st_blocks * 512`, hard links deduped
 *    by `(dev, inode)` across ALL domains through one shared
 *    [RootfsUsageScanner.ScanSession], so a file reachable from two roots is
 *    counted once.
 *  - **Honest incompleteness.** A stat failure, an unreadable directory, a
 *    budget stop or a missing root each leave a mark; a domain that exists but
 *    yielded nothing is [StorageDomainStatus.UNKNOWN], never "0 B".
 *  - **External mounts are listed, never measured, never summed.** Their bytes
 *    are not ours, and walking them would read user files outside app data.
 *
 * No UI, no notification, no deletion lives here — this file only measures.
 */
internal enum class StorageDomain(val key: String) {
    CONTAINER("container"),
    SESSIONS("sessions"),
    SHARED("shared"),
    LOGS("logs"),
    CACHE("cache"),
    OTHER("other"),
    ;

    companion object {
        fun of(key: String): StorageDomain? = entries.firstOrNull { it.key == key }
    }
}

internal enum class StorageDomainStatus {
    /** Every entry was stat'ed and every directory read. */
    MEASURED,

    /** Some bytes measured, some unreadable / not visited — the number is a floor. */
    PARTIAL,

    /** The root exists but nothing could be read: the size is NOT zero, it is unknown. */
    UNKNOWN,

    /** The root does not exist (feature never used / rootfs not installed). A true 0. */
    ABSENT,
}

/** One domain row, or the L2S sub-row of the container. */
internal data class StorageDomainReading(
    val domain: StorageDomain,
    val bytes: Long,
    val status: StorageDomainStatus,
    val statFailures: Int = 0,
    val unreadableDirs: Int = 0,
    val truncated: Boolean = false,
    /** Largest immediate children, biggest first (rootfs: /usr, /tmp…). */
    val breakdown: List<RootfsUsageScanner.Entry> = emptyList(),
    /**
     * True for a sub-item whose bytes are already inside its parent row (the
     * `.l2s-backing` child). Anything that sums domains must skip these.
     */
    val countedInsideParent: Boolean = false,
    /** Stable display key for the sub-item (null for real domains). */
    val subItemKey: String? = null,
) {
    /** A number that may be shown as this domain's size; null when unknown. */
    val displayableBytes: Long? get() = if (status == StorageDomainStatus.UNKNOWN) null else bytes
}

/**
 * An external (SAF) mount. Listed so the user can see it is NOT part of the app
 * total, with no size: measuring it would mean walking a tree outside app data.
 */
internal data class StorageMountReading(
    val id: String,
    val name: String,
    /** Resolved host path, or null when the SAF tree did not resolve. */
    val hostPath: String?,
    val writable: Boolean,
    /** Why there is no number. Always non-null — a mount never carries bytes here. */
    val notMeasuredReason: String,
)

internal data class StorageInventory(
    val domains: List<StorageDomainReading>,
    val mounts: List<StorageMountReading>,
    val sampledAt: Long,
    /** Device partition readings at sample time; null when StatFs itself failed. */
    val freeBytes: Long?,
    val totalBytes: Long?,
    /** The `.l2s-backing` sub-row of the container, when the container has one. */
    val l2sBacking: StorageDomainReading? = null,
) {
    fun domain(domain: StorageDomain): StorageDomainReading? = domains.firstOrNull { it.domain == domain }

    /**
     * Every row the page may render: the six domains plus the L2S child row.
     *
     * Summing MUST go through [measuredBytes], which drops the child; summing
     * this list directly is the double-count this shape exists to make visible.
     */
    val allRows: List<StorageDomainReading> get() = domains + listOfNotNull(l2sBacking)

    /**
     * App-owned bytes we can defend. Sums every rendered row EXCEPT the ones
     * flagged [StorageDomainReading.countedInsideParent] (the L2S child lives
     * inside the container row), so this is never a double-counted figure.
     */
    val measuredBytes: Long get() = allRows.filterNot { it.countedInsideParent }.sumOf { it.bytes }

    /** True when every domain was fully read — [measuredBytes] is then a total. */
    val complete: Boolean
        get() = domains.none {
            it.status == StorageDomainStatus.PARTIAL || it.status == StorageDomainStatus.UNKNOWN
        }

    /** Domains whose bytes are a floor or entirely unknown. */
    val incompleteDomains: List<StorageDomain>
        get() = domains.filter {
            it.status == StorageDomainStatus.PARTIAL || it.status == StorageDomainStatus.UNKNOWN
        }.map { it.domain }

    /**
     * The container holds a `.l2s-backing` at or above the review floor.
     *
     * A "look at this" signal, NOT a reclamation verdict: `PLAN.md` §B is
     * explicit that a large backing is a reason to check, never a reason to
     * delete, and that 1 GiB is a first-version starting point rather than a
     * measured threshold.
     */
    fun l2sNeedsReview(): Boolean {
        val container = domain(StorageDomain.CONTAINER) ?: return false
        val l2s = l2sBacking ?: return false
        return l2s.bytes >= L2S_REVIEW_FLOOR_BYTES &&
            container.status != StorageDomainStatus.ABSENT
    }
}

/** 1 GiB — first-version "start a read-only check" floor for `.l2s-backing`. */
internal const val L2S_REVIEW_FLOOR_BYTES = 1L * 1024 * 1024 * 1024

/**
 * Where each domain lives. Passed in rather than derived from a Context so the
 * whole collection path runs on a plain JVM with temp dirs.
 *
 * [sessions], [media] and [databases] are one logical domain (what "Clear
 * session" and the DB own). [filesDir] is walked once more with every named
 * child skipped, so the [StorageDomain.OTHER] row holds exactly the filesDir
 * bytes no other row claims.
 */
internal data class StorageRoots(
    val container: File,
    val sessions: File,
    val media: File,
    val databases: File,
    val shared: File,
    val logs: File,
    val cache: File,
    val filesDir: File,
) {
    /** Names of the filesDir children that belong to a named domain. */
    fun namedTopLevelChildren(): Set<String> = setOf(
        container.name,
        sessions.name,
        media.name,
        databases.name,
        shared.name,
        logs.name,
    )

    companion object {
        fun of(filesDir: File, cacheDir: File, databaseDir: File?): StorageRoots = StorageRoots(
            container = File(filesDir, "alpine-rootfs"),
            sessions = File(filesDir, "minis-sessions"),
            media = File(filesDir, "media"),
            databases = databaseDir ?: File(filesDir, "databases"),
            shared = File(filesDir, "minis-global"),
            logs = File(filesDir, "logs"),
            cache = cacheDir,
            filesDir = filesDir,
        )
    }
}

/** How many breakdown rows each domain reports (the page shows a short list). */
internal const val INVENTORY_BREAKDOWN_ROWS = 8

internal object StorageInventoryCollector {

    /**
     * Walks every domain once, sharing one dedupe set and one budget.
     *
     * [limits] applies to the WHOLE inventory, not per domain: a single runaway
     * tree must not be able to make the caller pay five times. Hitting it makes
     * the remaining domains PARTIAL/UNKNOWN — which is the point (the page and
     * the prompt then say "partial" instead of showing a smaller number).
     */
    fun collect(
        roots: StorageRoots,
        stat: RootfsUsageScanner.Stat,
        limits: RootfsUsageScanner.Limits = RootfsUsageScanner.Limits(),
        now: Long = System.currentTimeMillis(),
        freeBytes: Long? = null,
        totalBytes: Long? = null,
        mounts: List<StorageMountReading> = emptyList(),
    ): StorageInventory {
        val session = RootfsUsageScanner.ScanSession(limits)

        fun row(domain: StorageDomain, report: RootfsUsageScanner.Report): StorageDomainReading =
            StorageDomainReading(
                domain = domain,
                bytes = report.totalBytes,
                status = statusOf(report),
                statFailures = report.statFailures,
                unreadableDirs = report.unreadableDirs,
                truncated = report.truncated,
                breakdown = report.entries.take(INVENTORY_BREAKDOWN_ROWS),
            )

        val containerReport = session.scan(roots.container, stat)
        val container = row(StorageDomain.CONTAINER, containerReport)
        // The L2S backing is a child of the container: it is pulled out of the
        // breakdown into its own row so the page can show it, and its bytes stay
        // inside [container] (countedInsideParent) — never summed again.
        val l2sEntry = containerReport.entries.firstOrNull { it.name == L2S_BACKING_DIR_NAME }
        val l2s = l2sEntry?.let {
            StorageDomainReading(
                domain = StorageDomain.CONTAINER,
                bytes = it.bytes,
                status = container.status,
                countedInsideParent = true,
                subItemKey = L2S_BACKING_DIR_NAME,
            )
        }
        val containerRow = if (l2sEntry == null) {
            container
        } else {
            container.copy(breakdown = container.breakdown.filterNot { it.name == L2S_BACKING_DIR_NAME })
        }

        // Sessions + their media + the chat database are ONE domain: splitting
        // them invites summing a session twice (its directory + its media tree).
        var sessions = row(StorageDomain.SESSIONS, session.scan(roots.sessions, stat))
        sessions = foldInto(sessions, listOf(session.scan(roots.media, stat)))
        sessions = foldInto(sessions, listOf(session.scan(roots.databases, stat)))

        val shared = row(StorageDomain.SHARED, session.scan(roots.shared, stat))
        val logs = row(StorageDomain.LOGS, session.scan(roots.logs, stat))
        val cache = row(StorageDomain.CACHE, session.scan(roots.cache, stat))
        // Residual: everything under filesDir that no named row above claimed.
        // Skip-by-name means those subtrees are never stat'ed twice.
        val other = row(
            StorageDomain.OTHER,
            session.scan(roots.filesDir, stat, skipTopLevel = roots.namedTopLevelChildren()),
        )

        return StorageInventory(
            domains = listOf(containerRow, sessions, shared, logs, cache, other),
            mounts = mounts,
            sampledAt = now,
            freeBytes = freeBytes,
            totalBytes = totalBytes,
            l2sBacking = l2s,
        )
    }

    /**
     * Folds an extra report into one row. Bytes add; the status is RECOMPUTED
     * from the whole set (see [combineStatus]) rather than rank-maxed, because
     * "absent" is a true zero — it must not be able to outrank a measured row,
     * and a measured row must not outrank an unreadable one.
     */
    internal fun foldInto(
        row: StorageDomainReading,
        extras: List<RootfsUsageScanner.Report>,
    ): StorageDomainReading {
        if (extras.isEmpty()) return row
        var bytes = row.bytes
        var failures = row.statFailures
        var unreadable = row.unreadableDirs
        var truncated = row.truncated
        val statuses = mutableListOf(row.status)
        for (report in extras) {
            bytes += report.totalBytes
            failures += report.statFailures
            unreadable += report.unreadableDirs
            truncated = truncated || report.truncated
            statuses += statusOf(report)
        }
        return row.copy(
            bytes = bytes,
            status = combineStatus(statuses),
            statFailures = failures,
            unreadableDirs = unreadable,
            truncated = truncated,
        )
    }

    internal fun statusOf(report: RootfsUsageScanner.Report): StorageDomainStatus = when {
        report.missingRoot -> StorageDomainStatus.ABSENT
        // Nothing visited and something went wrong: the tree exists but we
        // learned nothing about it. Reporting 0 B here is the exact bug this
        // status exists to prevent.
        report.visitedEntries == 0L &&
            (report.statFailures > 0 || report.unreadableDirs > 0 || report.truncated) ->
            StorageDomainStatus.UNKNOWN
        !report.complete -> StorageDomainStatus.PARTIAL
        else -> StorageDomainStatus.MEASURED
    }

    /**
     * The worst arm across a folded set, with one deliberate exception: ABSENT
     * (a true zero — the directory was never created) never degrades a row that
     * another member measured. A row is only ABSENT when EVERY member is.
     */
    internal fun combineStatus(statuses: List<StorageDomainStatus>): StorageDomainStatus = when {
        statuses.isEmpty() -> StorageDomainStatus.ABSENT
        statuses.any { it == StorageDomainStatus.UNKNOWN } -> StorageDomainStatus.UNKNOWN
        statuses.any { it == StorageDomainStatus.PARTIAL } -> StorageDomainStatus.PARTIAL
        statuses.any { it == StorageDomainStatus.MEASURED } -> StorageDomainStatus.MEASURED
        else -> StorageDomainStatus.ABSENT
    }
}
