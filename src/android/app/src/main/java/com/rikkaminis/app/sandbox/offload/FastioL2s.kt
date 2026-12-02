package com.rikkaminis.app.sandbox.offload

import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.NoSuchFileException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * PRoot's `link2symlink` bookkeeping, as the HOST sees it — the check every
 * fastio write primitive needs BEFORE its first side effect.
 *
 * ## Why fastio cannot just do the operation
 *
 * The guest runs under `--link2symlink` with `PROOT_L2S_DIR=<rootfs>/.l2s-backing`
 * (`PRootKernel.getL2sBackingDir`). A guest `ln a b` becomes, on the host:
 *
 * ```
 *   <dir>/a  -> symlink -> <l2s>/.l2s.a0001        (the "intermediate")
 *   <dir>/b  -> symlink -> <l2s>/.l2s.a0001        (same target)
 *   <l2s>/.l2s.a0001     -> symlink -> .l2s.a0001.0002   (the "final")
 *   <l2s>/.l2s.a0001.0002  the real bytes
 * ```
 *
 * The reference count lives in the FINAL file's NAME (`…<NNNN>.<count>`, see
 * `get_link_count()` in `link2symlink.c`), and PRoot rewrites it only after
 * the kernel confirmed the guest `unlink`/`rename` — `decrement_intermediate_count()`
 * plus `forget_removed_link()`. A host-side `unlink` runs none of that, which
 * leaves the backing file behind as an orphan (space never reclaimed, measured
 * 2026-12-01: `minis-fastio rm -r` returned 0 and the backing files stayed),
 * and a host-side copy reproduces the SYMLINK, so the copy dies as soon as the
 * guest removes the original two names (measured in the same investigation:
 * copy SHA-256 matched until the sources were gone, then ENOENT).
 *
 * Neither behaviour is fixable here: re-implementing the counter would mean
 * two owners of one bookkeeping scheme, and any race with a live PRoot would
 * corrupt it. So the rule is the one the plan states — **decide before the
 * first mutation, and hand the case back to PRoot**:
 *
 *   - a tree containing an L2S link is REFUSED by `rm` / `cp` / cross-device
 *     `mv` / `tar -c`, with a message telling the caller to run the operation
 *     inside the shell;
 *   - an existing target that IS an L2S link is refused by `cp --force` /
 *     `mv --force` (replacing the link would orphan its backing file);
 *   - `tar -x` refuses an archive that declares a link into the backing store.
 *
 * ## What is NOT changed
 *
 * A plain symlink (no `.l2s.` leaf, no `.l2s-backing` parent) keeps its current
 * meaning everywhere: copied as a link, archived as a link, deleted as a link.
 * The check is narrow on purpose — widening it to "any symlink" would break
 * ordinary trees for no gain.
 *
 * ## The scan is not a lock
 *
 * A pre-scan cannot exclude a name being swapped to an L2S link between the
 * scan and the unlink. [deleteTree] re-checks each observed symlink as a
 * best-effort narrowing of that window, but a re-check is NOT atomic with the
 * mutation and does not cover every PRoot/host writer. This module provides
 * fail-closed observations, not a concurrency barrier or historical GC proof.
 */

/** Directory name PRoot is given as `PROOT_L2S_DIR` (see `L2S_BACKING_DIR_NAME`). */
internal const val L2S_BACKING_SEGMENT = ".l2s-backing"

/** The `PREFIX` in `link2symlink.c` (non-USERLAND build). */
internal const val L2S_LEAF_PREFIX = ".l2s."

/**
 * Entry budget for one detection walk. Same order as the handler's
 * `DEFAULT_MAX_ENTRIES`; a walk that runs out is INCONCLUSIVE, which the
 * caller must treat as "cannot prove this tree is clean" (refuse), never as
 * "nothing found".
 */
internal const val L2S_SCAN_MAX_ENTRIES = 2_000_000L

/** How many offending links a refusal names before it stops collecting. */
internal const val L2S_REPORT_LIMIT = 5

