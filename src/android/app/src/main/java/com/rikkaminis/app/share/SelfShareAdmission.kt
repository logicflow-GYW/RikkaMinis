package com.rikkaminis.app.share

/**
 * [SHARE-SELF-RECEIVE-1203] The NARROW self-share channel.
 *
 * `ShareReceiverActivity` is an exported SEND/VIEW target, so [admitSharedUri]
 * refuses every `content://<pkg>.fileprovider/…` URI — that refusal is
 * deliberate: a third-party app that starts this activity makes OUR process
 * open OUR provider, so a blanket allowance would hand out every declared
 * FileProvider root on demand.
 *
 * The cost of that blanket rule: the app cannot share its OWN file back to
 * itself. Device evidence, 2026-12-03 10:09 / 10:26 (real logs):
 *
 * ```
 * [WARN] [ShareReceiver] refused shared uri
 *   (content://com.rikkaminis.app.fileprovider/global/shared/work/…/README.md):
 *   OwnFileProvider
 * [INFO] [ShareReceiver] no shareable items extracted
 * ```
 *
 * Tapping Minis in the system Sharesheet therefore dismissed the sheet and
 * staged nothing — the "选了自己但点不通" symptom. This file is the narrow
 * exception, and it is deliberately NOT a widening of [admitSharedUri]:
 *
 *  - it is only consulted when the general gate refuses with
 *    [SharedUriRefusal.OwnFileProvider], so every other rule (scheme, empty
 *    authority, private-data-dir, fail-closed canonicalization) still decides
 *    first;
 *  - it never opens a URI through the resolver. The admitted value is the
 *    CANONICAL HOST PATH, which the caller reads directly as its own uid;
 *  - the path must name one of a small, explicit set of **user-content roots**
 *    ([SelfShareRoot]); app internals — `databases/`, `shared_prefs/`,
 *    `logs/`, `updates/`, the Alpine rootfs — are not in the table and are
 *    refused as [SelfShareRefusal.RootNotAllowed];
 *  - inside a root, the path is re-canonicalized and must stay under that
 *    root's base (symlink escape ⇒ [SelfShareRefusal.OutsideRoot]), with no
 *    `.` / `..` / empty segment and no percent-encoded dot/slash/backslash/NUL
 *    ([SelfShareRefusal.PathTraversal], [SelfShareRefusal.EncodedTraversal]);
 *  - the userId-prefixed spellings Android also resolves for this provider
 *    (`0@<authority>`, `10@<authority>`) are refused outright: a legitimate
 *    `FileProvider.getUriForFile` URI never carries a user-id prefix, so the
 *    prefixed form is exactly the forged shape the general gate was written
 *    to stop;
 *  - installable/code payload extensions are refused
 *    ([SelfShareRefusal.BlockedExtension]).
 *
 * Residual risk (stated, not hidden): a hostile app that explicitly starts the
 * exported activity with a well-formed, non-prefixed own-provider URI naming a
 * file under one of these user-content roots makes the app place that file in
 * the user's composer. Nothing leaves the app without the user pressing send,
 * no path outside the roots is reachable, and no URI grant is consumed. The
 * only producer that can name such a file is this app itself.
 *
 * Pure and Android-free: every filesystem answer arrives through
 * [canonicalize], so the JVM test source set pins each arm. The caller owns
 * the final `isFile` / copy / budget work.
 */
internal data class SelfShareRoot(
    /** The FileProvider `android:name` (the URI's first path segment). */
    val name: String,
    /** Absolute host directory the provider maps [name] onto. */
    val baseDir: String,
    /**
     * Optional required leading sub-directories (below [baseDir]). Empty means
     * any file under the base. A non-empty list makes the root narrower than
     * the provider declaration — e.g. `global` exposes `shared/` only, never
     * `memory/` or `skills/`.
     */
    val requiredPrefix: List<String> = emptyList(),
    /**
     * Optional content-type restriction for shared **export staging** roots
     * (lowercase extensions, no dot). `null` = any file under the root (the
     * user-content roots). The staging dirs mix images, skill zips, crash zips
     * and page HTML, so they must be narrowed by type to keep the channel
     * "the app's own share artifacts" rather than "everything in cache".
     */
    val allowedExtensions: Set<String>? = null,
)

/** Why a self-share URI was refused. Each arm is a pinned JVM expectation. */
internal enum class SelfShareRefusal {
    /** Not our FileProvider authority — this channel has nothing to say. */
    NotThisAuthority,
    /** `0@<authority>` / `10@<authority>`: the forged, user-id-prefixed form. */
    UserIdPrefixedAuthority,
    /** No path, no segments, or nothing below the root. */
    EmptyPath,
    /** The first segment is not one of the allow-listed roots. */
    RootNotAllowed,
    /** The root is allow-listed, but this sub-directory is not. */
    PrefixNotAllowed,
    /** A `.`, `..`, empty, backslash or NUL segment. */
    PathTraversal,
    /** Percent-encoded dot / slash / backslash / NUL in the raw URI path. */
    EncodedTraversal,
    /** `canonicalize` could not resolve the base or the file: fail closed. */
    CanonicalizationFailed,
    /** The canonical file is not under the canonical root (symlink escape). */
    OutsideRoot,
    /** The canonical file lands in an explicitly denied app-internal subtree. */
    DeniedSubtree,
    /** Executable / installable payload extension. */
    BlockedExtension,
    /** The root only shares specific content types and this is not one. */
    ExtensionNotAllowed,
}

