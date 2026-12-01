package com.rikkaminis.app.sandbox

import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File

/**
 * Computes the REAL on-disk footprint of a directory tree (filesDir/alpine-rootfs
 * for the Storage screen, the app data root for [com.rikkaminis.app.data.storage.StorageInventory]).
 *
 * The old implementation (dir.walkTopDown() + File.isFile + File.length())
 * made the "Terminal Shell" row read far larger than the actual disk usage:
 *
 *  1. File.isFile()/File.length() FOLLOW symlinks — versioned .so symlinks
 *     (e.g. /usr/lib/llvm19/libLLVM.so.19.1, 144MB, referenced from three
 *     paths) were counted once per link.
 *  2. FileTreeWalk also recurses into symlinked DIRECTORIES
 *     (e.g. /usr/lib/jvm/default-jvm -> java-17-openjdk), double-counting
 *     their contents.
 *  3. File.length() returns LOGICAL size; sparse files were counted at
 *     their nominal size instead of the blocks they really occupy.
 *
 * This scanner uses lstat (never follows links), sums st_blocks*512 (real
 * allocated bytes) and dedupes hard links by (st_dev, st_ino). The [Stat]
 * function is pluggable so the walk logic itself is JVM-testable.
 *
 * [storage-reclaim-observation-1201 B] The walk also reports WHY it might be
 * incomplete ([Report.statFailures], [Report.unreadableDirs], [Report.truncated],
 * [Report.missingRoot]): a storage total derived from a partially readable tree
 * is not the same fact as a complete one, and the old code collapsed both into
 * a smaller number. Callers that only want a best-effort size keep using
 * [scan] and ignore the extra fields (they default to "complete").
 */
object RootfsUsageScanner {

    data class Node(
        val dedupeKey: Long?,
        val bytes: Long,
        val isDirectory: Boolean,
    )

    fun interface Stat {
        fun stat(path: String): Node?
    }

    data class Entry(val name: String, val bytes: Long)

    /**
     * Hard bounds for one walk session. `0` means "no bound" for either arm.
     *
     * Why a bound at all: the app data root now contains trees that can be
     * arbitrarily large (a workspace with hundreds of thousands of files). An
     * unbounded walk on the main app process is exactly the allocation storm
     * the Storage page already suffered from; when the budget is hit the walk
     * stops and says so ([Report.truncated]) instead of pretending the rest is
     * zero bytes.
     */
    data class Limits(
        /** Maximum number of entries stat()'ed by the session. */
        val maxEntries: Long = 0L,
        /** Maximum allocated bytes attributed by the session. */
        val maxBytes: Long = 0L,
    )

    data class Report(
        val totalBytes: Long,
        val entries: List<Entry>,
        /** Children whose stat() failed — their bytes are NOT in [totalBytes]. */
        val statFailures: Int = 0,
        /** Directories whose listFiles() returned null — NOT walked. */
        val unreadableDirs: Int = 0,
        /** A [Limits] arm stopped this walk before it finished. */
        val truncated: Boolean = false,
        /** Entries actually visited by this walk. */
        val visitedEntries: Long = 0L,
        /**
         * The root itself does not exist. That is "nothing to measure", which
         * is legitimately 0 bytes (the directory was never created) — it is NOT
         * the same fact as "exists but unreadable".
         */
        val missingRoot: Boolean = false,
    ) {
        /** True when every entry under the root was stat'ed and read. */
        val complete: Boolean
            get() = !truncated && statFailures == 0 && unreadableDirs == 0 && !missingRoot
    }

    /** Android-backed stat: lstat (no follow) + st_blocks*512. */
    fun androidStat(): Stat = Stat { path ->
        try {
            val st: StructStat = Os.lstat(path)
            Node(
                dedupeKey = (st.st_dev shl 32) xor st.st_ino,
                bytes = st.st_blocks * 512L,
                isDirectory = OsConstants.S_ISDIR(st.st_mode),
            )
        } catch (e: Exception) {
            null
        }
    }

