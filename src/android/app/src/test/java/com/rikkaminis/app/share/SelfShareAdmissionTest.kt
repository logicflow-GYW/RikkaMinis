package com.rikkaminis.app.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SHARE-SELF-RECEIVE-1203] The narrow self-share admission channel.
 *
 * Device evidence for the defect (real log, 2026-12-03 10:09/10:26):
 * sharing a `.md` from the shared workspace to Minis itself logged
 * `refused shared uri (content://<pkg>.fileprovider/global/shared/…):
 * OwnFileProvider` and `no shareable items extracted`, so the sheet dismissed
 * with nothing in the composer.
 *
 * The channel is supposed to be NARROW, so most arms here are refusals. The
 * positive controls are the three user-content roots; the negative controls
 * cover the shapes the user-id / root / traversal rules exist for. A silent
 * widening (a prefix accepted without its sub-directory, a prefixed authority
 * accepted, a symlink escaping its root) shows up red instead of adjusting the
 * answer.
 */
class SelfShareAdmissionTest {

    private val pkg = "com.rikkaminis.app"
    private val ownAuthority = "$pkg.fileprovider"
    private val dataDir = "/data/user/0/$pkg"
    private val files = "$dataDir/files"
    private val cache = "$dataDir/cache"

    private fun roots(): List<SelfShareRoot> = listOf(
        SelfShareRoot("global", "$files/minis-global", listOf("shared")),
        SelfShareRoot("sessions", "$files/minis-sessions"),
        SelfShareRoot("media", "$files/media"),
        SelfShareRoot(
            "share", "$cache/share",
            allowedExtensions = setOf("png", "jpg", "jpeg", "webp", "gif"),
        ),
        SelfShareRoot(
            "large-messages", "$cache/large-messages",
            allowedExtensions = setOf("txt", "md"),
        ),
    )

    private fun denied(): List<String> = listOf(
        "$dataDir/databases",
        "$dataDir/shared_prefs",
        "$files/logs",
        "$files/alpine-rootfs",
        "$files/updates",
    )

    /** Kernel-ish lexical canonicalization plus two emulated symlinks. */
    private fun canonical(raw: String): String? = when {
        raw.contains("/unresolvable") -> null
        raw.startsWith("$files/minis-sessions/escape") ->
            "$dataDir/databases" + raw.removePrefix("$files/minis-sessions/escape")
        raw.startsWith("$files/minis-sessions/to-media") ->
            "$files/media" + raw.removePrefix("$files/minis-sessions/to-media")
        raw.contains("..") || raw.contains("/./") || raw.endsWith("/.") -> {
            val out = ArrayList<String>()
            for (seg in raw.split('/')) {
                when (seg) {
                    "", "." -> Unit
                    ".." -> if (out.isNotEmpty()) out.removeAt(out.size - 1)
                    else -> out.add(seg)
                }
            }
            "/" + out.joinToString("/")
        }
        else -> raw
    }

    private fun admit(
        authority: String? = ownAuthority,
        path: String?,
        encodedPath: String? = path,
        rootList: List<SelfShareRoot> = roots(),
        deniedList: List<String> = denied(),
        canonicalize: (String) -> String? = ::canonical,
    ) = admitSelfShareUri(
        authority = authority,
        path = path,
        encodedPath = encodedPath,
        ownProviderAuthority = ownAuthority,
        roots = rootList,
        deniedSubtrees = deniedList,
        canonicalize = canonicalize,
    )

    private fun refusalOf(verdict: SelfShareAdmission): SelfShareRefusal? =
        (verdict as? SelfShareAdmission.Refused)?.reason

    // ── positive controls: the flows the fix exists for ────────────────────

    @Test
    fun `the recorded device uri is admitted with its canonical host path`() {
        val path = "/global/shared/work/memory-automation-audit-1202/design/README.md"
        val verdict = admit(path = path)
        assertTrue("expected admission, got $verdict", verdict is SelfShareAdmission.Admitted)
        verdict as SelfShareAdmission.Admitted
        assertEquals("$files/minis-global/shared/work/memory-automation-audit-1202/design/README.md", verdict.canonicalPath)
        assertEquals("global", verdict.root)
    }

    @Test
    fun `a chat attachment under the session root is admitted`() {
        val path = "/sessions/0b0c/attachments/photo.png"
        val verdict = admit(path = path)
        assertEquals("$files/minis-sessions/0b0c/attachments/photo.png", (verdict as SelfShareAdmission.Admitted).canonicalPath)
    }

    @Test
    fun `a media blob is admitted`() {
        val path = "/media/2026/12/03/video.mp4"
        val verdict = admit(path = path)
        assertEquals("$files/media/2026/12/03/video.mp4", (verdict as SelfShareAdmission.Admitted).canonicalPath)
    }

