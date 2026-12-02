package com.rikkaminis.app.sandbox.offload

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit

/**
 * Pure tar engine behind `minis-fastio tar` ([T-minis-fastio] phase 3).
 *
 * Top-level and free of Android types (no `Context`, no `org.json`) so both
 * directions are exercised by plain JVM unit tests — and, more importantly, so
 * the round-trip against the GUEST's real `tar` (busybox 1.37 in this rootfs)
 * can be driven from a JVM harness. That interop test is the only honest way to
 * check a container format; a self-consistent reader/writer pair proves
 * nothing about the format.
 *
 * ## Format
 *
 * POSIX ustar: `name` split across `name`/`prefix` when it does not fit the
 * 100-byte field, GNU `L`/`K` long-name entries for the rare path that not even
 * the 155+100 split can hold, and `x`/`g` pax headers consumed (their `path=` /
 * `linkpath=` records honoured) so archives written by GNU tar `--format=pax`
 * or bsdtar remain readable. Everything else is refused or skipped explicitly,
 * never silently.
 *
 * ## Why not the host's `toybox tar`
 *
 * Spawning `/system/bin/toybox` per call means an argv contract, a version
 * contract and an exit-code contract with a binary we do not control, all on
 * the way to the same bytes. This engine is ~330 lines of arithmetic and two
 * header layouts.
 *
 * ## The guard
 *
 * Extraction never writes through a name it has not proven to be inside the
 * destination: absolute names, `..` above the root, and any name whose PARENT
 * chain crosses a symlink are refused (`tar_slip`). The archive is validated in
 * a first pass, so a hostile entry appearing anywhere leaves the destination
 * untouched — refusing halfway would still have written the entries before it.
 */

// ── write ───────────────────────────────────────────────────────────────────

/** Per-entry counters for one `tar -cf`; the handler turns these into JSON. */
internal class TarCreateOutcome : EntryBudget {
    var files = 0L
    var dirs = 0L
    var symlinks = 0L
    var bytes = 0L

    /** Named pipes, sockets, devices: not representable, reported not dropped. */
    var skippedSpecial = 0L
    val skippedNames = ArrayList<String>()

    /**
     * [§6 F8] Members skipped because they ARE the archive being written
     * (`tar -cf src/a.tar src`, `tar -cf a.tar a.tar`, or a hard link to it).
     * Archiving a file that is still growing cannot work: the walk would read
     * the bytes it has already written and then append them, so the member's
     * declared size never matches its payload and every later member is
     * garbage to a real reader. Skipped, counted, and NAMED — never silent.
     */
    var skippedSelf = 0L
    val skippedSelfNames = ArrayList<String>()
    override var visited = 0L
    override var truncated = false
    val errors = ArrayList<String>()
}

/**
 * Write [roots] (host path + the member-name prefix it is stored under) into
 * [sink] as a POSIX ustar stream. The prefix is the guest path AS THE USER
 * SPELLED IT, put through [tarMemberPrefix]: `tar -cf a.tar src` stores
 * `src/...`, which is what GNU/busybox store and what makes a third-party
 * `tar -xf` land the tree where the caller meant. Naming members after the
 * RESOLVED path instead nests every extraction under `dest/var/minis/...`.
 *
 * Symlinks are written AS LINKS (never followed), matching the rest of the
 * handler. Everything that is neither a regular file, a directory nor a
 * symlink is counted in [TarCreateOutcome.skippedSpecial] with up to
 * [MAX_REPORTED_SKIPS] names, so an archive that quietly lacks a device node
 * says so.
 *
 * The entry budget covers the top-level roots too: once [TarCreateOutcome.visited]
 * reaches [maxEntries] no further root is written and
 * [TarCreateOutcome.truncated] is set — a root list is a walk like any other.
 *
 * [§6 F8] [archivePath] is the HOST path of the file [sink] writes (null when
 * the caller has no file, which is the test-only case). Any member that turns
 * out to be that same file — `tar -cf src/a.tar src`, or a hard link to it —
 * is skipped and counted in [TarCreateOutcome.skippedSelf] instead of being
 * read while it is still growing.
 */
internal fun tarCreate(
    sink: OutputStream,
    roots: List<Pair<Path, String>>,
    maxEntries: Long,
    out: TarCreateOutcome,
    archivePath: Path? = null,
) {
    for ((path, memberPrefix) in roots) {
        val name = tarMemberName(memberPrefix)
        // [dv22-A2 §1042-A-02] Budget gate, checked before anything this
        // iteration can write. writeRegular / writeLink / writeTree all do
        // their own `out.visited++` (writeTree via charge()), so the gate only
        // COMPARES — charging here as well would count one entry twice and
        // stop the walk at half the budget. Without the gate, roots after an
        // exhausted one kept writing past maxEntries with `truncated` never
        // set, so the handler reported a complete archive.
        if (out.visited >= maxEntries) {
            out.truncated = true
            break
        }
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            out.errors.add("$memberPrefix: not found")
            continue
        }
        if (Files.isSymbolicLink(path)) {
            writeLink(sink, name, path, out)
            continue
        }
        // [§6 F8] `tar -cf a.tar a.tar` — the root IS the archive under
        // construction. Placed AFTER the symlink branch on purpose: a link is
        // written as a link and never read, so "points at the archive" is not
        // the same as "is the archive" for a member this writer only records.
        // Checked before the write charges anything, so the skipped root does
        // not eat a budget slot (it contributes no member).
        if (isSelfArchive(path, archivePath)) {
            out.skippedSelf++
            if (out.skippedSelfNames.size < MAX_REPORTED_SKIPS) out.skippedSelfNames.add(name)
            continue
        }
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            // [dv22-A2 §1042-A-02] A top-level FIFO/socket/device is counted,
            // never read: writeRegular would open it with newInputStream, and a
            // FIFO with no writer blocks the worker thread forever. Mirrors the
            // writeTree child branch and the KDoc promise above.
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                out.skippedSpecial++
                if (out.skippedNames.size < MAX_REPORTED_SKIPS) out.skippedNames.add(name)
                continue
            }
            writeRegular(sink, name, path, out)
            continue
        }
        try {
            // [dv22-A2 §1042-A-02] writeTree returns false when the budget ran
            // out mid-tree — the WHOLE traversal must stop, not just that tree.
            if (!writeTree(sink, path, name, path, maxEntries, out, archivePath)) break
        } catch (e: Exception) {
            out.errors.add("$memberPrefix: ${e.message}")
        }
    }
    // Two zero blocks end the archive; readers stop on the first one.
    sink.write(ByteArray(BLOCK_SIZE * 2))
    sink.flush()
}

/**
 * [deep-audit-1037 FIX-1 §1036-FLAKE] Write one directory tree, in a
 * DETERMINISTIC member order: the directory's own header first (pre-order, so
 * a reader creates the directory before anything inside it), then each child
 * in ascending name order, recursing into sub-directories in place.
 *
 * Replaces `Files.walkFileTree`, which yields the entries in whatever order
 * the underlying directory stream hands them over (ext4/f2fs hash order) — so
 * the SAME tree produced different archive bytes between runs, and
 * `FastioTarTest`'s literal member list
 * (`src/`, `src/f1.txt`, `src/sub/`, `src/sub/f3.txt`) went red in eight
 * separate CI runs on nothing but that ordering.
 *
 * Sorting ONE LEVEL at a time is what keeps the streaming contract: a
 * directory's header is written before it is descended into, so the plain
 * lexicographic order of the sibling names already puts every directory (and
 * therefore its whole subtree) where a sorted member list expects it — no
 * cross-level comparator, no whole-tree buffer. Collecting the tree first and
 * sorting it would cost O(entries) memory against
 * `DEFAULT_MAX_ENTRIES` = 2,000,000; this is O(fan-out) per level.
 *
 * Semantics carried over from the walker, unchanged:
 *   - symlinks are written AS LINKS and never followed (the attributes are
 *     read with NOFOLLOW, so a link-to-directory is a `visitFile` shape);
 *   - anything that is neither a regular file, a directory nor a symlink is
 *     counted in [TarCreateOutcome.skippedSpecial] with the same
 *     [MAX_REPORTED_SKIPS] name cap;
 *   - a single unreadable entry is recorded in [TarCreateOutcome.errors] and
 *     the rest of the tree is still archived (visitFileFailed's CONTINUE);
 *   - [§6 F8] the archive being written, when it lives inside this tree, is
 *     skipped into [TarCreateOutcome.skippedSelf] (see [isSelfArchive]);
 *   - [charge] is called at the same points, and `false` means "budget
 *     exhausted" — the caller must stop the WHOLE traversal, which is what
 *     the walker's `TERMINATE` did.
 *
 * @return false when the entry budget was hit and the caller must not emit
 *   anything further.
 */