/**
 * The count suffix PRoot writes into the FINAL backing file's name:
 * `<PREFIX><name><NNNN>.<count>`, count 4..9 digits. Returns null when the
 * name is not that shape — mirroring `get_link_count()`, including its
 * "the four digits before the last dot" rule, so a file that merely starts
 * with `.l2s.` (an older layout, a user file) is not mistaken for a counted
 * chain.
 */
internal fun l2sLinkCount(name: String): Int? {
    if (!name.startsWith(L2S_LEAF_PREFIX)) return null
    val dot = name.lastIndexOf('.')
    // The four digits of the intermediate's suffix sit immediately before it.
    if (dot < L2S_LEAF_PREFIX.length + 4) return null
    for (i in 1..4) {
        if (!name[dot - i].isDigit()) return null
    }
    val digits = name.substring(dot + 1)
    if (digits.length !in 4..9 || digits.any { !it.isDigit() }) return null
    return digits.toIntOrNull()
}

/** True when the name alone says "this is a backing entry" (`.l2s.<x><NNNN>.<count>`). */
internal fun isL2sBackingLeafName(name: String): Boolean = name.startsWith(L2S_LEAF_PREFIX)

/** True when ANY segment of [path] is the backing directory. */
internal fun isInsideL2sBacking(path: Path): Boolean {
    for (segment in path) {
        if (segment.toString() == L2S_BACKING_SEGMENT) return true
    }
    return false
}

/** One guest-visible name that PRoot is tracking. */
internal data class L2sLink(
    /** The name the guest sees (a symlink on the host). */
    val link: Path,
    /** The intermediate the link spells out. */
    val target: Path,
    /** The counted backing file, when the chain resolves one hop further. */
    val final: Path?,
    /** True when [final]'s name carries a parseable reference count. */
    val counted: Boolean,
)

/** A classification is evidence about one observed name, never a mutation lease. */
internal sealed interface L2sInspection {
    /** A missing name is clean only when readAttributes explicitly returned ENOENT. */
    data class Clean(val attributes: BasicFileAttributes?) : L2sInspection
    data class Managed(val chain: L2sLink) : L2sInspection
    data class Unknown(val reason: String) : L2sInspection
}

/**
 * Read type without following the link, then distinguish an ordinary link from
 * a managed (possibly broken) chain. I/O failures are NOT evidence of CLEAN.
 * The two read functions are a per-call test seam; production uses NIO directly.
 */
