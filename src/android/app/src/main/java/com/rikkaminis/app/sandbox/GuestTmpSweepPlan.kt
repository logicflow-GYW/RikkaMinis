package com.rikkaminis.app.sandbox

import java.io.File
import java.nio.file.Files

/**
 * [P2-guest-tmp-reclaim] Pure predicates behind [ExecutionCoordinator]'s
 * guest-rootfs temp sweeper.
 *
 * Top-level (not object members) so the JVM test can exercise them without
 * loading [ExecutionCoordinator], which depends on `android.content.Context`
 * and `android.os.Debug` — same extraction shape as
 * [internalShouldRetryCommand] / [shouldContinueNativeReclaim].
 */

/**
 * True when a temp entry is old enough for the sweeper to remove.
 *
 * [lastModified] is epoch millis; `0` means "unknown" on some filesystems and
 * is treated as aged (the entry is definitely not being written right now),
 * matching the conservative-on-purpose direction of the neighbouring orphan
 * reaper's mtime gate.
 */
internal fun internalGuestTmpIsAged(lastModified: Long, now: Long, maxAgeMs: Long): Boolean {
    if (lastModified <= 0L) return true
    return now - lastModified >= maxAgeMs
}

/**
 * True when a failed deletion should be retried by descending into [isDirectory]
 * and re-applying the age gate to its children.
 *
 * A symlink is never descended into: the link itself is the entry we failed to
 * unlink, and walking through it would put the target's files under the age
 * gate (deleting files outside the temp dir). A plain file has nothing to
 * descend into.
 */
internal fun internalGuestTmpShouldDescend(isDirectory: Boolean, isSymbolicLink: Boolean): Boolean =
    isDirectory && !isSymbolicLink

/**
 * [guest-tmp-keep-marker] Marker file that pins a guest-temp entry against the
 * sweeper, e.g. `/tmp/my-workspace/.minis-keep`.
 *
 * Deliberately NOT `.keep`: git repos and tar layouts ship `.keep`/`.gitkeep`
 * of their own, so a generic name would pin unrelated directories by accident
 * and leak the space the sweeper exists to reclaim. The name has to be one
 * nobody creates without meaning it.
 *
 * Honoured only at the top level of an entry: a marker nested inside a
 * checkout does not pin the checkout, which keeps "what is pinned?" answerable
 * by looking at `/tmp` alone.
 */
internal const val GUEST_TMP_KEEP_MARKER = ".minis-keep"

/** [guest-tmp-keep-marker] True when [entry] carries the pin marker. */
internal fun internalGuestTmpIsPinned(entry: File): Boolean =
    File(entry, GUEST_TMP_KEEP_MARKER).exists()

/**
 * [guest-tmp-activity-probe] Depth budget for [internalGuestTmpProbeActivity].
 *
 * The probe reads the children of every directory it dequeues, so this reaches
 * paths up to `GUEST_TMP_ACTIVITY_MAX_DEPTH + 1` components below the entry:
 * 3 covers a checkout's `.git/index` (two down) and a build's object dirs
 * (three down).
 *
 * [guest-tmp-unknown-retention] A directory sitting AT the budget that still
 * holds subdirectories is reported as UNKNOWN, not as "nothing recent", so the
 * bound no longer doubles as a licence to delete. Raising it is not the fix for
 * that (a deeper tree just moves the frontier); keeping the entry is.
 */
internal const val GUEST_TMP_ACTIVITY_MAX_DEPTH = 3

/**
 * [guest-tmp-activity-probe] Cap on how many directories one probe may open,
 * which keeps a sweep over a huge tree flat on its 60 s cadence.
 *
 * [guest-tmp-unknown-retention] Running out of budget with directories still
 * queued is reported as UNKNOWN (kept); running out exactly as the queue
 * empties is complete. The cap therefore bounds the probe, not the verdict.
 */
internal const val GUEST_TMP_ACTIVITY_MAX_ENTRIES = 1024