private fun writeTree(
    sink: OutputStream,
    dir: Path,
    rootName: String,
    root: Path,
    maxEntries: Long,
    out: TarCreateOutcome,
    archivePath: Path?,
): Boolean {
    // The walker's order, kept: read the attributes, open the directory
    // stream, and only then charge + write the header — so a directory that
    // cannot be read or listed leaves no header claiming it was archived.
    val attrs = try {
        Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (e: Exception) {
        out.errors.add("$dir: ${e.message}")
        return true
    }
    val children = try {
        Files.newDirectoryStream(dir).use { stream ->
            stream.toList().sortedBy { it.fileName.toString() }
        }
    } catch (e: Exception) {
        out.errors.add("$dir: ${e.message}")
        return true
    }
    if (charge(out, maxEntries)) return false
    val entry = memberNameFor(rootName, root, dir)
    writeHeader(sink, header(entry + "/", '5', 0L, dirMode(dir), mtimeOf(attrs), ""))
    out.dirs++
    for (child in children) {
        if (Files.isSymbolicLink(child)) {
            if (charge(out, maxEntries)) return false
            writeLink(sink, memberNameFor(rootName, root, child), child, out)
            continue
        }
        val childAttrs = try {
            Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: Exception) {
            out.errors.add("$child: ${e.message}")
            continue
        }
        if (childAttrs.isDirectory) {
            if (!writeTree(sink, child, rootName, root, maxEntries, out, archivePath)) return false
            continue
        }
        val childEntry = memberNameFor(rootName, root, child)
        // [§6 F8] The archive itself, when the destination lives inside the
        // tree being packed (`tar -cf src/a.tar src`). Archiving a file that
        // is still being written reads a moving payload: the member's size
        // field would be taken before the copy and the copy would then
        // include bytes written after it. Skipped before charge() — it
        // contributes no member, so it must not consume the entry budget.
        if (isSelfArchive(child, archivePath)) {
            out.skippedSelf++
            if (out.skippedSelfNames.size < MAX_REPORTED_SKIPS) out.skippedSelfNames.add(childEntry)
            continue
        }
        if (charge(out, maxEntries)) return false
        if (childAttrs.isRegularFile) {
            writeRegular(sink, childEntry, child, out)
        } else {
            out.skippedSpecial++
            if (out.skippedNames.size < MAX_REPORTED_SKIPS) out.skippedNames.add(childEntry)
        }
    }
    return true
}

/**
 * True when [candidate] and [archive] are the SAME file on disk — the archive
 * being written, reached through the tree walk. [Files.isSameFile] is the only
 * honest comparison here: it compares the actual file (device/inode), so a
 * HARD LINK to the archive counts as the archive as well, and a path spelled
 * differently (`./src/a.tar`, a symlinked parent directory) still matches.
 *
 * A null [archivePath] means "caller did not say" (the pure-engine tests, and
 * any future caller with no file sink) and disables the check rather than
 * guessing. Any exception (the file vanished mid-walk, an unreadable parent)
 * is "not the archive": the ordinary not-found / unreadable branches of the
 * walk already report those, and a false positive here would silently drop a
 * legitimate member.
 */
private fun isSelfArchive(candidate: Path, archive: Path?): Boolean {
    if (archive == null) return false
    return try {
        Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) &&
            Files.exists(archive, LinkOption.NOFOLLOW_LINKS) &&
            Files.isSameFile(candidate, archive)
    } catch (_: Exception) {
        false
    }
}

internal fun writeRegular(
    sink: OutputStream,
    name: String,
    file: Path,
    out: TarCreateOutcome,
    input: InputStream? = null,
) {
    val size = try {
        Files.size(file)
    } catch (e: Exception) {
        out.errors.add("$name: ${e.message}")
        return
    }
    // Open BEFORE the header goes out: an entry that cannot be read leaves the
    // stream untouched (same order as writeLink). Writing the header first
    // would declare a payload the stream never receives — every later member
    // and the end blocks would be swallowed as this entry's data, and the
    // whole archive after it is garbage to a real reader. [input] is a test
    // seam: production callers open the real file here.
    val stream = input ?: try {
        Files.newInputStream(file)
    } catch (e: Exception) {
        out.errors.add("$name: ${e.message}")
        return
    }
    stream.use {
        writeHeader(sink, header(name, '0', size, modeOf(file), mtimeOf(file), ""))
        out.visited++
        // Count what actually reaches the sink, so a mid-copy failure can be
        // padded back to the declared size instead of desyncing the stream.
        var written = 0L
        val counted = object : OutputStream() {
            override fun write(b: Int) {
                sink.write(b)
                written += 1
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                sink.write(b, off, len)
                written += len
            }
        }
        try {
            copy(stream, counted, size)
        } catch (e: Exception) {
            out.errors.add("$name: ${e.message}")
            // The header already declared `size` bytes: zero-fill the short
            // payload and restore the 512-byte boundary (GNU tar's "file
            // shrank, padding with zeros" contract), or every later member is
            // garbage. The fill is guarded so a sink that is itself failing
            // (disk full) cannot mask the read error — the actual finding.
            runCatching {
                writeZeros(sink, size - written)
                writeZeros(sink, boundaryPad(size).toLong())
            }
            return
        }
        writeZeros(sink, boundaryPad(size).toLong())
        out.files++
        out.bytes += size
    }
}

private fun writeLink(sink: OutputStream, name: String, file: Path, out: TarCreateOutcome) {
    val target = try {
        Files.readSymbolicLink(file).toString()
    } catch (e: Exception) {
        out.errors.add("$name: ${e.message}")
        return
    }
    // [L2S] The tree-level pre-scan refuses a tree with PRoot faked hard links;
    // this is the per-entry race guard for a name that became one afterwards.
    // Archiving it would store a pointer into the backing store, i.e. an
    // archive that silently stops being a copy of the data.
    if (readL2sLink(file) != null) {
        out.errors.add(
            "$name: is a PRoot faked hard link (L2S); archiving it would store a pointer that " +
                "dies with the original — pack it inside the shell",
        )
        return
    }
    writeHeader(sink, header(name, '2', 0L, modeOf(file), mtimeOf(file), target))
    out.visited++
    out.symlinks++
}

private fun memberNameFor(rootName: String, root: Path, path: Path): String {
    val relative = root.relativize(path).toString().replace('\\', '/')
    return if (relative.isEmpty()) rootName else "$rootName/$relative"
}

/** A guest path as a tar member name: `tar` stores absolute arguments without the leading `/`. */
internal fun tarMemberName(guestPath: String): String =
    guestPath.trimStart('/').ifEmpty { "." }

