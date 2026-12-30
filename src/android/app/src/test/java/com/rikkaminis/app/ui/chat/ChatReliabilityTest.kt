package com.rikkaminis.app.ui.chat

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatReliabilityTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun unpersistedAnswerNeverTargetsThePreviousTurn() {
        val a1 = ChatMessage("A1", "assistant", "one", sourceDbIds = listOf("db1"))
        val history = listOf(ChatMessage("U1", "user", "1"), a1, ChatMessage("U2", "user", "2"))
        assertEquals(-1, history.currentAssistantIndex())
        val rows = history + ChatMessage("A2", "assistant", "two")
        val current = rows[rows.currentAssistantIndex()]
        assertNull(current.persistedAssistantId(mapOf("A1" to listOf("db1"))))
        assertEquals("db2", current.persistedAssistantId(mapOf("A2" to listOf("tool", "db2"))))
        assertEquals("db1", a1.persistedAssistantId(emptyMap()))
    }

    @Test fun oldErrorOnlyBlocksResumeUntilTheNextPromptStarts() {
        val failed = ChatMessage("a1", "assistant", "", error = "offline")
        val next = ChatMessage("q2", "user", "next")
        val queued = listOf(failed, next.copy(isQueued = true))
        assertEquals(failed, queued.getOrNull(queued.currentAssistantIndex()))
        val started = listOf(failed, next)
        assertNull(started.getOrNull(started.currentAssistantIndex()))
    }

    @Test fun focusUsesVisibleTailAndOptionalHeader() {
        val raw = List(401) { ChatMessage("m$it", "user", "msg $it") } +
            ChatMessage("bridge", "assistant", "(Interrupted mid-task to handle your new message. Will return to the prior task after.)")
        for (number in listOf(0, 40, 201, 360)) {
            val target = "m$number"
            val cap = maxOf(200, focusTailSize(raw, "$target#2")!!)
            assertEquals(maxOf(200, 401 - number), cap)
            val window = chatMessageWindow(raw, cap, 300)
            val rows = buildAggregateChatItems(window.messages)
            val index = focusListIndex(focusRowIndex(rows, target), window.hasOlderMessages)
            val keys = (if (number == 0) emptyList() else listOf("header")) + rows.map { it.owningMessageId() }
            assertEquals(target, keys[index])
        }
        assertNull(focusTailSize(raw, "missing"))
        assertNull(focusTailSize(raw, "bridge"))
    }

    @Test fun focusResolvesMergedAssistantSource() {
        val raw = listOf(ChatMessage("a", "assistant", "AB", sourceDbIds = listOf("a", "b")))
        assertEquals(1, focusTailSize(raw, "b"))
        assertEquals(0, focusRowIndex(buildAggregateChatItems(raw), "b"))
    }

    @Test fun detailCopiesEditTheSameWriteTwiceWithoutChangingItsTwin() {
        fun write() = MemoryToolRecord("write", true, "A", "ok", "A", toolName = "memory_write")
        val twin = write()
        val first = write()
        val afterB = listOf(twin, first).replaceBody(first, "B")
        val detail = first.withBody("B")
        assertNotSame(afterB.last(), detail)
        val afterC = afterB.replaceBody(detail, " C\nmore ")
        assertSame(twin, afterC.first())
        assertEquals("C", afterC.last().preview)
        assertEquals("C\nmore", afterC.last().writtenContent)
        assertEquals(detail.withBody(" C\nmore "), afterC.last())
    }

    @Test fun documentNotPublishedWithoutDurableCopy() {
        val first = File(temp.root, "first")
        val second = File(temp.root, "second")
        val open = { "hello".byteInputStream() }
        assertEquals("hello", stageDocument(first, open) { it.reader().readText() })
        assertNull(stageDocument<String>(second, open) { null })
        assertFalse(second.exists())
        assertNull(stageDocument(first, open) { "other" })
        assertEquals("hello", first.readText())
        assertNull(stageDocument(second, { null }) { "unreachable" })
        assertFalse(second.exists())
        try {
            stageDocument<String>(second, open) { throw IOException("full") }
            fail("expected failure")
        } catch (_: IOException) {
            assertFalse(second.exists())
        }
    }
}