/**
 * [guest-tmp-unknown-retention] Why a probe could NOT prove that nothing inside
 * an entry was written after the age gate.
 *
 * The probe is bounded on purpose (depth + directory budget), so its answer is
 * sometimes a guess. Until this type existed the guess had the same shape as a
 * real answer: `0` meant both "walked everything, it is all old" and "stopped
 * early, did not look". The sweeper deleted on both, so a live tree whose only
 * recent write sat past the bound was reaped mid-use — the same defect class as
 * the one [internalGuestTmpNewestActivityMs] was written for, one level down.
 *
 * Enumerated (not a boolean) because "why did this survive a sweep?" has to be
 * answerable from one log line, and because the three cases have different
 * fixes: depth and budget are policy, a read failure is the filesystem.
 */
internal enum class GuestTmpActivityUnknown {
    /** A directory at the depth budget still held subdirectories — their contents were never looked at. */
    DEPTH_BOUND,

    /** The directory budget ran out while directories were still queued. */
    ENTRY_BUDGET,

    /** `listFiles` / `lstat` / type could not be read, so the subtree is unproven. */
    READ_FAILURE,
}

/**
 * [guest-tmp-unknown-retention] Result of one activity probe: the newest mtime
 * it observed PLUS whether it finished looking.
 *
 * [unknownReasons] empty == every descendant inside [root] was observed, which
 * is what makes [GuestTmpActivityVerdict.EXPIRED] mean "provably idle" instead
 * of "I stopped looking".
 */
internal data class GuestTmpActivityProbe(
    val newestActivityMs: Long,
    val unknownReasons: Set<GuestTmpActivityUnknown> = emptySet(),
) {
    val complete: Boolean get() = unknownReasons.isEmpty()
}

/**
 * [guest-tmp-unknown-retention] Three-state answer for one aged candidate.
 *
 * [ACTIVE] is decided first and wins over an incomplete walk: a recent write is
 * proof of life no matter how much of the tree went unread. [EXPIRED] is only
 * reachable when the walk was complete, so "delete" now means "provably idle".
 */
internal enum class GuestTmpActivityVerdict { ACTIVE, EXPIRED, UNKNOWN }

/**
 * [guest-tmp-activity-probe] Newest mtime (epoch millis) inside [root],
 * breadth-first, stopping after [maxDepth] levels or [maxEntries] directories,
 * together with the reasons (if any) the walk could not finish.
 * `0` means "nothing observed" and by itself no longer implies "nothing recent":
 * read [complete] / [internalGuestTmpActivityVerdict] with it.
 *
 * WHY this exists: the age gate reads the entry's OWN mtime, and a directory's
 * mtime only changes when an entry is added or removed *directly inside it*.
 * Everything that writes within a directory — `git commit`, `git checkout`,
 * appending to a file, a build dropping objects into `build/` — leaves the
 * parent's mtime untouched. An hours-old work tree that is being actively used
 * therefore looks exactly like abandoned junk and was reaped mid-use (a 214 MB
 * clone was deleted at the one-hour mark while commits were being made inside
 * it).
 *
 * WHY bounded: the caller runs this for every candidate on a 60 s cadence, and
 * an unbounded walk of a large tree is the scan-storm shape this codebase
 * avoids elsewhere (cf. the storage screen's cached-rootfs-scan note). Depth 3
 * covers the shapes that matter — a checkout's `.git/index` is two levels down,
 * a build's object dirs three — and the entry cap keeps the worst case flat.
 *
 * [guest-tmp-unknown-retention] Being bounded USED to be paid for by guessing
 * ("best effort"), which deleted trees whose live write sat past the bound. The
 * guess is now reported instead: hitting either bound, or failing to read a
 * directory / entry type, adds to [GuestTmpActivityProbe.unknownReasons] and
 * the caller keeps the entry. Deliberately not "widen the walk until sure" —
 * that trades an on-cadence scan storm for the safety of a directory nobody is
 * waiting on.
 */