    // ── root allow-list ────────────────────────────────────────────────────

    @Test
    fun `the alpine rootfs is not a shareable root`() {
        assertEquals(
            SelfShareRefusal.RootNotAllowed,
            refusalOf(admit(path = "/rootfs/var/minis/memory/GLOBAL.md")),
        )
    }

    @Test
    fun `app logs are not a shareable root`() {
        assertEquals(
            SelfShareRefusal.RootNotAllowed,
            refusalOf(admit(path = "/logs/minis-2026-12-03.log")),
        )
    }

    @Test
    fun `downloaded update apks are not a shareable root`() {
        assertEquals(
            SelfShareRefusal.RootNotAllowed,
            refusalOf(admit(path = "/updates/android-latest.apk")),
        )
    }

    @Test
    fun `the databases root is not a shareable root`() {
        assertEquals(
            SelfShareRefusal.RootNotAllowed,
            refusalOf(admit(path = "/databases/minis.db")),
        )
    }

    @Test
    fun `the shared-prefs root is not a shareable root`() {
        assertEquals(
            SelfShareRefusal.RootNotAllowed,
            refusalOf(admit(path = "/shared_prefs/prefs.xml")),
        )
    }

    // ── sub-directory restriction inside an allow-listed root ──────────────

    @Test
    fun `global memory is refused even though global is an allowed root`() {
        assertEquals(
            SelfShareRefusal.PrefixNotAllowed,
            refusalOf(admit(path = "/global/memory/GLOBAL.md")),
        )
    }

    @Test
    fun `global skills are refused`() {
        assertEquals(
            SelfShareRefusal.PrefixNotAllowed,
            refusalOf(admit(path = "/global/skills/x/SKILL.md")),
        )
    }

    @Test
    fun `a root base with no file below it is refused`() {
        assertEquals(
            SelfShareRefusal.PrefixNotAllowed,
            refusalOf(admit(path = "/global/shared")),
        )
        assertEquals(
            SelfShareRefusal.EmptyPath,
            refusalOf(admit(path = "/sessions")),
        )
    }

    // ── traversal spellings ────────────────────────────────────────────────

    @Test
    fun `dot-dot segments are refused before canonicalization`() {
        assertEquals(
            SelfShareRefusal.PathTraversal,
            refusalOf(admit(path = "/global/shared/../../databases/minis.db")),
        )
        assertEquals(
            SelfShareRefusal.PathTraversal,
            refusalOf(admit(path = "/sessions/../media/x.jpg")),
        )
        assertEquals(
            SelfShareRefusal.PathTraversal,
            refusalOf(admit(path = "/media/./x.jpg")),
        )
    }

    @Test
    fun `empty path segments are refused`() {
        assertEquals(
            SelfShareRefusal.PathTraversal,
            refusalOf(admit(path = "/sessions//attachments/a.png")),
        )
    }

    @Test
    fun `a path that is not root-relative is refused`() {
        assertEquals(SelfShareRefusal.EmptyPath, refusalOf(admit(path = "sessions/a.png")))
        assertEquals(SelfShareRefusal.EmptyPath, refusalOf(admit(path = null, encodedPath = null)))
        assertEquals(SelfShareRefusal.EmptyPath, refusalOf(admit(path = "")))
    }

    @Test
    fun `percent-encoded traversal in the raw path is refused`() {
        for (encoded in listOf(
            "/global/shared/%2e%2e/%2e%2e/databases/minis.db",
            "/global/shared/a%2Fb",
            "/global/shared/a%5Cb",
            "/global/shared/a%00b",
        )) {
            assertEquals(
                "encoded=$encoded",
                SelfShareRefusal.EncodedTraversal,
                refusalOf(admit(path = "/global/shared/x", encodedPath = encoded)),
            )
        }
    }

    // ── canonical containment / symlink escapes ────────────────────────────

    @Test
    fun `a symlink escaping into the databases dir is refused`() {
        assertEquals(
            SelfShareRefusal.OutsideRoot,
            refusalOf(admit(path = "/sessions/escape/minis.db")),
        )
    }

    @Test
    fun `a symlink into a different allow-listed root is refused`() {
        // Both roots are shareable, but the URI names the session root; a link
        // that resolves into media/ is a different file than the one named.
        assertEquals(
            SelfShareRefusal.OutsideRoot,
            refusalOf(admit(path = "/sessions/to-media/x.jpg")),
        )
    }