internal fun inspectL2sEntry(
    path: Path,
    readAttributes: (Path) -> BasicFileAttributes = {
        Files.readAttributes(it, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    },
    readLink: (Path) -> Path = Files::readSymbolicLink,
): L2sInspection {
    val attrs = try {
        readAttributes(path)
    } catch (_: NoSuchFileException) {
        return L2sInspection.Clean(null)
    } catch (e: Exception) {
        return L2sInspection.Unknown("$path: cannot read attributes (${e.javaClass.simpleName})")
    }
    if (!attrs.isSymbolicLink) return L2sInspection.Clean(attrs)
    val target = try {
        readLink(path)
    } catch (e: Exception) {
        return L2sInspection.Unknown("$path: cannot read symbolic link (${e.javaClass.simpleName})")
    }
    val name = target.fileName?.toString()
    val parentName = target.parent?.fileName?.toString()
    if (name == null || (!isL2sBackingLeafName(name) && parentName != L2S_BACKING_SEGMENT)) {
        return L2sInspection.Clean(attrs)
    }

    val absoluteTarget = if (target.isAbsolute) target else path.parent?.resolve(target) ?: target
    // The final hop is diagnostic only: failure cannot turn MANAGED into CLEAN.
    val finalName = try {
        readLink(absoluteTarget)
    } catch (_: Exception) {
        null
    }
    val final = finalName?.let { if (it.isAbsolute) it else absoluteTarget.parent?.resolve(it) ?: it }
    return L2sInspection.Managed(
        L2sLink(
            link = path,
            target = absoluteTarget,
            final = final,
            // An existence probe here is only a reporting hint, NOT GC eligibility.
            counted = final != null && final.fileName?.let { l2sLinkCount(it.toString()) != null } == true &&
                Files.exists(final, LinkOption.NOFOLLOW_LINKS),
        ),
    )
}

/**
 * Compatibility for per-entry engines: null means ordinary/authoritatively
 * absent; UNKNOWN throws into the engine's existing error/partial path instead
 * of allowing its unlink/copy. This check is still not atomic with mutation.
 */
internal fun readL2sLink(
    path: Path,
    inspect: (Path) -> L2sInspection = { inspectL2sEntry(it) },
): L2sLink? = when (val result = inspect(path)) {
    is L2sInspection.Clean -> null
    is L2sInspection.Managed -> result.chain
    is L2sInspection.Unknown -> throw IOException(result.reason)
}

/** Outcome of one detection walk. */
internal class L2sScan {
    var visited = 0L
    var truncated = false
    val links = ArrayList<L2sLink>()
    val errors = ArrayList<String>()

    /** Something PRoot is tracking was found — the operation must not proceed. */
    val found: Boolean get() = links.isNotEmpty()

    /**
     * The walk could not look at everything (budget, unreadable directory).
     * Absence of [links] proves nothing in this state, so the caller refuses
     * as well.
     */
    val inconclusive: Boolean get() = truncated || errors.isNotEmpty()

    /** One line naming what was found, for the refusal the caller returns. */
    fun describe(): String {
        val sample = links.take(L2S_REPORT_LIMIT).joinToString(", ") { it.link.toString() }
        val more = if (links.size > L2S_REPORT_LIMIT) ", … (${links.size} total)" else ""
        return if (found) {
            "contains $sample$more"
        } else if (truncated) {
            "could not be fully checked (entry budget reached after $visited entries)"
        } else {
            "could not be fully checked (${errors.firstOrNull() ?: "unreadable"})"
        }
    }
}

/**
 * Walk [root] WITHOUT following symlinks and collect every L2S link.
 *
 * Stops after [L2S_REPORT_LIMIT] hits: the caller only needs one to refuse,
 * and a tree that is full of them should not be walked to the end.
 */
internal fun scanForL2sLinks(
    root: Path,
    maxEntries: Long,
    out: L2sScan,
    inspect: (Path) -> L2sInspection = { inspectL2sEntry(it) },
) {
    when (val state = inspect(root)) {
        is L2sInspection.Unknown -> {
            out.errors.add(state.reason)
            return
        }
        is L2sInspection.Clean -> if (state.attributes == null) return
        is L2sInspection.Managed -> Unit
    }
    fun charge(): Boolean {
        if (out.visited >= maxEntries) {
            out.truncated = true
            return false
        }
        out.visited++
        return true
    }
    fun record(path: Path): FileVisitResult {
        when (val result = inspect(path)) {
            is L2sInspection.Managed -> out.links.add(result.chain)
            is L2sInspection.Unknown -> out.errors.add(result.reason)
            is L2sInspection.Clean -> if (result.attributes?.isSymbolicLink != true) {
                // walkFileTree saw a symlink; a different type now is a race,
                // not proof that the object the walker observed was ordinary.
                out.errors.add("$path: symbolic link changed during inspection")
            }
        }
        return if (out.links.size >= L2S_REPORT_LIMIT) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
    }
    try {
        Files.walkFileTree(
            root,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!charge()) return FileVisitResult.TERMINATE
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (!charge()) return FileVisitResult.TERMINATE
                    // Only a symlink can start an L2S chain; a regular file is
                    // the backing file itself, which the tree walk never reaches.
                    if (!attrs.isSymbolicLink) return FileVisitResult.CONTINUE
                    return record(file)
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                    out.errors.add("$file: ${exc.message}")
                    return FileVisitResult.CONTINUE
                }
            },
        )
    } catch (e: Exception) {
        out.errors.add("$root: ${e.message}")
    }
}

/**
 * One-shot answer for a set of roots: the refusal detail when ANY of them is
 * an L2S tree (or could not be proven clean), null when all are ordinary.
 *
 * [guestLabel] names the root in the message; the caller passes the guest
 * spelling so the agent can act on it without translating back.
 */