/**
 * The member-name prefix for one `tar -c` argument: the argument **as the user
 * spelled it**.
 *
 * `tar` stores the name it was GIVEN, not the path it resolved — that is what
 * makes a `tar -cf a.tar src` archive extract to `./src` for whoever reads it.
 * Naming members after the resolved guest path instead yields
 * `var/minis/workspace/src/...`, which busybox unpacks into a nested
 * `dest/var/minis/workspace/src` tree and which no `-C` can undo (review
 * finding F1, probe `shared/work/fix-fastio-tarname-1001/jvm`).
 *
 * The normalizations GNU and busybox tar both apply to an argument:
 *   - a leading `/` is dropped (`tar: removing leading '/' from member names`);
 *   - leading `../` sequences are dropped (`tar: removing leading '../' from
 *     member names`). An argument that is nothing BUT `..` therefore keeps no
 *     spelling at all; `.` is used, which extracts to the same place busybox's
 *     stripped name would;
 *   - a trailing `/` is dropped, because a directory entry writes its own.
 *
 * `./` is preserved (`./src/f1.txt`), as both readers do. An inner `..`
 * (`a/../b`) is left as spelled, again matching both tars — note that such a
 * member is refused by OUR extractor as `tar_slip`, so pass a normalized
 * argument if the archive is meant to come back.
 */
internal fun tarMemberPrefix(raw: String): String {
    var rest = raw.trimStart('/')
    while (rest == ".." || rest.startsWith("../")) {
        rest = rest.removePrefix("..").removePrefix("/")
    }
    return rest.trimEnd('/').ifEmpty { "." }
}

/** One header's worth of fields, before serialization. */
internal data class TarMember(
    val name: String,
    val type: Char,
    val size: Long,
    val mode: Int,
    val mtimeSeconds: Long,
    val linkName: String,
)

private fun header(
    name: String,
    type: Char,
    size: Long,
    mode: Int,
    mtimeSeconds: Long,
    linkName: String,
): TarMember = TarMember(name, type, size, mode, mtimeSeconds, linkName)

/* file → header fields */

private fun mtimeOf(attrs: BasicFileAttributes): Long =
    try { attrs.lastModifiedTime().to(TimeUnit.SECONDS) } catch (_: Exception) { 0L }

private fun mtimeOf(path: Path): Long =
    try { Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).to(TimeUnit.SECONDS) } catch (_: Exception) { 0L }