internal fun internalGuestTmpProbeActivity(root: File, maxDepth: Int, maxEntries: Int): GuestTmpActivityProbe {
    if (maxEntries <= 0) {
        return GuestTmpActivityProbe(0L, setOf(GuestTmpActivityUnknown.ENTRY_BUDGET))
    }
    var newest = 0L
    var visited = 0
    val unknown = mutableSetOf<GuestTmpActivityUnknown>()
    val queue = ArrayDeque<Pair<File, Int>>()
    queue.add(root to 0)
    var budgetExhausted = false
    while (queue.isNotEmpty()) {
        // Checked BEFORE dequeuing the next directory, so a walk that lands
        // exactly on [maxEntries] with an empty queue counts as complete. Only a
        // directory we had to leave unopened is a reason to keep the entry.
        if (visited >= maxEntries) {
            budgetExhausted = true
            break
        }
        val (dir, depth) = queue.removeFirst()
        visited++
        val children = runCatching { dir.listFiles() }.getOrNull()
        if (children == null) {
            // Children of [dir] are unproven; its own mtime was recorded when it
            // was enqueued, so `newest` is still the best lower bound.
            unknown.add(GuestTmpActivityUnknown.READ_FAILURE)
            continue
        }
        for (child in children) {
            // [meta1028 D3-F05] MAX of the entry's own (lstat) mtime and the
            // followed (stat) mtime. lstat alone would under-report a live
            // write that arrives through an old symlink (build dirs whose
            // `obj -> ../real-obj` link was created once and never touched);
            // stat alone under-reports a fresh link to an old target and
            // reports 0 for a dangling one. Taking both keeps this probe at
            // least as conservative as before, which is the only safe
            // direction for a probe whose answer means "leave it alone".
            val statMtime = runCatching { child.lastModified() }.getOrDefault(0L)
            val attrs = runCatching {
                Files.readAttributes(
                    child.toPath(),
                    java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS,
                )
            }.getOrNull()
            val mtime = maxOf(attrs?.lastModifiedTime()?.toMillis() ?: 0L, statMtime)
            if (mtime > newest) newest = mtime
            if (attrs == null) {
                // Same number as the old `internalGuestTmpEntryMtimeMs` fallback
                // (0 on lstat failure), but the type is now unproven: this could
                // be a directory full of live files, so say so instead of
                // pretending the child was a plain file.
                unknown.add(GuestTmpActivityUnknown.READ_FAILURE)
                continue
            }
            // Never follow a link: it is unlinked as a link, and walking it would
            // put files outside the entry under the age gate.
            if (attrs.isSymbolicLink || !attrs.isDirectory) continue
            if (depth >= maxDepth) {
                // We looked at this directory's children (their own mtimes are
                // above) but not at what is INSIDE them.
                unknown.add(GuestTmpActivityUnknown.DEPTH_BOUND)
                continue
            }
            queue.add(child to (depth + 1))
        }
    }
    if (budgetExhausted) unknown.add(GuestTmpActivityUnknown.ENTRY_BUDGET)
    return GuestTmpActivityProbe(newest, unknown.toSet())
}

/**
 * [guest-tmp-activity-probe] Two-state view of [internalGuestTmpProbeActivity].
 *
 * Kept because the HOST half of the sweep (`PROOT_TMP_DIR`) still decides on
 * "aged and nothing recent", and its 5-minute window is two orders of magnitude
 * longer than a proot launch. Callers deciding about guest `/tmp` must use
 * [internalGuestTmpDecideCandidate] instead: this function silently drops
 * [GuestTmpActivityProbe.complete] and is exactly the shape of the bug.
 */
internal fun internalGuestTmpNewestActivityMs(root: File, maxDepth: Int, maxEntries: Int): Long =
    internalGuestTmpProbeActivity(root, maxDepth, maxEntries).newestActivityMs

