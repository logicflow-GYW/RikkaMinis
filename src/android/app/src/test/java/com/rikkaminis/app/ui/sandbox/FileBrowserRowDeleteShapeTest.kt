package com.rikkaminis.app.ui.sandbox

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [filebrowser-overflow-delete-1204] Source-shape contract for the row-level
 * delete affordance in the file browser.
 *
 * The decision being pinned is "a destructive row action is not a bare icon
 * sitting directly under the finger". The file browser used to end every row
 * with a bare trash `IconButton`; it now follows the shape the rest of the app
 * already uses (`MoreVert` -> `MinisMenu` -> one destructive
 * `DropdownMenuItem`).
 *
 * Why this arm exists rather than trusting the change: the file browser is
 * reached from FIVE entry points (Storage -> browse files, session storage,
 * shared folders, mounted folders, terminal container), so a regression here
 * reintroduces a one-slip delete on the most-travelled file list in the app.
 * The previous cleanup round missed this file entirely because it only scanned
 * `ui/settings`; a source-shape arm that names this exact file is what makes
 * the next round unable to miss it silently.
 *
 * Scope is deliberately narrow: it asserts the DECISION, not formatting.
 * The directory row has no decorative chevron; directory navigation remains
 * on the whole row, and the breadcrumb separator remains functional.
 *
 * Mutation-checked (each arm reddens the expected set and nothing else):
 *   - reverting to the bare trash IconButton  -> the shape + menu arms
 *   - closing the menu AFTER onDelete()       -> the ordering arm only
 *   - gating the handle on !item.isDirectory  -> the directory arm only
 *   - also removing the breadcrumb arrow      -> the navigation arm only
 *
 * This proves WIRING only; Compose rendering and touch geometry need a device.
 */
class FileBrowserRowDeleteShapeTest {

    private fun sourceOrNull(rel: String): File? {
        val viaAndroid = "src/android/app/$rel"
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            val d = dir
            if (File(d, rel).isFile) return File(d, rel)
            if (File(d, viaAndroid).isFile) return File(d, viaAndroid)
            dir = d.parentFile
        }
        return null
    }

    /** Length-preserving projection: comments cannot satisfy code assertions. */
    private fun codeOnly(body: String): String = body.lines().joinToString("\n") { line ->
        val t = line.trimStart()
        if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) {
            " ".repeat(line.length)
        } else {
            line
        }
    }

    private val screen = "src/android/app/src/main/java/com/rikkaminis/app/ui/sandbox/FileBrowserScreen.kt"
    private val chevron = "Icons.AutoMirrored.Filled.KeyboardArrowRight"

    private fun code(): String = codeOnly(
        sourceOrNull(screen)?.readText()
            ?: throw IllegalStateException("cannot locate $screen — a source-shape arm must never skip"),
    )

    /**
     * A top-level composable's body: from its declaration up to the next
     * `@Composable` (or end of file). Anchored on the declaration rather than
     * on line numbers so the arm survives unrelated edits above it.
     */
    private fun composableBody(code: String, declaration: String): String {
        val start = code.indexOf(declaration)
        if (start < 0) throw IllegalStateException("$declaration not found — gate ROT")
        val next = code.indexOf("\n@Composable", start + 1)
        return if (next < 0) code.substring(start) else code.substring(start, next)
    }

    private fun fileItemRow(): String = composableBody(code(), "private fun FileItemRow(")

    @Test
    fun `row delete is not a bare trash icon`() {
        val row = fileItemRow()
        // The old shape was `IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, ...) }`.
        assertFalse("row must not render a bare Delete icon", row.contains("Icons.Filled.Delete"))
        assertFalse("row must not render a bare Delete icon (Default)", row.contains("Icons.Default.Delete"))
        assertFalse(
            "the row's delete handle must not be an IconButton wired straight to onDelete",
            row.contains("IconButton(onClick = onDelete"),
        )
    }

    @Test
    fun `delete stays reachable through the row overflow menu`() {
        val row = fileItemRow()
        assertTrue("row must expose an overflow handle", row.contains("Icons.Filled.MoreVert"))
        assertTrue("row must open the shared MinisMenu", row.contains("MinisMenu("))
        assertTrue("dismissal must still close the row menu", row.contains("onDismissRequest = { rowMenuExpanded = false }"))
        assertTrue("delete must still be offered as a menu item", row.contains("R.string.common_delete"))
        assertTrue("the menu item must still invoke onDelete()", row.contains("onDelete()"))

        // Close before handing off: the dialog must not open on top of a
        // still-expanded menu, and cancelling must leave nothing behind.
        // Scoped to the DropdownMenuItem ON PURPOSE — the `onDismissRequest`
        // above also contains `rowMenuExpanded = false`, so comparing over the
        // whole row would let a reversed order pass (verified: that is exactly
        // how the first version of this arm stayed green under the mutation).
        val menuIdx = row.indexOf("DropdownMenuItem(")
        assertTrue("delete must live in a DropdownMenuItem", menuIdx >= 0)
        val item = row.substring(menuIdx)
        val closeIdx = item.indexOf("rowMenuExpanded = false")
        val deleteIdx = item.indexOf("onDelete()")
        assertTrue("menu item must close the menu", closeIdx >= 0)
        assertTrue("menu item must call onDelete()", deleteIdx >= 0)
        assertTrue("the menu must close BEFORE onDelete() is invoked", closeIdx < deleteIdx)
    }

    @Test
    fun `delete is still offered for directories as well as files`() {
        // [rc-1114 U-06] Gating delete on `!item.isDirectory` made the
        // ViewModel's recursive branch unreachable from the UI, so a folder the
        // user created here could not be removed at all.
        //
        // The guard is read from the statement that OPENS the handle's
        // container, not from a substring scan: an earlier version scanned only
        // between the MoreVert icon and the chevron, which sits AFTER the guard
        // and therefore could never see it (the mutation stayed green).
        val lines = fileItemRow().split("\n")
        val handleLine = lines.indexOfFirst { it.contains("Icons.Filled.MoreVert") }
        assertTrue("overflow handle missing", handleLine >= 0)
        val container = (handleLine downTo 0)
            .map { lines[it].trim() }
            .firstOrNull { it.endsWith("Box {") }
        assertTrue("the handle must be wrapped in a Box — got: $container", container != null)
        assertFalse(
            "the delete handle must not be gated on !item.isDirectory — got: $container",
            container!!.startsWith("if") || container.contains("isDirectory"),
        )
    }

    @Test
    fun `directory decoration is removed but navigation stays wired`() {
        val code = code()
        // The breadcrumb separator is a syntax symbol, not a row decoration:
        // without it the path segments run together and stop being readable as
        // separate clickable levels.
        val crumb = composableBody(code, "private fun BreadcrumbBar(")
        assertTrue("breadcrumb must keep its separator arrow", crumb.contains(chevron))
        assertFalse("directory row must not duplicate navigation with a decorative arrow", fileItemRow().contains(chevron))
        val screenBody = composableBody(code, "fun FileBrowserScreen(")
        assertTrue("directories must still navigate on row tap", screenBody.contains("viewModel.navigateTo(item)"))
        assertTrue("row must retain its click handler", fileItemRow().contains("onClick = onClick"))
    }
}