private fun modeOf(path: Path): Int =
    try {
        val perms = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
        permissionBits(perms, isDirectory = Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
    } catch (_: Exception) {
        0b110_100_100
    }

private fun dirMode(path: Path): Int =
    try {
        val perms = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
        permissionBits(perms, isDirectory = true)
    } catch (_: Exception) {
        0b111_101_101
    }

private fun permissionBits(perms: Set<PosixFilePermission>, isDirectory: Boolean): Int {
    var bits = if (isDirectory) 0b100_000_000_000 else 0
    val table = listOf(
        PosixFilePermission.OWNER_READ to 0b100_000_000,
        PosixFilePermission.OWNER_WRITE to 0b010_000_000,
        PosixFilePermission.OWNER_EXECUTE to 0b001_000_000,
        PosixFilePermission.GROUP_READ to 0b000_100_000,
        PosixFilePermission.GROUP_WRITE to 0b000_010_000,
        PosixFilePermission.GROUP_EXECUTE to 0b000_001_000,
        PosixFilePermission.OTHERS_READ to 0b000_000_100,
        PosixFilePermission.OTHERS_WRITE to 0b000_000_010,
        PosixFilePermission.OTHERS_EXECUTE to 0b000_000_001,
    )
    for ((perm, bit) in table) if (perm in perms) bits = bits or bit
    return bits
}

// ── read ────────────────────────────────────────────────────────────────────

/** Per-entry counters for one `tar -xf`; the handler turns these into JSON. */
internal class TarExtractOutcome : EntryBudget {
    var files = 0L
    var dirs = 0L
    var symlinks = 0L
    var bytes = 0L
    var skippedSpecial = 0L

    /**
     * [FULLSCAN-1119 R2 F-03] Declared payload bytes charged against
     * [PayloadSizePolicy.MAX_FILE_BYTES] by the pre-write gate. Kept apart from [bytes]
     * on purpose: [bytes] is user-facing ("how much did this archive yield"),
     * this is the budget reading, and it also counts a member that was charged
     * and then failed to land.
     */
    var declaredBytes = 0L


    /**
     * [§6 F2] LNKTYPE members materialised by COPYING the already-unpacked
     * target (`Files.copy`) — the target file appears on disk, as an
     * independent regular file. A hard link cannot be created here anyway:
     * the destination may be on a filesystem that has no links (FAT/exFAT
     * SD card), so a copy is the only implementation that always lands.
     *
     * Counted in [files] (two real files landed) but NOT in [bytes]: the
     * payload was already counted once, with the regular member it copies.
     */
    var hardLinked = 0L

    /** LNKTYPE members whose target was NOT found in the archive (an error). */
    var skippedHardlink = 0L
    var paxHeaders = 0L
    var longNameHeaders = 0L
    override var visited = 0L
    override var truncated = false
    val errors = ArrayList<String>()
    val skippedNames = ArrayList<String>()
}

/** Why a member must not be written. Reported verbatim to the agent. */
internal sealed class TarRefusal {
    data class Slip(val name: String, val detail: String) : TarRefusal()
    data class BadHeader(val detail: String) : TarRefusal()

    /**
     * [L2S] A member whose symlink TARGET points into PRoot's backing store.
     * Not a slip (it stays inside the destination), but extracting it would
     * create a guest name whose backing file PRoot never counts — a dangling
     * link at best, an untracked reference to live data at worst. Refused by
     * the validate pass, so nothing is written.
     */
    data class BackingStore(val name: String, val detail: String) : TarRefusal()
}

/** Member types whose payload tarExtract copies to disk. */
internal fun tarWritesPayload(member: TarMember): Boolean =
    member.type == '0' || member.type == '\u0000' || member.type == '7'

/**
 * [FULLSCAN-1119 R2 F-03] Charge one member's declared size against [maxBytes].
 *
 * Returns true when the archive is over budget — [out] already holds the
 * reason, and the caller must refuse (validate) or stop (extract). The check
 * is `used > max - size`, not `used + size > max`: the latter overflows to a
 * negative number for a header that declares `Long.MAX_VALUE` and answers
 * "fits" for a 10 GiB bomb.
 */
internal fun chargeExpandedBytes(out: TarExtractOutcome, size: Long, maxBytes: Long): Boolean {
    val declared = size
    require(size >= 0 && maxBytes >= 0) { "negative archive byte budget or size" }
    if (declared > maxBytes || out.declaredBytes > maxBytes - declared) {
        out.errors.add(
            "archive expands past the byte budget: " +
                "used=${out.declaredBytes} next=$declared max=$maxBytes",
        )
        return true
    }
    out.declaredBytes += declared
    return false
}

/** Charge every payload and materialised hard-link copy, including link chains. */
private fun chargeTarMember(out: TarExtractOutcome, member: TarMember, files: MutableMap<String, Long>, maxBytes: Long): Boolean {
    if (chargeExpandedBytes(out, member.size, maxBytes)) return true
    val name = tarNormalizeMember(member.name)?.joinToString("/")
    when {
        tarWritesPayload(member) -> if (name != null) files[name] = member.size
        member.type == '1' -> {
            val link = tarNormalizeMember(member.linkName)?.joinToString("/")
            val copyBytes = files[link] ?: return false
            if (chargeExpandedBytes(out, copyBytes, maxBytes)) return true
            if (name != null) files[name] = copyBytes
        }
    }
    return false
}

/** Where a validated member lands, and how. */
internal data class TarTarget(val path: Path, val member: TarMember)

/**
 * Validate [source] end to end WITHOUT writing anything: every header is
 * parsed, every name is checked against [dest]. This is what makes "refuse and
 * leave nothing behind" true for a hostile entry that appears anywhere in the
 * archive, instead of only for the entries before it.
 *
 * @return true when the archive is safe to extract; false means [out] holds the
 * reason and the caller must not call [tarExtract].
 */
internal fun tarValidate(
    source: InputStream,
    dest: Path,
    maxEntries: Long,
    out: TarExtractOutcome,
    maxBytes: Long = PayloadSizePolicy.MAX_FILE_BYTES,
): Boolean {
    val reader = TarReader(source, maxBytes)
    val declaredLinks = HashSet<String>()
    val declaredFiles = HashMap<String, Long>()
    try {
        while (true) {
            val member = reader.next() ?: break
            if (charge(out, maxEntries)) {
                out.errors.add("entry budget reached while validating; extraction would be partial")
                return false
            }
            // [FULLSCAN-1119 R2 F-03] Charge the DECLARED size here, before a
            // single payload byte is read: a 30 KB archive whose one member
            // says 6 GiB is refused in one header parse instead of filling
            // /data first. Payloads and materialised hard-link copies both
            // spend the single shared byte ceiling.
            if (chargeTarMember(out, member, declaredFiles, maxBytes)) {
                return false
            }
            val refusal = tarEntryTarget(dest, member, declaredLinks)
            if (refusal != null) {
                out.errors.add(describe(refusal))
                return false
            }
            if (member.type == '2') {
                tarNormalizeMember(member.name)?.let { declaredLinks.add(it.joinToString("/")) }
            }
            reader.skipData()
        }
    } catch (e: Exception) {
        out.errors.add("archive: ${e.message}")
        return false
    }
    return true
}

/**
 * Extract every member of [source] under [dest]. [force] replaces an existing
 * regular file or symlink; an existing DIRECTORY is always reused (re-extracting
 * over a tree is the normal case and a directory is never "overwritten").
 * Call [tarValidate] on the same archive first — this pass re-checks each name
 * anyway (cheap, same rule) but assumes the caller has already refused a
 * hostile archive.
 */
internal fun tarExtract(
    source: InputStream,
    dest: Path,
    force: Boolean,
    maxEntries: Long,
    out: TarExtractOutcome,
    maxBytes: Long = PayloadSizePolicy.MAX_FILE_BYTES,
) {
    val reader = TarReader(source, maxBytes)
    val declaredLinks = HashSet<String>()
    val declaredFiles = HashMap<String, Long>()
    // [§6 F2] normalized member name -> the regular file actually written for
    // it, so an LNKTYPE member that follows can be materialised by copy.
    // Keyed by the NORMALIZED name: the link target is spelled the way the
    // archive was built (`./src/a.txt` vs `src/a.txt`) and both must resolve
    // to the same member.
    val extractedFiles = HashMap<String, Path>()
    try {
        Files.createDirectories(dest)
        while (true) {
            val member = reader.next() ?: break
            if (charge(out, maxEntries)) break

            // [FULLSCAN-1119 R2 F-03] Same charge as tarValidate, enforced a
            // second time so an archive that reaches extraction through any
            // path (a future caller, a validate whose stream differed) still
            // cannot write past the ceiling. Break, not `continue`: the next
            // member is exactly as hostile.
            if (chargeTarMember(out, member, declaredFiles, maxBytes)) break

            val refusal = tarEntryTarget(dest, member, declaredLinks)
            if (refusal != null) {
                out.errors.add(describe(refusal))
                break
            }
            val normalized = tarNormalizeMember(member.name)
            val target = dest.resolve(member.name).normalize()

            try {
                when (member.type) {
                    '5' -> {
                        Files.createDirectories(target)
                        out.dirs++
                    }
                    '2' -> {
                        // [W-10] the occupied-target decision lives in ONE
                        // helper for '0' / '1' / '2' — see clearOccupiedTarget.
                        // Its refusal branch already consumed the payload, so
                        // the caller only has to skip the member.
                        if (!clearOccupiedTarget(target, force, out, member, reader, " with a symlink")) {
                            continue
                        }
                        Files.createDirectories(target.parent)
                        Files.createSymbolicLink(target, java.nio.file.Paths.get(member.linkName))
                        normalized?.let { declaredLinks.add(it.joinToString("/")) }
                        out.symlinks++
                    }
                    '1' -> {
                        // [§6 F2] Materialised by COPY, not by link: the file
                        // named by this member has to appear at `target`, and a
                        // hard link cannot be created on every filesystem the
                        // destination may live on. The source is the regular
                        // member already unpacked under `linkName` — this is
                        // the same content, written twice on disk (the sharing
                        // is the one thing a copy cannot reproduce).
                        // A link whose target is missing is a DEFECT in the
                        // archive, not an unsupported feature: reported as an
                        // error, never silently dropped (an empty file would
                        // be invented content).
                        val linkKey = tarNormalizeMember(member.linkName)?.joinToString("/")
                        val linkSource = linkKey?.let { extractedFiles[it] }
                        if (linkKey == null || linkSource == null ||
                            !Files.isRegularFile(linkSource, LinkOption.NOFOLLOW_LINKS)
                        ) {
                            out.skippedHardlink++
                            if (out.skippedNames.size < MAX_REPORTED_SKIPS) out.skippedNames.add(member.name)
                            out.errors.add(
                                "${member.name}: hard link target '${member.linkName}' is not a regular " +
                                    "member extracted before this entry; refusing to invent its content",
                            )
                            reader.skipData()
                            continue
                        }
                        if (!clearOccupiedTarget(target, force, out, member, reader, "")) continue
                        Files.createDirectories(target.parent)
                        Files.copy(linkSource, target)
                        applyMetadata(target, member)
                        normalized?.let { extractedFiles[it.joinToString("/")] = target }
                        out.files++
                        out.hardLinked++
                    }
                    '0', '\u0000', '7' -> {
                        if (!clearOccupiedTarget(target, force, out, member, reader, "")) continue
                        Files.createDirectories(target.parent)
                        Files.newOutputStream(target).use { sink -> reader.copyData(sink, member.size) }
                        applyMetadata(target, member)
                        normalized?.let { extractedFiles[it.joinToString("/")] = target }
                        out.files++
                        out.bytes += member.size
                    }
                    else -> {
                        out.skippedSpecial++
                        if (out.skippedNames.size < MAX_REPORTED_SKIPS) out.skippedNames.add(member.name)
                    }
                }
            } catch (e: TarPayloadBudgetExceeded) {
                throw e
            } catch (e: Exception) {
                out.errors.add("${member.name}: ${e.message}")
            }
            reader.skipData()
        }
    } catch (e: Exception) {
        out.errors.add("archive: ${e.message}")
    } finally {
        out.paxHeaders = reader.paxHeaders
    }
}

/**
 * [W-10] The ONE decision about a target path that is already occupied.
 *
 * Three member types write a path that may already exist on disk — `'0'`
 * (regular), `'2'` (symlink) and `'1'` (hard link, materialised by copy) — and
 * each used to carry its own copy of the same four statements. The third copy
 * is exactly where the rule drifted: witness W-10 flipped the `'1'` copy to
 * `if (force)`, so a plain extract (no `--force`) silently deleted and replaced
 * the file already on disk, while `--force` — the flag the message tells you to
 * pass — was refused. One copy, one polarity, one place for the gate to read.
 *
 * The order of the three decisions is the contract:
 *   1. nothing there            -> write freely;
 *   2. there and no `--force`   -> REFUSE, the payload is consumed here;
 *   3. there and a DIRECTORY    -> REFUSE, with or without `--force`
 *      ([audit3 F-01] `--force` used to delete an empty directory and drop a
 *      link in its place — the archive's own root included, since `target` is
 *      `dest` for a `.` member — which turned the extraction root into a link
 *      to anywhere on the host and let every later member write through it);
 *   4. otherwise                -> the authorised delete.
 *
 * [replacedKind] is the suffix the caller's refusal message needs (" with a
 * symlink"); the wording is user-facing and asserted in FastioTarTest.
 *
 * @return true when the caller may write [target] now; false when the member was
 *   refused — the error is recorded, the payload consumed, and the caller must
 *   `continue` without touching [target].
 */
private fun clearOccupiedTarget(
    target: Path,
    force: Boolean,
    out: TarExtractOutcome,
    member: TarMember,
    reader: TarReader,
    replacedKind: String,
): Boolean {
    if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return true
    if (!force) {
        out.errors.add("${member.name}: already_exists (pass --force to replace)")
        reader.skipData()
        return false
    }
    if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
        out.errors.add("${member.name}: target is a directory; refusing to replace it$replacedKind")
        reader.skipData()
        return false
    }
    // [L2S] The authorised delete above is a host unlink. When the name being
    // replaced is a PRoot faked hard link, that unlink skips the decrement the
    // extension performs after a guest unlink, so the backing file is orphaned
    // (measured 2026-12-01). Same hazard as `cp --force` onto such a name, and
    // refused the same way — before the delete, not after it.
    l2sTargetRefusal(member.name, target)?.let { detail ->
        out.errors.add("${member.name}: $detail")
        reader.skipData()
        return false
    }
    Files.delete(target)
    return true
}