/**
 * [guest-tmp-unknown-retention] Verdict for one probe. Read the order: ACTIVE
 * wins over UNKNOWN (a recent write is proof regardless of coverage), and
 * EXPIRED requires a complete walk.
 */
internal fun internalGuestTmpActivityVerdict(
    probe: GuestTmpActivityProbe,
    now: Long,
    maxAgeMs: Long,
): GuestTmpActivityVerdict {
    if (internalGuestTmpLooksLive(probe.newestActivityMs, now, maxAgeMs)) return GuestTmpActivityVerdict.ACTIVE
    if (!probe.complete) return GuestTmpActivityVerdict.UNKNOWN
    return GuestTmpActivityVerdict.EXPIRED
}

/** [guest-tmp-unknown-retention] What the guest sweep does with one AGED candidate. */
internal enum class GuestTmpReclaim { DELETE, KEEP }

/**
 * [guest-tmp-unknown-retention] Decision for one aged guest-tmp candidate, plus
 * the reasons it was kept unproven so the caller can count them.
 */
internal data class GuestTmpCandidateDecision(
    val reclaim: GuestTmpReclaim,
    val unknownReasons: Set<GuestTmpActivityUnknown> = emptySet(),
)

/**
 * [guest-tmp-unknown-retention] The guest `/tmp` reap decision for one entry
 * that already passed the age gate.
 *
 * Only [GuestTmpReclaim.DELETE] may reach the deleter, and it is returned only
 * when the entry is either not a directory (nothing inside to be live) or a
 * directory whose whole tree was observed and is older than [maxAgeMs]. A pin
 * marker keeps it; a link is deleted as a link without judging its target; an
 * unreadable type or an incomplete walk keeps it and reports why.
 *
 * Not a concurrency guarantee: a writer can still start between this decision
 * and the delete. That race predates this function and is why the sweep only
 * runs when no shell is mid-command; the three-state answer shrinks the window,
 * it does not close it.
 */
internal fun internalGuestTmpDecideCandidate(
    child: File,
    isSymbolicLink: Boolean,
    now: Long,
    maxAgeMs: Long,
    maxDepth: Int = GUEST_TMP_ACTIVITY_MAX_DEPTH,
    maxEntries: Int = GUEST_TMP_ACTIVITY_MAX_ENTRIES,
): GuestTmpCandidateDecision {
    if (isSymbolicLink) return GuestTmpCandidateDecision(GuestTmpReclaim.DELETE)
    if (internalGuestTmpIsPinned(child)) return GuestTmpCandidateDecision(GuestTmpReclaim.KEEP)
    val isDirectory = runCatching {
        Files.readAttributes(
            child.toPath(),
            java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        ).isDirectory
    }.getOrNull() ?: return GuestTmpCandidateDecision(
        GuestTmpReclaim.KEEP,
        setOf(GuestTmpActivityUnknown.READ_FAILURE),
    )
    if (!isDirectory) return GuestTmpCandidateDecision(GuestTmpReclaim.DELETE)
    val probe = internalGuestTmpProbeActivity(child, maxDepth, maxEntries)
    return when (internalGuestTmpActivityVerdict(probe, now, maxAgeMs)) {
        GuestTmpActivityVerdict.ACTIVE -> GuestTmpCandidateDecision(GuestTmpReclaim.KEEP)
        GuestTmpActivityVerdict.UNKNOWN -> GuestTmpCandidateDecision(GuestTmpReclaim.KEEP, probe.unknownReasons)
        GuestTmpActivityVerdict.EXPIRED -> GuestTmpCandidateDecision(GuestTmpReclaim.DELETE)
    }
}

