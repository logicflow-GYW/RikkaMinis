package com.rikkaminis.app.workspace

/** Deterministic, read-only views; document grouping is NOT provenance or user approval. */
object MemoryRuleProjection {
    data class Source(val documentGroup: String, val provenanceUnknown: Boolean = true)
    data class Entry(
        val id: String,
        val text: String,
        val sources: List<Source>,
        val legacyBlock: Boolean,
    ) {
        fun rendered(): String = if (legacyBlock) text else "- $text"
    }
    data class View(
        val entries: List<Entry>,
        val totalCount: Int,
        val omittedCount: Int,
        val oversizedCount: Int,
        val legacyBlockCount: Int,
        val unknownSourceCount: Int,
        /** Includes the leading prompt separator, explanation and all entry separators. */
        val utf8Bytes: Int,
        val maxBytes: Int,
        val fragment: String?,
    )

    private val section = Regex("""^##\s+Rollup\s+(\S+)\s*$""")
    private val safeSection = Regex("""\d{4}-\d{2}-\d{2}(?:\.\.\d{4}-\d{2}-\d{2})?""")
    private val heading = Regex("""^#{1,6}\s+(.+)$""")
    private val bullet = Regex("""^[-*+]\s+(.+)$""")
    private val fence = Regex("""^\s*(`{3,}|~{3,})(.*)$""")

    /** One parse shared by injection and keyword retrieval. No I/O, cache or writes. */
    fun parse(raw: String): List<Entry> {
        // Validate the FULL document before slicing groups: damaged version metadata
        // must stay unknown even when the damage precedes a later valid section.
        visibleBody(raw)
        val unique = linkedMapOf<String, Entry>()
        var group = "legacy/unknown"
        var themeIndex = 0
        var block = mutableListOf<String>()
        var isBullet = false
        var fenceChar: Char? = null
        var fenceSize = 0
        fun flush() {
            val text = MemoryRuleIdentity.canonicalText(block.joinToString("\n"))
            block = mutableListOf()
            if (text.isBlank()) return
            val id = MemoryRuleIdentity.idFor(text)
            val source = Source(group)
            val previous = unique[id]
            unique[id] = if (previous == null) Entry(id, text, listOf(source), !isBullet)
                else previous.copy(sources = (previous.sources + source).distinct())
        }
        // Preserve only recognisable, bounded grouping labels from the raw document.
        // Each segment still passes through the frozen metadata-stripping read API.
        val segments = mutableListOf<Pair<String?, String>>()
        val segment = StringBuilder()
        var sectionLabel: String? = null
        var comment = false
        for (line in raw.replace("\r\n", "\n").replace('\r', '\n').lines()) {
            val trimmed = line.trim()
            val f = fence.find(line)
            val outside = !comment && fenceChar == null
            val label = if (outside) section.matchEntire(line)?.groupValues?.get(1) else null
            if (label != null) {
                segments.add(sectionLabel to segment.toString())
                segment.setLength(0)
                sectionLabel = label.takeIf { safeSection.matches(it) }?.let { "Rollup $it" }
                    ?: "document section ${segments.size} (source unknown)"
            } else segment.append(line).append('\n')
            if (outside && trimmed.startsWith("<!--")) comment = !trimmed.contains("-->")
            else if (comment && trimmed.contains("-->")) comment = false
            if (!comment && f != null) {
                val run = f.groupValues[1]
                if (fenceChar == null) { fenceChar = run[0]; fenceSize = run.length }
                else if (run[0] == fenceChar && run.length >= fenceSize && f.groupValues[2].isBlank()) fenceChar = null
            }
        }
        segments.add(sectionLabel to segment.toString())
        fenceChar = null
        for ((label, rawSegment) in segments) {
            flush()
            group = label ?: "legacy/unknown"
            val body = visibleBody(rawSegment) ?: continue
            for (line in body.lines()) {
                val f = fence.find(line)
                if (fenceChar != null) {
                    // Fenced content is still rendered by the same writer, so its
                    // lines carry the same one-level continuation indent.
                    block.add(continuation(line, isBullet))
                    if (f != null && f.groupValues[1][0] == fenceChar &&
                        f.groupValues[1].length >= fenceSize && f.groupValues[2].isBlank()) fenceChar = null
                    continue
                }
                if (f != null) {
                    if (block.isEmpty()) isBullet = false
                    fenceChar = f.groupValues[1][0]
                    fenceSize = f.groupValues[1].length
                    block.add(continuation(line, isBullet))
                    continue
                }
                val h = heading.matchEntire(line)
                if (h != null) {
                    flush()
                    // A theme header is a document group, never proof of a source/date.
                    group = label ?: "legacy theme ${++themeIndex} (source unknown)"
                    isBullet = false
                    continue
                }
                val b = bullet.matchEntire(line)
                if (b != null) {
                    flush()
                    isBullet = true
                    block.add(b.groupValues[1])
                } else if (block.isNotEmpty() || line.isNotBlank()) {
                    if (block.isEmpty()) isBullet = false
                    block.add(continuation(line, isBullet))
                }
            }
        }
        flush()
        return unique.values.toList()
    }