private fun describe(refusal: TarRefusal): String = when (refusal) {
    is TarRefusal.Slip -> "tar_slip: ${refusal.detail}"
    is TarRefusal.BadHeader -> "bad_header: ${refusal.detail}"
    is TarRefusal.BackingStore -> "l2s_backing_link: ${refusal.detail}"
}

/**
 * Split a member name into path segments, or null when the name itself is
 * illegal: absolute, containing NUL, or climbing above the root. An EMPTY
 * list means the entry IS the root itself (`.` / `./` / `././` — what GNU
 * and busybox `tar -cf a.tar .` both write as their first member); that is
 * legal for a DIRECTORY entry and extracts to [dest] itself — [tarEntryTarget]
 * refuses any other entry type that normalizes to nothing, because it would
 * replace the extraction root instead of writing inside it ([audit3 F-01]).
 * Pure — the same rule is applied in
 * the validation pass and again in the extraction pass, so the two can
 * never disagree about what a name means.
 *
 * [audit-1014 B4a] this used to collapse a root entry to null, which
 * [tarEntryTarget] reads as `TarRefusal.Slip` — so `tar -cf a.tar .`, whose
 * first member is `./` (and which [tarMemberPrefix] itself produces for a
 * `.` argument), was refused by our own extractor. The four tar-slip rules
 * (absolute / NUL / `..` above the root / through-symlink) are untouched.
 */
internal fun tarNormalizeMember(name: String): List<String>? {
    if (name.isEmpty()) return null
    if (name.startsWith("/")) return null
    if ('\u0000' in name) return null
    val segments = ArrayList<String>()
    for (segment in name.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> {
                if (segments.isEmpty()) return null
                segments.removeAt(segments.size - 1)
            }
            else -> segments.add(segment)
        }
    }
    // Empty = the entry points at the root itself (`.`, `./`) — legal.
    return segments
}

/**
 * The tar-slip rule, applied to ONE member. Returns null when [member] may be
 * written under [dest].
 *
 * Five ways out of the destination are refused:
 *   1. an absolute name (`/etc/passwd`);
 *   2. a name whose `..` segments climb above the destination root;
 *   3. a name whose PARENT chain crosses a symlink that already exists on disk
 *      — the classic second-order attack, where an earlier extraction (or the
 *      user) left `link -> /` behind and the archive writes through `link/etc`;
 *   4. the same chain crossing a symlink THIS archive declares ([declaredLinks],
 *      normalized names of type `2` members already seen). Rule 3 cannot see
 *      that one: the link is created during extraction, after validation has
 *      to have decided. Checking it in the validation pass is what keeps
 *      "a hostile archive leaves nothing behind" true for the whole archive.
 *   5. [audit3 F-01] the destination ROOT being in the same bad state: either
 *      already a symlink on disk, or one this archive replaced (a `.` member of
 *      type `2`, or a declared link whose normalized name is the empty string).
 *      Rules 3 and 4 both walk the PARENT chain of a name, so an entry with no
 *      parent segments — a top-level `pwned.txt`, or the root entry itself —
 *      never gets its root inspected, and `dest.resolve(".").normalize()` IS
 *      `dest`. Without rule 5 a `.` symlink could delete the destination
 *      directory and rebuild it as a link to any host path, after which every
 *      later member writes through it.
 *
 * A member that normalizes to NOTHING (`.`, `./`, `a/..`) names the destination
 * itself; only a DIRECTORY entry (`type == '5'`) may do that — `tar -cf a.tar .`
 * writes `./` as its first member and extracting it is a no-op on [dest]. Any
 * other type naming the root (regular file, symlink, hard link) is refused: it
 * would replace the root rather than write inside it.
 *
 * The last segment is deliberately NOT followed: writing onto an existing
 * symlink is what `force` is for, and it replaces the link rather than its
 * target (`Files.delete` below) — never a directory, which the extractor
 * refuses outright.
 */
internal fun tarEntryTarget(
    dest: Path,
    member: TarMember,
    declaredLinks: Set<String> = emptySet(),
): TarRefusal? {
    val segments = tarNormalizeMember(member.name)
        ?: return TarRefusal.Slip(member.name, "entry '${member.name}' is absolute, contains NUL, or escapes the extraction root")

    // [audit3 F-01] rule 5, checked before anything is written: the parent
    // chain below starts at `dest`, so `dest` itself is the one component no
    // member name can put into position to be examined.
    if (Files.isSymbolicLink(dest)) {
        return TarRefusal.Slip(
            member.name,
            "entry '${member.name}' would write through the extraction root '$dest', which is itself a symlink — refusing (tar slip)",
        )
    }
    if ("" in declaredLinks) {
        // Unreachable while a root type `2` entry is refused just below — kept
        // so that the invariant "no member may be written once the root has
        // been replaced by a link" does not depend on the branch above.
        return TarRefusal.Slip(
            member.name,
            "entry '${member.name}' would write through the extraction root, which this archive replaced with a symlink — refusing (tar slip)",
        )
    }

    if (segments.isEmpty()) {
        return if (member.type == '5') {
            null
        } else {
            TarRefusal.Slip(
                member.name,
                "entry '${member.name}' names the extraction root itself with type '${member.type}'; only a directory entry ('5') may — refusing (tar slip)",
            )
        }
    }

    // [L2S] A symlink member whose TARGET points into PRoot's backing store:
    // the archive is either a raw snapshot of host-side links (never a usable
    // backup — those links die with their originals) or an attempt to plant a
    // name that PRoot's reference count does not know about. Checked here, in
    // the validate pass, so the whole archive is refused before any write.
    if (member.type == '2') {
        l2sLinkNameRefusal(member.linkName)?.let { detail ->
            return TarRefusal.BackingStore(member.name, detail)
        }
    }

    var current = dest
    for (i in 0 until segments.size - 1) {
        current = current.resolve(segments[i])
        val prefix = segments.subList(0, i + 1).joinToString("/")
        if (prefix in declaredLinks) {
            return TarRefusal.Slip(
                member.name,
                "entry '${member.name}' writes through the symlink '$prefix' declared by this archive — refusing (tar slip)",
            )
        }
        if (Files.isSymbolicLink(current)) {
            return TarRefusal.Slip(
                member.name,
                "entry '${member.name}' writes through the symlink '${current}' — refusing (tar slip)",
            )
        }
    }
    return null
}

private fun applyMetadata(target: Path, member: TarMember) {
    try {
        Files.setLastModifiedTime(target, FileTime.from(member.mtimeSeconds, TimeUnit.SECONDS))
    } catch (_: Exception) {
        // Not fatal: an mtime we could not set must not fail the extraction.
    }
    if (member.mode == 0) return
    try {
        Files.setPosixFilePermissions(target, permissionsOf(member.mode))
    } catch (_: Exception) {
        // Non-POSIX filesystems (or a mode the platform rejects) — content is
        // what matters; the mode is best-effort exactly like `tar` without -p.
    }
}

