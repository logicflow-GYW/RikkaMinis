package com.rikkaminis.app.ui.chat

/** One provider collect only. Batched completes follow start order, whereas a
 * delta without an index belongs to the most recently opened copy of its id. */
internal class AttemptToolIds(
    priorIds: Collection<String>,
    private val rings: MutableMap<String, MutableList<String>>,
) {
    private val used = priorIds.toMutableSet().apply { addAll(rings.keys) }
    private val allocated = mutableSetOf<String>()
    private val next = mutableMapOf<String, Int>()
    private val open = mutableMapOf<String, ArrayDeque<String>>()

    private fun allocate(raw: String): String {
        var n = next[raw] ?: 1
        var id: String
        do {
            id = if (n == 1) raw else "$raw-$n"
            n++
        } while (!used.add(id))
        next[raw] = n
        allocated.add(id)
        return id
    }

    fun start(raw: String): String = allocate(raw).also {
        open.getOrPut(raw) { ArrayDeque() }.addLast(it)
    }

    fun input(raw: String): String = open[raw]?.lastOrNull() ?: start(raw)

    fun complete(raw: String): String = open[raw]?.removeFirstOrNull() ?: allocate(raw)

    fun rollback() = allocated.forEach { rings.remove(it) }
}