    /**
     * One walk session: shares the hard-link dedupe set AND the budget across
     * every [scan] call, so scanning several sibling roots (files/, databases/,
     * cache/) into one breakdown neither double-counts an inode that appears in
     * two roots nor lets each root spend the whole budget again.
     */
    class ScanSession(
        private val limits: Limits = Limits(),
        /** Shared (dev,inode) set; callers scanning disjoint trees may pass one. */
        private val seen: MutableSet<Long> = HashSet(),
    ) {
        var statFailures: Long = 0L
            private set
        var unreadableDirs: Long = 0L
            private set
        var visitedEntries: Long = 0L
            private set
        private var bytesAttributed: Long = 0L
        private var truncated: Boolean = false

        /**
         * Iterative DFS without following symlinks. Files are attributed to the
         * top-level directory they live under (tmp, usr, root, ...) so the
         * Storage screen can show where the space went.
         *
         * A child whose stat fails, a directory whose readdir fails, or the
         * moment either [Limits] arm trips all leave a mark on the returned
         * [Report]: the caller must be able to tell "4 GB" from "≥ 4 GB, the
         * rest was not readable / not visited".
         */
        fun scan(
            root: File,
            stat: Stat,
            /**
             * Top-level child names to skip entirely (not even stat'ed).
             *
             * Exists so the inventory can measure "everything else in filesDir"
             * as one domain without walking the same subtrees a second time:
             * each entry is visited exactly once, either inside a named domain
             * or inside this residual one.
             */
            skipTopLevel: Set<String> = emptySet(),
        ): Report {
            if (!root.exists()) {
                return Report(0L, emptyList(), missingRoot = true)
            }
            val failuresBefore = statFailures
            val unreadableBefore = unreadableDirs
            val visitedBefore = visitedEntries
            val truncatedBefore = truncated
            val totals = LinkedHashMap<String, Long>()
            var total = 0L
            val stack = ArrayDeque<Pair<File, String>>()
            stack.addLast(root to "")
            walk@ while (stack.isNotEmpty()) {
                val (dir, top) = stack.removeLast()
                val children = dir.listFiles()
                if (children == null) {
                    unreadableDirs++
                    continue
                }
                for (child in children) {
                    if (top.isEmpty() && child.name in skipTopLevel) continue
                    if (budgetExhausted()) {
                        truncated = true
                        break@walk
                    }
                    val node = stat.stat(child.absolutePath)
                    if (node == null) {
                        statFailures++
                        continue
                    }
                    visitedEntries++
                    if (node.isDirectory) {
                        stack.addLast(child to (if (top.isEmpty()) child.name else top))
                    } else {
                        val key = node.dedupeKey
                        if (key != null && !seen.add(key)) continue
                        val bucket = if (top.isEmpty()) child.name else top
                        totals[bucket] = (totals[bucket] ?: 0L) + node.bytes
                        total += node.bytes
                        bytesAttributed += node.bytes
                    }
                }
            }
            val entries = totals.entries
                .sortedByDescending { it.value }
                .map { Entry(it.key, it.value) }
            return Report(
                totalBytes = total,
                entries = entries,
                statFailures = (statFailures - failuresBefore).toInt(),
                unreadableDirs = (unreadableDirs - unreadableBefore).toInt(),
                // Once the SESSION's budget is exhausted it stays exhausted: a
                // later root is cut short too. Reporting "not truncated" here
                // (the previous `truncated && !truncatedBefore`) made the next
                // domain read as a complete 0 B — the exact fake zero this
                // report exists to prevent.
                truncated = truncated,
                visitedEntries = visitedEntries - visitedBefore,
                missingRoot = false,
            )
        }

        private fun budgetExhausted(): Boolean {
            val maxEntries = limits.maxEntries
            val maxBytes = limits.maxBytes
            if (maxEntries > 0L && visitedEntries >= maxEntries) return true
            if (maxBytes > 0L && bytesAttributed >= maxBytes) return true
            return false
        }
    }

    /**
     * Best-effort scan of one root, unbounded — the shape every pre-existing
     * caller (StorageBudget, RootfsManager, the Storage screen) already used.
     */
    fun scan(root: File, stat: Stat): Report = ScanSession().scan(root, stat)
}