internal fun permissionsOf(mode: Int): Set<PosixFilePermission> {
    val out = HashSet<PosixFilePermission>()
    val table = listOf(
        PosixFilePermission.OWNER_READ to 0b100_000_000,
        PosixFilePermission.OWNER_WRITE to 0b010_000_000,
        PosixFilePermission.OWNER_EXECUTE to 0b001_000_000,
        PosixFilePermission.GROUP_READ to 0b000_100_000,
        PosixFilePermission.GROUP_WRITE to 0b000_010_000,
        PosixFilePermission.GROUP_EXECUTE to 0b000_001_000,
        PosixFilePermission.OTHERS_READ to 0b000_000_100,
        PosixFilePermission.OTHERS_WRITE to 0b000_000_010,
        PosixFilePermission.OTHERS_EXECUTE to 0b000_000_001,
    )
    for ((perm, bit) in table) if (mode and bit != 0) out.add(perm)
    return out
}

/**
 * Streaming ustar reader: `next()` returns the next logical member (resolving
 * GNU `L`/`K` long names and pax `path=`/`linkpath=` records into it), and the
 * caller then either [copyData] or [skipData].
 *
 * The contract is "always consume the data before calling `next()` again" —
 * enforced by tracking how many bytes of the current member are outstanding,
 * so a caller that forgot to consume them cannot silently desynchronize.
 */
internal class TarReader(
    private val source: InputStream,
    /**
     * [FULLSCAN-1119 R2 F-03] Ceiling on ACTUAL payload bytes this reader may
     * consume. The declared-size gate in [tarValidate]/[tarExtract] already
     * refuses a bomb from its header alone; this one is the belt for a stream
     * whose copy request exceeds its header, so "we stop at N bytes" is a property of the reader rather
     * than of every caller's arithmetic.
     */
    private val maxPayloadBytes: Long = PayloadSizePolicy.MAX_FILE_BYTES,
) {
    private var pendingData = 0L
    private var declaredPayloadBytes = 0L
    private var longName: String? = null
    private var longLink: String? = null
    private var paxPath: String? = null
    private var paxLink: String? = null

    /** Actual payload bytes consumed so far (copied and skipped alike). */
    var consumedBytes = 0L
        private set

    /** pax extension headers consumed so far (only path/linkpath are honoured). */
    var paxHeaders = 0L
        private set

    fun next(): TarMember? {
        requirePaused()
        var zeroBlocks = 0
        while (true) {
            val block = readBlock() ?: return null
            if (block.all { it == 0.toByte() }) {
                zeroBlocks++
                if (zeroBlocks >= 2) return null
                continue
            }
            val member = parseHeader(block)
            if (member.size > maxPayloadBytes || declaredPayloadBytes > maxPayloadBytes - member.size) {
                throw TarPayloadBudgetExceeded("archive payload exceeded the byte budget: used=$declaredPayloadBytes next=${member.size} max=$maxPayloadBytes")
            }
            declaredPayloadBytes += member.size
            when (member.type) {
                'L' -> {
                    longName = readText(member.size)
                    continue
                }
                'K' -> {
                    longLink = readText(member.size)
                    continue
                }
                'x', 'g' -> {
                    paxHeaders++
                    // [FULLSCAN-1119 F-14] UTF-8 calibration: the record length in
                    // a pax header counts BYTES, so the parser must walk bytes.
                    // Decoding first and then counting in chars is what swapped
                    // CJK names for "????" (loop stopped early) or glued the next
                    // record onto the path.
                    applyPax(readRaw(member.size))
                    continue
                }
                else -> {
                    val name = paxPath ?: longName ?: member.name
                    val link = paxLink ?: longLink ?: member.linkName
                    paxPath = null
                    paxLink = null
                    longName = null
                    longLink = null
                    pendingData = member.size
                    return member.copy(name = name, linkName = link)
                }
            }
        }
    }

    /** Copy the current member's payload, rejecting a truncated archive. */
    fun copyData(sink: OutputStream, size: Long) {
        if (size.toLong() != pendingData) {
            // A pax `size=` override we do not model: copy what the header says.
            pendingData = size
        }
        val buffer = ByteArray(COPY_BUFFER)
        var left = pendingData
        while (left > 0) {
            val read = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) throw EOFException("archive truncated ${left} bytes into an entry")
            chargePayload(read.toLong())
            sink.write(buffer, 0, read)
            left -= read
        }
        pendingData = 0
        skipPadding(size)
    }

    /** Consume the current member's payload without copying it. */
    fun skipData() {
        var left = pendingData
        val buffer = ByteArray(COPY_BUFFER)
        while (left > 0) {
            val read = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) throw EOFException("archive truncated ${left} bytes into an entry")
            chargePayload(read.toLong())
            left -= read
        }
        skipPadding(pendingData)
        pendingData = 0
    }

    /**
     * [FULLSCAN-1119 R2 F-03] Count actual payload bytes and refuse to read past
     * the ceiling. Thrown (not returned) so every caller — copy, skip, and any
     * future one — stops at the same boundary; both passes already turn an
     * exception into a refusal with the message attached.
     */
    private fun chargePayload(additional: Long) {
        if (additional > maxPayloadBytes || consumedBytes > maxPayloadBytes - additional) {
            throw TarPayloadBudgetExceeded(
                "archive payload exceeded the byte budget: read=${consumedBytes + additional} max=$maxPayloadBytes",
            )
        }
        consumedBytes += additional
    }

    private fun requirePaused() {
        if (pendingData != 0L) {
            throw IllegalStateException("$pendingData bytes of the previous member were not consumed")
        }
    }

    private fun readBlock(): ByteArray? {
        val block = ByteArray(BLOCK_SIZE)
        var filled = 0
        while (filled < BLOCK_SIZE) {
            val read = source.read(block, filled, BLOCK_SIZE - filled)
            if (read < 0) return if (filled == 0) null else throw EOFException("partial block at end of archive")
            filled += read
        }
        return block
    }

    /** Read a metadata member's payload raw (size-checked, padding skipped). */
    private fun readRaw(size: Long): ByteArray {
        if (size <= 0 || size > MAX_LONG_NAME_BYTES) throw EOFException("implausible long-name size $size")
        val bytes = ByteArray(size.toInt())
        var filled = 0
        while (filled < bytes.size) {
            val read = source.read(bytes, filled, bytes.size - filled)
            if (read < 0) throw EOFException("archive truncated in a long-name record")
            chargePayload(read.toLong())
            filled += read
        }
        skipPadding(size)
        return bytes
    }

    /** GNU `L`/`K` payload: a NUL-terminated name, i.e. plain text. */
    private fun readText(size: Long): String =
        readRaw(size).toString(StandardCharsets.UTF_8).trimEnd('\u0000')

    private fun skipBytes(count: Long) {
        var left = count
        val buffer = ByteArray(COPY_BUFFER)
        while (left > 0) {
            val read = source.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) throw EOFException("archive truncated ${left} bytes into an entry")
            left -= read
        }
    }

    private fun skipPadding(size: Long) {
        val pad = (BLOCK_SIZE - (size % BLOCK_SIZE)) % BLOCK_SIZE
        if (pad > 0) skipBytes(pad)
    }

    /**
     * Parse a pax extended-header payload (typeflag `x`/`g`).
     *
     * Record grammar (POSIX pax / GNU tar): `"<LEN> <KEY>=<VALUE>\n"` where
     * `LEN` is the record's total length in **BYTES** — the decimal digits of
     * `LEN` themselves, the separating space, `KEY`, `=`, `VALUE` and the
     * trailing newline.
     *
     * [FULLSCAN-1119 F-14] The offsets below are byte offsets into [payload]
     * and only the key/value slices are decoded as UTF-8. The previous version
     * scanned a decoded `String` while advancing by the byte count, which is
     * only correct while every byte is one char:
     *   - a 139-byte `path=` record inside a 55-char header made
     *     `cursor + length > text.length` stop the loop ⇒ the long CJK name was
     *     DROPPED and the (truncated) ustar name was used instead;
     *   - a shorter CJK path overshot the record end ⇒ the value swallowed the
     *     following record (`中文.txt\n20 mtime=1700000000`).
     * Both are covered by `OffloadBoundsTest` (pax UTF-8 cases).
     */
    private fun applyPax(payload: ByteArray) {
        var cursor = 0
        while (cursor < payload.size) {
            val space = indexOfByte(payload, PAX_SPACE, cursor)
            if (space < 0) break
            val length = parsePaxLength(payload, cursor, space) ?: break
            // A record must fit inside this payload: `length` counts from
            // [cursor] inclusive. (Also keeps the Int addition in range.)
            if (length <= space - cursor + 1 || length > payload.size - cursor) break
            val recordEnd = cursor + length
            // The newline is part of LEN but not part of the value.
            val bodyEnd = if (payload[recordEnd - 1] == PAX_NEWLINE) recordEnd - 1 else recordEnd
            val eq = indexOfByte(payload, PAX_EQUALS, space + 1).takeIf { it in (space + 1) until bodyEnd }
            if (eq != null) {
                when (String(payload, space + 1, eq - space - 1, StandardCharsets.UTF_8)) {
                    "path" -> paxPath = String(payload, eq + 1, bodyEnd - eq - 1, StandardCharsets.UTF_8)
                    "linkpath" -> paxLink = String(payload, eq + 1, bodyEnd - eq - 1, StandardCharsets.UTF_8)
                }
            }
            cursor = recordEnd
        }
    }

    private fun indexOfByte(buf: ByteArray, target: Byte, from: Int): Int {
        var i = from
        while (i < buf.size) {
            if (buf[i] == target) return i
            i++
        }
        return -1
    }

    /** Decimal digits in `[from, until)`, or null when the field is not one. */
    private fun parsePaxLength(buf: ByteArray, from: Int, until: Int): Int? {
        if (until <= from) return null
        var value = 0L
        for (i in from until until) {
            val c = buf[i].toInt() - '0'.code
            if (c < 0 || c > 9) return null
            value = value * 10 + c
            if (value > Int.MAX_VALUE) return null
        }
        return value.toInt()
    }
}