/**
 * [guest-tmp-unknown-retention] One sweep's count of entries kept because their
 * activity could not be proven, bucketed by reason.
 *
 * Exists so the sweeper can say "kept 37: DEPTH_BOUND=35, READ_FAILURE=2" in ONE
 * line per tick instead of one line per entry — the sweep runs every 60 s over
 * up to hundreds of candidates, and a per-entry log would be the scan-storm of
 * logging. Also the reason the breakdown is a count and not a name list: at that
 * cadence nobody reads names, but a rising total is a signal.
 */
internal class GuestTmpSweepTally {
    private val unknownByReason = LinkedHashMap<GuestTmpActivityUnknown, Int>()

    /**
     * Entries kept, not reasons: one entry that hit both the depth and a read
     * failure is still one entry, or the log line would overstate the leak.
     */
    var keptUnknown: Int = 0
        private set

    fun recordKeptUnknown(reasons: Set<GuestTmpActivityUnknown>) {
        if (reasons.isEmpty()) return
        keptUnknown++
        for (reason in reasons) unknownByReason[reason] = (unknownByReason[reason] ?: 0) + 1
    }

    /** `"DEPTH_BOUND=35, READ_FAILURE=2"`; empty breakdown when nothing was kept. */
    fun unknownBreakdown(): String = unknownByReason.entries.joinToString(", ") { "${it.key}=${it.value}" }

    /**
     * The one-line summary this sweep would log, or `""` when nothing was kept.
     * Same text every tick for a stable `/tmp`, which is exactly what
     * [internalGuestTmpShouldLogKept] de-duplicates.
     */
    fun summary(): String = if (keptUnknown > 0) "$keptUnknown (${unknownBreakdown()})" else ""
}

/**
 * [guest-tmp-unknown-retention] True when this sweep's "kept unproven" summary
 * deserves an INFO line: the first time it appears, and whenever the numbers
 * change.
 *
 * WHY: the condition that produces it is PERSISTENT (a deep tree stays deep), so
 * a 60 s cadence would print the same line 1440 times a day and drown the
 * removals it sits next to. The information that matters is "this started" and
 * "this changed"; the steady state is implied by the last line. Recovering from
 * `""` (nothing kept) resets the memory, so a recurrence is announced again.
 */
internal fun internalGuestTmpShouldLogKept(previousSummary: String?, currentSummary: String): Boolean =
    currentSummary.isNotEmpty() && currentSummary != previousSummary

/**
 * [guest-tmp-activity-probe] True when [newestActivityMs] is recent enough that
 * the entry has to be treated as in use.
 *
 * Boundary mirrors [internalGuestTmpIsAged] exactly: an mtime exactly
 * [maxAgeMs] old is aged and therefore NOT live, so the two predicates never
 * disagree about the same timestamp.
 */
internal fun internalGuestTmpLooksLive(newestActivityMs: Long, now: Long, maxAgeMs: Long): Boolean =
    newestActivityMs > 0L && now - newestActivityMs < maxAgeMs

/**
 * [WAVE-1118 R3-F02] Age gate for the HOST half of the temp sweep
 * (`<cache>/proot-tmp`, i.e. `PROOT_TMP_DIR`).
 *
 * The guest half has been age-gated since `[P2-guest-tmp-reclaim]`; the host
 * half reaped on sight. That asymmetry was the whole defect: `PROOT_TMP_DIR` is
 * proot's own scratch directory, shared by three consumers (`PersistentShell`,
 * `TerminalSession`, `RootfsManager`'s apk-repair subprocess) whose liveness the
 * sweeper's `isBusy` gate only covers for the first one. An age gate makes the
 * sweep safe for all three without importing their state here.
 *
 * Five minutes: two orders of magnitude longer than a proot launch, so nothing
 * a live proot is using can be inside the window, and short enough that junk
 * still leaves on the first sweep after a command rather than after a session.
 */
internal const val PROOT_TMP_HOST_MAX_AGE_MS = 5 * 60_000L