    @Test
    fun `a path the fixture cannot canonicalize is refused, not admitted`() {
        assertEquals(
            SelfShareRefusal.CanonicalizationFailed,
            refusalOf(admit(path = "/sessions/unresolvable/a.png")),
        )
    }

    @Test
    fun `the denied-subtree belt still fires inside an allowed root`() {
        // Synthetic roots: the whole files dir is "allowed", and logs/ is denied.
        // Reachable only if the allow-list is misconfigured — which is the point.
        val verdict = admit(
            path = "/all/logs/minis.log",
            rootList = listOf(SelfShareRoot("all", files)),
            deniedList = listOf("$files/logs"),
        )
        assertEquals(SelfShareRefusal.DeniedSubtree, refusalOf(verdict))
    }

    // ── forged authority shapes ────────────────────────────────────────────

    @Test
    fun `user-id prefixed own authorities are refused`() {
        for (authority in listOf("0@$ownAuthority", "10@$ownAuthority", "999@$ownAuthority")) {
            val verdict = admit(authority = authority, path = "/global/shared/a.md")
            assertEquals(authority, SelfShareRefusal.UserIdPrefixedAuthority, refusalOf(verdict))
        }
    }

    @Test
    fun `another provider authority is not handled by this channel`() {
        assertEquals(
            SelfShareRefusal.NotThisAuthority,
            refusalOf(admit(authority = "com.other.app.provider", path = "/global/shared/a.md")),
        )
        assertEquals(
            SelfShareRefusal.NotThisAuthority,
            refusalOf(admit(authority = null, path = "/global/shared/a.md")),
        )
    }

    @Test
    fun `the general gate still refuses the same uri before the narrow channel is consulted`() {
        // The layering contract: admitSharedUri must keep saying OwnFileProvider
        // for every own-provider URI, including an allow-listed path. The
        // narrow channel is only ever a second look at that refusal.
        val verdict = admitSharedUri(
            scheme = "content",
            authority = ownAuthority,
            path = "/global/shared/a.md",
            appDataDir = dataDir,
            ownProviderAuthority = ownAuthority,
            canonicalize = ::canonical,
        )
        assertEquals(
            SharedUriRefusal.OwnFileProvider,
            (verdict as SharedUriAdmission.Refused).reason,
        )
        // ... and a non-allowed own-provider path is refused by BOTH.
        assertEquals(
            SelfShareRefusal.RootNotAllowed,
            refusalOf(admit(path = "/databases/minis.db")),
        )
    }

    @Test
    fun `an image the app staged for the share sheet is admitted`() {
        for (name in listOf("share_img_1710.png", "clipboard_img_1.png", "table_2.png", "webapp.jpg")) {
            val verdict = admit(path = "/share/$name")
            assertEquals(name, "$cache/share/$name", (verdict as SelfShareAdmission.Admitted).canonicalPath)
        }
    }

    @Test
    fun `a single oversized reply exported to file is admitted`() {
        val verdict = admit(path = "/large-messages/msg-abc-1710.txt")
        assertEquals("$cache/large-messages/msg-abc-1710.txt", (verdict as SelfShareAdmission.Admitted).canonicalPath)
    }

    @Test
    fun `export staging refuses every content type outside its allow-list`() {
        // cache/share also holds skill zips, crash-log zips and page HTML;
        // large-messages only ever holds message text.
        assertEquals(
            SelfShareRefusal.ExtensionNotAllowed,
            refusalOf(admit(path = "/share/skill-export-abc.zip")),
        )
        assertEquals(
            SelfShareRefusal.ExtensionNotAllowed,
            refusalOf(admit(path = "/share/diagnostic.zip")),
        )
        assertEquals(
            SelfShareRefusal.ExtensionNotAllowed,
            refusalOf(admit(path = "/share/index.html")),
        )
        assertEquals(
            SelfShareRefusal.ExtensionNotAllowed,
            refusalOf(admit(path = "/large-messages/body.html")),
        )
    }

    // ── content-type restriction ───────────────────────────────────────────

    @Test
    fun `installable payload extensions are refused inside an allowed root`() {
        for (name in listOf("app.apk", "bundle.aab", "classes.dex", "APP.APK")) {
            assertEquals(
                name,
                SelfShareRefusal.BlockedExtension,
                refusalOf(admit(path = "/sessions/s/attachments/$name")),
            )
        }
    }

    @Test
    fun `an ordinary extension is not affected by the blocked list`() {
        assertTrue(admit(path = "/sessions/s/attachments/a.md") is SelfShareAdmission.Admitted)
        assertTrue(admit(path = "/sessions/s/attachments/a.zip") is SelfShareAdmission.Admitted)
        assertNull(refusalOf(admit(path = "/sessions/s/attachments/a.zip")))
    }
}