/** Parse one 512-byte header block. Throws [IllegalStateException] on a bad checksum. */
internal fun parseHeader(block: ByteArray): TarMember {
    val expected = parseOctal(block, CHECKSUM_OFFSET, CHECKSUM_LENGTH, signed = true)
    val actual = checksum(block)
    if (expected != actual) {
        throw IllegalStateException("header checksum mismatch (stored %s, computed %s)".format(expected, actual))
    }
    val size = parseOctal(block, SIZE_OFFSET, SIZE_LENGTH, signed = false)
    val mode = parseOctal(block, MODE_OFFSET, MODE_LENGTH, signed = false).toInt()
    val mtime = parseOctal(block, MTIME_OFFSET, MTIME_LENGTH, signed = false)
    val rawName = text(block, NAME_OFFSET, NAME_LENGTH)
    val prefix = if (magic(block)) text(block, PREFIX_OFFSET, PREFIX_LENGTH) else ""
    val name = if (prefix.isEmpty()) rawName else "$prefix/$rawName"
    val linkName = text(block, LINKNAME_OFFSET, LINKNAME_LENGTH)
    return TarMember(name, block[TYPEFLAG_OFFSET].toInt().toChar(), size, mode, mtime, linkName)
}

private fun magic(block: ByteArray): Boolean =
    block[MAGIC_OFFSET] == 'u'.code.toByte() && block[MAGIC_OFFSET + 1] == 's'.code.toByte()

private fun checksum(block: ByteArray): Long {
    var sum = 0L
    for (i in block.indices) {
        sum += if (i in CHECKSUM_OFFSET until CHECKSUM_OFFSET + CHECKSUM_LENGTH) 32L else (block[i].toLong() and 0xFF)
    }
    return sum
}

/** Octal field → value. Base-256 (high bit set) is refused rather than misread. */
private fun parseOctal(block: ByteArray, offset: Int, length: Int, signed: Boolean): Long {
    val first = block[offset].toInt() and 0xFF
    if (first and 0x80 != 0) throw IllegalStateException("base-256 numeric fields are not supported")
    var value = 0L
    for (i in offset until offset + length) {
        val c = block[i].toInt() and 0xFF
        if (c == 0 || c == ' '.code) continue
        if (c < '0'.code || c > '7'.code) {
            if (signed) return -1L
            throw IllegalStateException("non-octal byte in a numeric field")
        }
        value = value * 8 + (c - '0'.code)
    }
    return value
}

private fun text(block: ByteArray, offset: Int, length: Int): String =
    block.copyOfRange(offset, offset + length)
        .toString(StandardCharsets.UTF_8)
        .substringBefore('\u0000')

// ── serialization ───────────────────────────────────────────────────────────

private fun writeHeader(sink: OutputStream, member: TarMember) {
    // GNU 'K' long-link record: a symlink target that does not fit the
    // 100-byte linkname field would otherwise be SILENTLY TRUNCATED by
    // putText below — the archive would read back with the wrong target.
    // The reader side has parsed GNU 'K' since v1; the writer now produces
    // the same out-of-band record it already produces for 'L' long names.
    // The real header repeats the target truncated to the field, exactly
    // like GNU tar. (audit-1014 B4b)
    val longLink = if (member.linkName.toByteArray(StandardCharsets.UTF_8).size > LINKNAME_LENGTH - 1) {
        member.linkName.toByteArray(StandardCharsets.UTF_8) + 0
    } else null
    if (longLink != null) {
        val kblock = ByteArray(BLOCK_SIZE)
        putText(kblock, NAME_OFFSET, NAME_LENGTH, "././@LongLink")
        putInt(kblock, MODE_OFFSET, MODE_LENGTH, 0b110_100_100)
        putInt(kblock, SIZE_OFFSET, SIZE_LENGTH, longLink.size.toLong())
        putInt(kblock, MTIME_OFFSET, MTIME_LENGTH, member.mtimeSeconds)
        kblock[TYPEFLAG_OFFSET] = 'K'.code.toByte()
        putText(kblock, MAGIC_OFFSET, MAGIC_LENGTH, "ustar")
        putFixed(kblock, VERSION_OFFSET, VERSION_LENGTH, "00")
        finishBlock(kblock)
        sink.write(kblock)
        sink.write(longLink)
        sink.write(ByteArray(((BLOCK_SIZE - (longLink.size % BLOCK_SIZE)) % BLOCK_SIZE)))
    }
    val block = ByteArray(BLOCK_SIZE)
    val split = splitUstarName(member.name)
    if (split == null) {
        // GNU long name: an out-of-band 'L' member carries the full path.
        val bytes = member.name.toByteArray(StandardCharsets.UTF_8) + 0
        putText(block, NAME_OFFSET, NAME_LENGTH, "././@LongLink")
        putInt(block, MODE_OFFSET, MODE_LENGTH, 0b110_100_100)
        putInt(block, SIZE_OFFSET, SIZE_LENGTH, bytes.size.toLong())
        putInt(block, MTIME_OFFSET, MTIME_LENGTH, member.mtimeSeconds)
        block[TYPEFLAG_OFFSET] = 'L'.code.toByte()
        putText(block, MAGIC_OFFSET, MAGIC_LENGTH, "ustar")
        putFixed(block, VERSION_OFFSET, VERSION_LENGTH, "00")
        finishBlock(block)
        sink.write(block)
        sink.write(bytes)
        sink.write(ByteArray(((BLOCK_SIZE - (bytes.size % BLOCK_SIZE)) % BLOCK_SIZE)))
        // The real header repeats the name, truncated to the field.
        putText(block, NAME_OFFSET, NAME_LENGTH, member.name)
        putText(block, PREFIX_OFFSET, PREFIX_LENGTH, "")
    } else {
        putText(block, NAME_OFFSET, NAME_LENGTH, split.second)
        putText(block, PREFIX_OFFSET, PREFIX_LENGTH, split.first)
    }
    putInt(block, MODE_OFFSET, MODE_LENGTH, member.mode.toLong())
    putInt(block, UID_OFFSET, UID_LENGTH, 0L)
    putInt(block, GID_OFFSET, GID_LENGTH, 0L)
    putInt(block, SIZE_OFFSET, SIZE_LENGTH, member.size)
    putInt(block, MTIME_OFFSET, MTIME_LENGTH, member.mtimeSeconds)
    block[TYPEFLAG_OFFSET] = member.type.code.toByte()
    putText(block, LINKNAME_OFFSET, LINKNAME_LENGTH, member.linkName)
    putText(block, MAGIC_OFFSET, MAGIC_LENGTH, "ustar")
    putFixed(block, VERSION_OFFSET, VERSION_LENGTH, "00")
    putText(block, UNAME_OFFSET, UNAME_LENGTH, "")
    putText(block, GNAME_OFFSET, GNAME_LENGTH, "")
    finishBlock(block)
    sink.write(block)
}