/**
 * [WAVE-1118 R3-F02] True when one host `proot-tmp` entry may be deleted: it is
 * old enough AND nothing inside it looks live.
 *
 * Split out (rather than inlined at the call site) because both halves are
 * silent-failure shaped: a sweep that drops the age gate and one that drops the
 * activity probe look identical in production — an empty directory either way —
 * and only a truth table distinguishes them.
 */
internal fun internalProotTmpEntryReapable(
    mtimeMs: Long,
    nowMs: Long,
    stillInUse: Boolean,
): Boolean = internalGuestTmpIsAged(mtimeMs, nowMs, PROOT_TMP_HOST_MAX_AGE_MS) && !stillInUse

/**
 * [meta1028 D3-F05] The entry's OWN mtime (epoch millis), i.e. `lstat`, not
 * `stat`.
 *
 * WHY it matters: `java.io.File.lastModified()` follows symlinks. A dangling
 * link reports `0` (which [internalGuestTmpIsAged] reads as "definitely aged")
 * and a link to an old binary reports the TARGET's mtime — so a link created
 * a second ago was aged-out on its first sweep and silently deleted between
 * two commands (a build's `/tmp/lock -> …`, or any `ln -s` a script relies
 * on). The link's own timestamp is the only one that answers "when was this
 * ENTRY last touched", which is what the age gate is asking.
 *
 * `Files.readAttributes(…, NOFOLLOW_LINKS)` also reports 0 when the parent
 * directory refuses to answer, which keeps the aged-on-unknown direction.
 */
internal fun internalGuestTmpEntryMtimeMs(path: java.nio.file.Path): Long =
    runCatching {
        java.nio.file.Files
            .readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            .lastModifiedTime()
            .toMillis()
    }.getOrDefault(0L)

/**
 * [meta1028 D3-F05] Delete [root] and everything under it WITHOUT following
 * symlinks: a link is unlinked as a link, never walked into.
 *
 * WHY not `File.deleteRecursively()`: that walks with `File.listFiles()`, and
 * `File.isDirectory` follows links — so an aged `/tmp/build/out -> /` (or
 * `-> /var/minis/workspace`) made the sweeper recurse into the TARGET and
 * delete real files outside `/tmp`. The top-level `symlink` check in
 * [ExecutionCoordinator.sweepGuestTmpDir] only protected the entry itself, not
 * anything nested inside an aged directory.
 *
 * `Files.walkFileTree` does NOT follow links unless `FOLLOW_LINKS` is passed,
 * so a nested link surfaces in [SimpleFileVisitor.visitFile] as a plain file
 * and `deleteIfExists` unlinks exactly the link. Directories are removed in
 * [SimpleFileVisitor.postVisitDirectory] (children first).
 *
 * Returns true only when the whole tree is gone. A partial failure leaves the
 * caller's descend-and-retry path intact; the direction that matters
 * (never reach outside the swept entry) is structural, not best-effort.
 */
internal fun internalGuestTmpDeleteTreeNoFollow(root: java.nio.file.Path): Boolean {
    var ok = true
    return try {
        java.nio.file.Files.walkFileTree(
            root,
            object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
                override fun visitFile(
                    file: java.nio.file.Path,
                    attrs: java.nio.file.attribute.BasicFileAttributes,
                ): java.nio.file.FileVisitResult {
                    if (!runCatching { java.nio.file.Files.deleteIfExists(file) }.getOrDefault(false)) ok = false
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: java.nio.file.Path,
                    exc: java.io.IOException,
                ): java.nio.file.FileVisitResult {
                    ok = false
                    return java.nio.file.FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(
                    dir: java.nio.file.Path,
                    exc: java.io.IOException?,
                ): java.nio.file.FileVisitResult {
                    if (exc != null) ok = false
                    if (!runCatching { java.nio.file.Files.deleteIfExists(dir) }.getOrDefault(false)) ok = false
                    return java.nio.file.FileVisitResult.CONTINUE
                }
            },
        )
        ok
    } catch (t: Throwable) {
        false
    }
}
