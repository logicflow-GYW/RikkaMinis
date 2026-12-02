package com.rikkaminis.app.sandbox

import com.rikkaminis.app.sandbox.offload.L2sScan
import java.io.File
import java.nio.file.Path

/**
 * [l2s-guest-tmp-delegation] Route for one aged guest-temp entry that the
 * activity gate already decided to reclaim.
 *
 * ## Why this exists
 *
 * The sweeper used to unlink every aged entry on the HOST. Under
 * `--link2symlink`, a guest `ln a b` leaves a symlink chain whose final
 * backing file carries a reference count in its NAME; only PRoot decrements
 * that count on a successful guest unlink. A host `unlink(2)` removes the
 * guest name and leaves the count untouched — the backing bytes become an
 * orphan that nothing ever reclaims. Deleting `/tmp` entries is the most
 * frequent such path in the product (a 60 s sweep), so it is also the biggest
 * producer of orphans.
 *
 * The fix is not "add a guard that then still unlinks": it is to route the
 * entries that actually carry a chain through PRoot, so PRoot's own success
 * path decrements the count. Entries with no chain at all have nothing to
 * decrement and keep the cheap host unlink.
 */
internal enum class GuestTmpRoute {
    /** No L2S face anywhere in the entry: a host unlink cannot orphan anything. */
    HOST_UNLINK,

    /** At least one managed chain: delete the GUEST names so PRoot decrements. */
    PRoot_DELEGATE,

    /** The tree could not be fully observed. Never guess — keep the entry. */
    KEEP_UNKNOWN,
}

/**
 * Decide the route from a completed [L2sScan] of the entry.
 *
 * ## What this decides, and what it does NOT
 *
 * This picks the MECHANISM, never whether to delete — the age gate and
 * [internalGuestTmpDecideCandidate] already made that call before the scan
 * runs. That distinction is why [L2sScan.truncated] routes to delegation
 * instead of retention: `rm -rf` through PRoot is correct for ordinary entries
 * AND for chained ones, so a walk that hit its budget cannot make the deletion
 * wrong, only the cheap path unavailable. Treating truncation as "keep" here
 * would silently turn a decided deletion into a permanent leak — the very
 * accumulation this work exists to stop.
 *
 * Read FAILURES are different and stay KEEP_UNKNOWN: they mean the tree could
 * not be observed at all (the path may be gone, or unreadable), and guessing a
 * guest path for something we could not see is the shape that deletes the wrong
 * thing.
 */
internal fun internalGuestTmpRoute(scan: L2sScan): GuestTmpRoute = when {
    scan.errors.isNotEmpty() -> GuestTmpRoute.KEEP_UNKNOWN
    scan.links.isNotEmpty() -> GuestTmpRoute.PRoot_DELEGATE
    scan.truncated -> GuestTmpRoute.PRoot_DELEGATE
    else -> GuestTmpRoute.HOST_UNLINK
}

/**
 * Map a host path inside the rootfs to the guest path PRoot will see, or null
 * when [target] is not provably inside [rootfsDir].
 *
 * Prefix guard is structural, not best-effort: the delegation runs
 * `rm -rf -- <guest path>` inside a fake-root PRoot, so a path that escaped the
 * rootfs would be an arbitrary delete with root identity inside the guest. The
 * comparison runs on normalized absolute paths (no `..` survives `normalize()`
 * only if the segments are real, so `toAbsolutePath().normalize()` plus a
 * segment-wise prefix check is what keeps this honest).
 */
internal fun guestTmpGuestPath(rootfsDir: File, target: Path): String? {
    val root = rootfsDir.toPath().toAbsolutePath().normalize()
    val abs = target.toAbsolutePath().normalize()
    if (!abs.startsWith(root)) return null
    val rel = root.relativize(abs)
    if (rel.nameCount == 0) return null
    val segments = (0 until rel.nameCount).map { rel.getName(it).toString() }
    // A segment that still contains a separator or is `..` cannot come from a
    // normalized path, but the check is cheap and makes the contract explicit.
    if (segments.any { it == ".." || it.isEmpty() || it.contains('/') }) return null
    return "/" + segments.joinToString("/")
}

/**
 * POSIX single-quote [raw] for `/bin/sh -c`.
 *
 * A guest temp entry can be named `it's`; an unquoted splice would turn that
 * into a syntax error or, worse, a second command. Single quotes make every
 * byte literal; the embedded-quote dance (`'\''`) is the only escape POSIX sh
 * needs.
 */
internal fun shellSingleQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

/**
 * The guest-side command that deletes exactly [guestPaths].
 *
 * `rm -rf --` plus one quoted absolute path per entry: `--` stops option
 * parsing so an entry named `-rf` is still a path, and `rm` is invoked by
 * absolute path because a proot child's PATH is the guest's, not the session
 * shell's.
 *
 * Returns null for an empty list so the caller does not spawn PRoot for nothing.
 */
internal fun guestTmpRmCommand(guestPaths: List<String>): String? {
    if (guestPaths.isEmpty()) return null
    val args = guestPaths.joinToString(" ") { shellSingleQuote(it) }
    return "/bin/rm -rf -- $args"
}