internal fun firstL2sTree(
    roots: List<Pair<String, Path>>,
    maxEntries: Long = L2S_SCAN_MAX_ENTRIES,
    inspect: (Path) -> L2sInspection = { inspectL2sEntry(it) },
): String? {
    for ((guestLabel, path) in roots) {
        val state = inspect(path)
        if (state is L2sInspection.Unknown) return unknownRefusal(guestLabel, state.reason)
        if (state is L2sInspection.Clean && state.attributes == null) continue
        if (isInsideL2sBacking(path)) {
            return "'$guestLabel' is inside PRoot's L2S backing store ('$L2S_BACKING_SEGMENT'), " +
                "where the files of live guest hard links are kept; this tool refuses to touch it"
        }
        if (state is L2sInspection.Managed) return chainRefusal(guestLabel, state.chain)
        // A regular name keeps the no-walk path after an authoritative lstat.
        if ((state as L2sInspection.Clean).attributes?.isDirectory != true) continue
        val scan = L2sScan()
        scanForL2sLinks(path, maxEntries, scan, inspect)
        if (scan.found) {
            return "'$guestLabel' ${scan.describe()}. These are PRoot faked hard links " +
                "(a guest 'ln'): the reference count lives in the backing file's name and only " +
                "PRoot updates it, so a host-side operation here would either orphan the backing " +
                "file (space never reclaimed) or leave a copy pointing at it. Run this inside " +
                "the shell (rm -rf / cp / mv / tar) so PRoot keeps its own bookkeeping."
        }
        if (scan.inconclusive) {
            return "'$guestLabel' ${scan.describe()}, so it cannot be shown to be free of PRoot " +
                "faked hard links; this tool refuses rather than risk orphaning a backing file. " +
                "Run the operation inside the shell."
        }
    }
    return null
}

private fun unknownRefusal(guestLabel: String, reason: String): String =
    "'$guestLabel' could not be fully checked ($reason), so it cannot be shown to be free of " +
        "PRoot faked hard links; this tool refuses rather than risk orphaning a backing file. " +
        "Run the operation inside the shell."

private fun chainRefusal(guestLabel: String, chain: L2sLink): String =
    "'$guestLabel' is a PRoot faked hard link (-> ${chain.target}). The reference count lives " +
        "in the backing file's name and only PRoot updates it, so a host-side delete/copy here " +
        "would orphan the backing file (space never reclaimed) or leave a copy pointing at it. " +
        "Run the operation inside the shell (rm -rf / cp / mv / tar)."

/**
 * The same question for ONE existing name — used before an overwrite, where
 * walking a tree would be pointless: replacing an L2S link unlinks the guest
 * name without decrementing, which orphans the backing file.
 */
internal fun l2sTargetRefusal(
    guestLabel: String,
    path: Path,
    inspect: (Path) -> L2sInspection = { inspectL2sEntry(it) },
): String? {
    val state = inspect(path)
    if (state is L2sInspection.Unknown) return unknownRefusal(guestLabel, state.reason)
    if (state is L2sInspection.Clean && state.attributes == null) return null
    if (isInsideL2sBacking(path)) {
        return "'$guestLabel' is inside PRoot's L2S backing store ('$L2S_BACKING_SEGMENT'); " +
            "this tool refuses to replace it"
    }
    if (state !is L2sInspection.Managed) return null
    val chain = state.chain
    return "'$guestLabel' is a PRoot faked hard link (-> ${chain.target}); replacing or deleting " +
        "it here would orphan its backing file, because only PRoot decrements that reference " +
        "count. Run the operation inside the shell instead."
}

/**
 * Would this tar member's LINK TARGET drag the extraction into the backing
 * store? Checked on the archive's own bytes, so it holds before anything is
 * written (the validate pass refuses the whole archive).
 */
internal fun l2sLinkNameRefusal(linkName: String): String? {
    if (linkName.isEmpty()) return null
    val name = linkName.trimEnd('/').substringAfterLast('/')
    if (!isL2sBackingLeafName(name) && !linkName.split('/').contains(L2S_BACKING_SEGMENT)) return null
    return "symlink target '$linkName' points into PRoot's L2S backing store; extracting it would " +
        "create a guest name whose backing file is not tracked by PRoot (a dangling link at best, " +
        "a reference the count does not know about at worst)"
}