/** Verdict of [admitSelfShareUri]. */
internal sealed class SelfShareAdmission {
    /** Read this host file directly (never through the resolver). */
    data class Admitted(
        val canonicalPath: String,
        val root: String,
    ) : SelfShareAdmission()

    /** Nothing is staged and no name is claimed. */
    data class Refused(
        val reason: SelfShareRefusal,
        val detail: String? = null,
    ) : SelfShareAdmission()
}

/** Installable / executable payloads are not chat attachments. */
internal val SELF_SHARE_BLOCKED_EXTENSIONS: Set<String> = setOf(
    "apk", "apks", "xapk", "aab", "apkm", "dex", "odex", "vdex", "oat",
)

/**
 * May this own-FileProvider URI be read as a host file?
 *
 * Only called after [admitSharedUri] returned
 * [SharedUriAdmission.Refused] with [SharedUriRefusal.OwnFileProvider].
 */
internal fun admitSelfShareUri(
    authority: String?,
    path: String?,
    encodedPath: String?,
    ownProviderAuthority: String,
    roots: List<SelfShareRoot>,
    deniedSubtrees: List<String>,
    canonicalize: (String) -> String?,
): SelfShareAdmission {
    if (authority.isNullOrEmpty()) {
        return SelfShareAdmission.Refused(SelfShareRefusal.NotThisAuthority, authority)
    }
    // A legitimate getUriForFile() URI is `content://<authority>/…` with no
    // user-id prefix. Android also resolves `0@<authority>` and
    // `10@<authority>` to this provider, so the prefixed spelling is the
    // forged shape — refuse it without trying to strip the prefix.
    if (authority.contains('@')) {
        val suffix = authority.substringAfterLast('@')
        return if (suffix == ownProviderAuthority) {
            SelfShareAdmission.Refused(SelfShareRefusal.UserIdPrefixedAuthority, authority)
        } else {
            SelfShareAdmission.Refused(SelfShareRefusal.NotThisAuthority, authority)
        }
    }
    if (authority != ownProviderAuthority) {
        return SelfShareAdmission.Refused(SelfShareRefusal.NotThisAuthority, authority)
    }
    val rawEncoded = encodedPath
    if (!rawEncoded.isNullOrEmpty() && hasEncodedTraversal(rawEncoded)) {
        return SelfShareAdmission.Refused(SelfShareRefusal.EncodedTraversal, rawEncoded)
    }
    if (path.isNullOrEmpty() || !path.startsWith('/')) {
        return SelfShareAdmission.Refused(SelfShareRefusal.EmptyPath, path)
    }
    // Split WITHOUT dropping empty segments: a double slash is a traversal
    // spelling we refuse rather than silently normalize.
    val segments = path.substring(1).split('/')
    if (segments.isEmpty() || segments.any { it.isEmpty() }) {
        return SelfShareAdmission.Refused(SelfShareRefusal.PathTraversal, path)
    }
    if (segments.any { it == "." || it == ".." || it.contains('\\') || it.contains('\u0000') }) {
        return SelfShareAdmission.Refused(SelfShareRefusal.PathTraversal, path)
    }
    val root = roots.firstOrNull { it.name == segments[0] }
        ?: return SelfShareAdmission.Refused(SelfShareRefusal.RootNotAllowed, segments[0])
    val relative = segments.drop(1)
    if (relative.isEmpty()) {
        return SelfShareAdmission.Refused(SelfShareRefusal.EmptyPath, path)
    }
    val prefix = root.requiredPrefix
    if (prefix.isNotEmpty()) {
        if (relative.size <= prefix.size || relative.take(prefix.size) != prefix) {
            return SelfShareAdmission.Refused(
                SelfShareRefusal.PrefixNotAllowed,
                relative.joinToString("/"),
            )
        }
    }
    val canonicalBase = canonicalize(root.baseDir)
        ?: return SelfShareAdmission.Refused(SelfShareRefusal.CanonicalizationFailed, root.baseDir)
    val canonical = canonicalize(root.baseDir + "/" + relative.joinToString("/"))
        ?: return SelfShareAdmission.Refused(SelfShareRefusal.CanonicalizationFailed, path)
    if (canonical == canonicalBase || !isPathUnder(canonical, canonicalBase)) {
        return SelfShareAdmission.Refused(SelfShareRefusal.OutsideRoot, canonical)
    }
    for (denied in deniedSubtrees) {
        val canonicalDenied = canonicalize(denied) ?: continue
        if (isPathUnder(canonical, canonicalDenied)) {
            return SelfShareAdmission.Refused(SelfShareRefusal.DeniedSubtree, canonicalDenied)
        }
    }
    val extension = canonical.substringAfterLast('/').substringAfterLast('.', "").lowercase()
    if (extension.isNotEmpty() && extension in SELF_SHARE_BLOCKED_EXTENSIONS) {
        return SelfShareAdmission.Refused(SelfShareRefusal.BlockedExtension, extension)
    }
    val allowed = root.allowedExtensions
    if (allowed != null && extension !in allowed) {
        return SelfShareAdmission.Refused(SelfShareRefusal.ExtensionNotAllowed, extension)
    }
    return SelfShareAdmission.Admitted(canonical, root.name)
}

/**
 * Percent-encoded traversal spellings. `Uri.getPath()` decodes `%2e`/`%2f`
 * already, so this is defence in depth against a decoder that leaves them:
 * the canonical containment check is still the load-bearing guard.
 */
private fun hasEncodedTraversal(encodedPath: String): Boolean {
    val lower = encodedPath.lowercase()
    return lower.contains("%2e") || lower.contains("%2f") ||
        lower.contains("%5c") || lower.contains("%00")
}
