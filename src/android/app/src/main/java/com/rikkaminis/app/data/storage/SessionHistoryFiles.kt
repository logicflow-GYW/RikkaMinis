package com.rikkaminis.app.data.storage

import com.rikkaminis.app.data.SessionHistoryPolicy
import com.rikkaminis.app.sandbox.offload.L2sInspection
import com.rikkaminis.app.sandbox.offload.inspectL2sEntry
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.LocalDate

/** Only the new history API uses this strict ownership plan; manual UI semantics stay unchanged. */
class SessionHistoryFiles(private val filesRoot: File, private val l2sRoot: File) {
    data class Plan(val sessionId: String, val roots: List<File>, val managed: Boolean)

    /** Throws BEFORE the DB transaction if ownership/mapping/inspection is unknown. */
    fun plan(id: String): Plan {
        require(SessionHistoryPolicy.validId(id)) { "Invalid session id" }
        // Android's filesDir is /data/user/0/... which canonicalizes to
        // /data/data/...: deriving from the CANONICAL root is what makes the
        // per-root "no alias" checks meaningful instead of vacuously false.
        val base = filesRoot.canonicalFile.toPath()
        requireDirectory(base)
        val sessions = base.resolve("minis-sessions")
        val media = base.resolve("media")
        val tabs = base.resolve("browser_tabs")
        val roots = arrayListOf<Path>()
        if (optionalDirectory(sessions)) roots.add(sessions.resolve(id))
        if (optionalDirectory(tabs)) roots.add(tabs.resolve("$id.json"))
        if (optionalDirectory(media)) {
            // Production layout is media/<yyyy>/<MM>/<dd>/<sid>/ (MediaStore).
            // Entries that are not that shape are SKIPPED, not fatal: one stray
            // directory must not turn every cleanup target into "unsafe". What is
            // still refused is anything we would have to traverse through a link
            // or an alias — that is the only shape where ownership is unknowable.
            for (year in children(media)) {
                if (!year.fileName.toString().matches(Regex("[0-9]{4}"))) continue
                requireDirectory(year)
                for (month in children(year)) {
                    if (!month.fileName.toString().matches(Regex("[0-9]{2}"))) continue
                    requireDirectory(month)
                    for (day in children(month)) {
                        if (!day.fileName.toString().matches(Regex("[0-9]{2}"))) continue
                        LocalDate.of(year.fileName.toString().toInt(), month.fileName.toString().toInt(), day.fileName.toString().toInt())
                        requireDirectory(day)
                        // Do not follow a same-root alias to another sid. Inspect
                        // every sid ancestor, never canonicalize it into a target.
                        for (leaf in children(day)) {
                            requireDirectory(leaf)
                            if (leaf.fileName.toString() == id) roots.add(leaf)
                        }
                    }
                }
            }
        }
        var managed = false
        val backing = l2sRoot.canonicalFile.toPath()
        var visited = 0
        for (root in roots) {
            val attrs = attributes(root) ?: continue
            require(!attrs.isSymbolicLink && (attrs.isDirectory || root == tabs.resolve("$id.json") && attrs.isRegularFile)) {
                "Owned root is not a plain directory/file"
            }
            val stack = ArrayDeque<Path>()
            stack.add(root)
            while (stack.isNotEmpty()) {
                require(++visited <= 2_000_000) { "Owned tree inspection incomplete" }
                val p = stack.removeLast()
                when (val state = inspectL2sEntry(p)) {
                    is L2sInspection.Unknown -> error("L2S inspection unknown")
                    is L2sInspection.Managed -> {
                        val target = state.chain.target.normalize()
                        require(target.parent == backing && state.chain.counted &&
                            state.chain.final?.normalize()?.parent == backing) { "Unqualified L2S root or chain" }
                        managed = true
                    }
                    is L2sInspection.Clean -> {
                        val a = state.attributes ?: error("Owned tree changed during inspection")
                        require(a.isDirectory || a.isRegularFile || a.isSymbolicLink) { "Special owned file" }
                        if (a.isDirectory) children(p).forEach(stack::add)
                    }
                }
            }
        }
        return Plan(id, roots.map(Path::toFile), managed)
    }

    fun gone(plan: Plan): Boolean = plan.roots.all { attributes(it.toPath()) == null }

    /** Re-derived relative paths only, never a caller workspace, current bind map or shell slot. */
    fun guestCommand(plan: Plan): String {
        require(SessionHistoryPolicy.validId(plan.sessionId))
        val base = filesRoot.canonicalFile.toPath()
        val paths = plan.roots.map { root ->
            val path = root.toPath().toAbsolutePath().normalize()
            require(path.startsWith(base) && path != base)
            val rel = base.relativize(path).toString()
            val sid = Regex.escape(plan.sessionId)
            require(Regex("minis-sessions/$sid|media/[0-9]{4}/[0-9]{2}/[0-9]{2}/$sid|browser_tabs/$sid\\.json").matches(rel))
            "'/__minis_history/$rel'"
        }
        return if (paths.isEmpty()) ":" else "/bin/busybox rm -rf -- ${paths.joinToString(" ")}"
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) { null }

    private fun requireDirectory(path: Path) {
        val a = attributes(path)
        require(a != null && a.isDirectory && !a.isSymbolicLink) { "Symlink or unreadable owned ancestor" }
        require(path.toFile().canonicalFile.toPath() == path) { "Aliased owned ancestor" }
    }
    private fun optionalDirectory(path: Path): Boolean {
        if (attributes(path) == null) return false
        requireDirectory(path)
        return true
    }
    private fun children(path: Path): List<Path> = Files.newDirectoryStream(path).use { it.toList() }
}