/**
 * Split [name] across the `name`/`prefix` pair when it does not fit the fields.
 * The LAST '/' that leaves both halves in range wins, because a larger prefix
 * keeps the (100-byte) name field as short as possible.
 * Returns null when no split fits — the caller then emits a GNU long name.
 *
 * The ceilings are the field sizes **minus one**: [putText] reserves the final
 * byte for the NUL terminator (`count = minOf(bytes.size, length - 1)`), so a
 * 100-byte name written into a 100-byte field loses its last character — a
 * `.py` becomes `.p`, and a multi-byte UTF-8 character gets cut in half — with
 * nothing on the write path to report it. `NAME_LENGTH - 1` / `PREFIX_LENGTH - 1`
 * keep the "does it fit" question in sync with what the writer can actually
 * store, and push anything one byte larger onto the GNU long-name record, which
 * has no such ceiling. This mirrors the linkname test in [writeHeader]
 * (`> LINKNAME_LENGTH - 1`), which had always accounted for the terminator.
 * (deep-audit-1019 ISSUE-03)
 */
internal fun splitUstarName(name: String): Pair<String, String>? {
    if (utf8Length(name) <= NAME_LENGTH - 1) return "" to name
    var best = -1
    for (i in name.indices) {
        if (name[i] != '/') continue
        val prefix = name.substring(0, i)
        val rest = name.substring(i + 1)
        if (rest.isEmpty()) continue
        if (utf8Length(prefix) <= PREFIX_LENGTH - 1 && utf8Length(rest) <= NAME_LENGTH - 1) best = i
    }
    if (best < 0) return null
    return name.substring(0, best) to name.substring(best + 1)
}

private fun utf8Length(s: String): Int = s.toByteArray(StandardCharsets.UTF_8).size

private fun finishBlock(block: ByteArray) {
    for (i in CHECKSUM_OFFSET until CHECKSUM_OFFSET + CHECKSUM_LENGTH) block[i] = ' '.code.toByte()
    val sum = checksum(block)
    val text = octal(sum, 6)
    for (i in text.indices) block[CHECKSUM_OFFSET + i] = text[i].code.toByte()
    block[CHECKSUM_OFFSET + 6] = 0
    block[CHECKSUM_OFFSET + 7] = ' '.code.toByte()
}

/** Fixed-width field with NO terminator (magic / version): every byte counts. */
private fun putFixed(block: ByteArray, offset: Int, length: Int, value: String) {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    System.arraycopy(bytes, 0, block, offset, minOf(bytes.size, length))
}

private fun putText(block: ByteArray, offset: Int, length: Int, value: String) {
    val bytes = value.toByteArray(StandardCharsets.UTF_8)
    val count = minOf(bytes.size, length - 1)
    System.arraycopy(bytes, 0, block, offset, count)
}

private fun putInt(block: ByteArray, offset: Int, length: Int, value: Long) {
    val text = octal(value, length - 1)
    for (i in text.indices) block[offset + i] = text[i].code.toByte()
}

private fun octal(value: Long, digits: Int): String {
    val text = java.lang.Long.toOctalString(if (value < 0) 0L else value)
    return if (text.length >= digits) text.substring(text.length - digits) else "0".repeat(digits - text.length) + text
}

private fun copy(input: InputStream, sink: OutputStream, size: Long) {
    val buffer = ByteArray(COPY_BUFFER)
    var left = size
    while (left > 0) {
        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
        if (read < 0) throw EOFException("file shrank while archiving (${left} bytes short)")
        sink.write(buffer, 0, read)
        left -= read
    }
}

/** Zero-fill [count] bytes in COPY_BUFFER chunks — never one huge allocation. */
private fun writeZeros(sink: OutputStream, count: Long) {
    if (count <= 0) return
    val chunk = ByteArray(minOf(count, COPY_BUFFER.toLong()).toInt())
    var left = count
    while (left > 0) {
        val n = minOf(left, chunk.size.toLong()).toInt()
        sink.write(chunk, 0, n)
        left -= n
    }
}

/** Bytes of padding that take a payload of [size] to the 512-byte boundary. */
private fun boundaryPad(size: Long): Int =
    ((BLOCK_SIZE - (size % BLOCK_SIZE)) % BLOCK_SIZE).toInt()

// ── constants ───────────────────────────────────────────────────────────────

private const val BLOCK_SIZE = 512
private const val NAME_OFFSET = 0
private const val NAME_LENGTH = 100
private const val MODE_OFFSET = 100
private const val MODE_LENGTH = 8
private const val UID_OFFSET = 108
private const val UID_LENGTH = 8
private const val GID_OFFSET = 116
private const val GID_LENGTH = 8
private const val SIZE_OFFSET = 124
private const val SIZE_LENGTH = 12
private const val MTIME_OFFSET = 136
private const val MTIME_LENGTH = 12
private const val CHECKSUM_OFFSET = 148
private const val CHECKSUM_LENGTH = 8
private const val TYPEFLAG_OFFSET = 156
private const val LINKNAME_OFFSET = 157
private const val LINKNAME_LENGTH = 100
private const val MAGIC_OFFSET = 257
private const val MAGIC_LENGTH = 6
private const val VERSION_OFFSET = 263
private const val VERSION_LENGTH = 2
private const val UNAME_OFFSET = 265
private const val UNAME_LENGTH = 32
private const val GNAME_OFFSET = 297
private const val GNAME_LENGTH = 32
private const val PREFIX_OFFSET = 345
private const val PREFIX_LENGTH = 155

private const val COPY_BUFFER = 64 * 1024

/** [FULLSCAN-1119 R2 F-03] Raised by [TarReader] when actual payload bytes pass the ceiling. */
internal class TarPayloadBudgetExceeded(message: String) : Exception(message)

/** Names listed in `skipped_names`; the COUNT is always exact. */
private const val MAX_REPORTED_SKIPS = 20

/**
 * ponytail: a pax/GNU long-name record above 1 MiB is refused rather than
 * allocated — the field is a path, and a 1 MiB "path" is not one.
 * 天花板: a real archive with a path longer than 1 MiB (it cannot exist on any
 * filesystem this handler can reach).
 * 升级触发: an archive that legitimately needs it fails with a clear error.
 */
private const val MAX_LONG_NAME_BYTES = 1L * 1024 * 1024

// [FULLSCAN-1119 F-14] pax record delimiters — parsed as bytes, never as chars.
private val PAX_SPACE = ' '.code.toByte()
private val PAX_EQUALS = '='.code.toByte()
private val PAX_NEWLINE = '\n'.code.toByte()