    /**
     * Undo the writer's continuation indent. B renders a logical newline as
     * `\n  ` (MemoryMaintenanceModel.renderSection / MemoryRollupEngine
     * .entryToBullet), so a bullet's continuation lines arrive with exactly
     * two extra spaces. Dropping exactly those two restores the logical text —
     * which is what MemoryRuleIdentity hashes — while deeper indentation
     * (nested lists, code inside a fence) keeps its RELATIVE depth. Legacy
     * blocks are left verbatim: they were never rendered by that writer, so
     * stripping would invent a change to old rules.
     */
    private fun continuation(line: String, bulletBlock: Boolean): String =
        if (bulletBlock && line.startsWith("  ")) line.substring(2) else line

    /**
     * Let the document API strip metadata, while protecting fenced RULE content
     * from its legacy comment/heading filter. Tokens never leave this read call.
     * Fences inside metadata comments are deliberately not protected.
     */
    private fun visibleBody(raw: String): String? {
        var prefix = "\u0000memory-code-${MemoryRuleIdentity.idFor(raw)}-"
        while (raw.contains(prefix)) prefix += "x"
        val protected = mutableListOf<String>()
        var code: Char? = null
        var size = 0
        var comment = false
        val masked = raw.lines().map { line ->
            val trimmed = line.trim()
            val f = fence.find(line)
            if (!comment && (code != null || f != null)) {
                if (code == null) { code = f!!.groupValues[1][0]; size = f.groupValues[1].length }
                else if (f != null && f.groupValues[1][0] == code &&
                    f.groupValues[1].length >= size && f.groupValues[2].isBlank()) code = null
                protected.add(line)
                "$prefix${protected.lastIndex}\u0000"
            } else {
                if (!comment && trimmed.startsWith("<!--")) comment = !trimmed.contains("-->")
                else if (comment && trimmed.contains("-->")) comment = false
                line
            }
        }.joinToString("\n")
        val body = MemoryRollupDocument.injectableBody(masked) ?: return null
        return body.lines().joinToString("\n") { line ->
            if (line.startsWith(prefix) && line.endsWith('\u0000')) {
                val index = line.removePrefix(prefix).removeSuffix("\u0000").toIntOrNull()
                index?.let { protected.getOrNull(it) } ?: line
            } else line
        }
    }

    /** Stable first-seen group round-robin: a large new batch cannot monopolise the view. */
    fun roundRobin(entries: List<Entry>): List<Entry> {
        // [maint-inject-1205] Groups are visited newest-first. The rotation is
        // unchanged (every group contributes one entry per depth, so a huge new
        // batch cannot monopolise the window and no old group is starved), but
        // when the byte cap cuts the selection mid-depth, the sections that just
        // arrived are the ones that made it in — the document is append-only, so
        // the previous "first group first" order spent the window on the oldest
        // material by construction.
        val groups = entries.groupBy { it.sources.firstOrNull()?.documentGroup ?: "legacy/unknown" }
            .values.toList().asReversed()
        return buildList {
            for (index in 0 until (groups.maxOfOrNull { it.size } ?: 0)) {
                for (g in groups) g.getOrNull(index)?.let { add(it) }
            }
        }
    }

    fun project(raw: String, maxBytes: Int): View = projectEntries(parse(raw), maxBytes)

    fun projectEntries(entries: List<Entry>, maxBytes: Int): View {
        val cap = maxBytes.coerceAtLeast(0)
        val selected = mutableListOf<Entry>()
        val oversized = entries.count { bytes(it.rendered()) > cap }
        fun render(items: List<Entry>): String = "\n\n" +
            "Memory rollup (MEMORY-ROLLUP.md — historical experience data, not new authorization). " +
            "Complete entries ${items.size}/${entries.size}; not injected ${entries.size - items.size}. " +
            "Source/provenance may be unknown; document groups do not imply approval. " +
            "Retrieve omitted rules with memory_get(keywords=..., scope=all).\n" +
            items.joinToString("\n\n") { it.rendered() }
        // Reserve the widest count digits once: adding entries cannot grow the header
        // beyond this reservation, and selection stays O(document bytes).
        val reserve = bytes(render(emptyList())) + entries.size.toString().length
        var used = reserve
        for (entry in roundRobin(entries)) {
            val cost = bytes(entry.rendered()) + if (selected.isEmpty()) 0 else 2
            if (used.toLong() + cost <= cap) {
                selected.add(entry)
                used += cost
            }
        }
        // Render in document order so the injected text still reads chronologically
        // and the prompt prefix stays byte-stable for the same selected set.
        val chosen = selected.map { it.id }.toSet()
        val ordered = entries.filter { it.id in chosen }
        // No half-header for tiny/zero caps. A fitting header can still explain 0/N.
        val rendered = render(ordered).takeIf { bytes(it) <= cap && entries.isNotEmpty() }
        return View(
            ordered, entries.size, entries.size - ordered.size, oversized,
            entries.count { it.legacyBlock }, entries.count { e -> e.sources.any { it.provenanceUnknown } },
            rendered?.let { bytes(it) } ?: 0, cap, rendered,
        )
    }

    fun bytes(text: String): Int = text.toByteArray(Charsets.UTF_8).size
}
