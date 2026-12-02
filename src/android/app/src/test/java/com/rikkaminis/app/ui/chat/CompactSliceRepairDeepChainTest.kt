package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.data.model.AgentContentPart
import com.rikkaminis.app.data.model.LLMMessage
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Finite synthetic histories: no device transcript, provider or Android layout needed. */
class CompactSliceRepairDeepChainTest {
    private fun user(text: String) = LLMMessage(LLMMessage.Role.USER, text)
    private fun assistant(text: String) = LLMMessage(LLMMessage.Role.ASSISTANT, text)
    private fun use(id: String) = AgentContentPart.ToolUse(id, "read_file", JSONObject("{}"))
    private fun result(id: String) = AgentContentPart.ToolResult(id, "read_file", "output-$id")
    private fun uses(vararg ids: String) = LLMMessage(
        LLMMessage.Role.ASSISTANT, "", contentParts = ids.map(::use),
    )
    private fun results(vararg ids: String) = LLMMessage(
        LLMMessage.Role.USER, "", contentParts = ids.map(::result),
    )
    private fun chain(depth: Int): MutableList<LLMMessage> = mutableListOf(results("outside")).apply {
        repeat(depth) { add(uses("t$it")); add(results("t$it")) }
        add(assistant("unanchored answer"))
        add(user("surviving instruction"))
    }

    /** Independent postcondition: roles AND local pairing/order, not the production fingerprint. */
    private fun assertLegal(messages: List<LLMMessage>) {
        if (messages.isEmpty()) return
        assertEquals("first role", LLMMessage.Role.USER, messages.first().role)
        messages.forEachIndexed { i, m ->
            if (i > 0) assertNotEquals("alternation at $i", messages[i - 1].role, m.role)
            val calls = m.contentParts.filterIsInstance<AgentContentPart.ToolUse>()
            val replies = m.contentParts.filterIsInstance<AgentContentPart.ToolResult>()
            if (calls.isNotEmpty()) {
                assertEquals(LLMMessage.Role.ASSISTANT, m.role)
                val next = messages.getOrNull(i + 1)
                assertNotNull("missing result neighbour", next)
                assertEquals(LLMMessage.Role.USER, next!!.role)
                assertEquals(calls.map { it.id }.toSet(), next.contentParts
                    .filterIsInstance<AgentContentPart.ToolResult>().map { it.id }.toSet())
            }
            if (replies.isNotEmpty()) {
                assertEquals(LLMMessage.Role.USER, m.role)
                val previous = messages.getOrNull(i - 1)
                assertNotNull("orphan result at $i", previous)
                assertEquals(LLMMessage.Role.ASSISTANT, previous!!.role)
                assertEquals(previous.contentParts.filterIsInstance<AgentContentPart.ToolUse>()
                    .map { it.id }.toSet(), replies.map { it.id }.toSet())
                assertEquals("results must precede all other parts", replies,
                    m.contentParts.take(replies.size))
            }
        }
    }

    private fun assertChain(depth: Int) {
        val slice = chain(depth)
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals(listOf(user("surviving instruction")), slice)
        val once = slice.toList()
        repairSliceShape(slice)
        assertEquals("one call must already reach a real fixpoint", once, slice)
    }

    @Test fun fiveLevelChain() = assertChain(5)
    @Test fun tenLevelChain() = assertChain(10)
    @Test fun hundredLevelChain() = assertChain(100)
    @Test fun everyDepthThroughOneHundred() { for (n in 0..100) assertChain(n) }

    @Test fun emptyHistory() {
        val slice = mutableListOf<LLMMessage>()
        repairSliceShape(slice)
        assertTrue(slice.isEmpty())
    }

    @Test fun legalTextAndToolHistoryIsObjectIdentical() {
        val image = LLMMessage.ImagePart(byteArrayOf(1, 2), "image/png", "/img.png")
        val audio = LLMMessage.AudioPart("wav", "AAA")
        val call = uses("a", "b").copy(content = "working", dbMessageId = "assistant-db",
            reasoningContent = "reasoning", imageParts = listOf(image), audioParts = listOf(audio))
        val reply = results("a", "b").copy(dbMessageId = "reply-db")
        val slice = mutableListOf(user("question"), call, reply, assistant("answer"))
        val original = slice.toList()
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals(original, slice)
        original.indices.forEach { assertSame("legal entry $it must not be replaced", original[it], slice[it]) }
    }

    @Test fun orphanCleanupPreservesMixedUserAndLaterAssistant() {
        val image = AgentContentPart.ImageData(byteArrayOf(9), "image/png", "/part.png")
        val slice = mutableListOf(
            user("head").copy(contentParts = listOf(result("cut"), AgentContentPart.Text("head"), image),
                dbMessageId = "head-db"),
            uses("kept").copy(content = "assistant text", reasoningContent = "keep reasoning",
                dbMessageId = "use-db"),
            results("kept"), assistant("final answer").copy(dbMessageId = "answer-db"),
        )
        val expected = slice.toList()
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals(expected[0].copy(contentParts = expected[0].contentParts.drop(1)), slice[0])
        expected.drop(1).forEachIndexed { i, m -> assertSame(m, slice[i + 1]) }
    }

    @Test fun adjacentRolesMergeWithoutLosingCarriers() {
        val img = LLMMessage.ImagePart(byteArrayOf(3), "image/png", "/user.png")
        val aud = LLMMessage.AudioPart("mp3", "BBB")
        val a1 = assistant("first").copy(reasoningContent = "reason", dbMessageId = "a-db")
        val slice = mutableListOf(user("one"), user("two").copy(imageParts = listOf(img),
            audioParts = listOf(aud)), a1, assistant("second"))
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals("one\ntwo", slice[0].content)
        assertEquals(listOf(img), slice[0].imageParts)
        assertEquals(listOf(aud), slice[0].audioParts)
        assertEquals("first\nsecond", slice[1].content)
        assertEquals("reason", slice[1].reasoningContent)
        assertEquals("a-db", slice[1].dbMessageId)
    }

    @Test fun placeholderPreservesUserTextAndIsIdempotent() {
        val slice = mutableListOf(user("question"), uses("a", "b"), user("new instruction"))
        repairSliceShape(slice)
        assertLegal(slice)
        val replies = slice[2].contentParts.filterIsInstance<AgentContentPart.ToolResult>()
        assertEquals(listOf("a", "b"), replies.map { it.id })
        assertTrue(replies.all { it.isError && it.content == SANITIZE_PLACEHOLDER_RESULT_CONTENT })
        assertEquals("new instruction", slice[2].contentParts.filterIsInstance<AgentContentPart.Text>().single().text)
        val once = slice.toList()
        repairSliceShape(slice)
        assertEquals(once, slice)
    }

    @Test fun globallyMatchingButNonAdjacentResultIsRemoved() {
        val slice = mutableListOf(user("q"), uses("a"), results("a"), assistant("answer"),
            results("a").copy(contentParts = listOf(result("a"), AgentContentPart.Text("keep late text"))))
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals(listOf(AgentContentPart.Text("keep late text")), slice.last().contentParts)
    }

    @Test fun aFutureToolUseCannotValidateAnEarlierOrphanResult() {
        val slice = mutableListOf(user("q"), results("later"), assistant("between"), uses("later"),
            results("later"), assistant("tail"))
        repairSliceShape(slice)
        val userToolBlocks = slice.flatMap { it.contentParts }.filterIsInstance<AgentContentPart.ToolResult>()
        assertEquals(listOf("later"), userToolBlocks.map { it.id })
        assertEquals("output-later", userToolBlocks.single().content)
        assertEquals(1, slice.flatMap { it.contentParts }.filterIsInstance<AgentContentPart.ToolUse>().size)
        assertLegal(slice)
    }

    @Test fun resultPartsAreMovedBeforeUserTextWithoutReencoding() {
        val reply = result("a")
        val text = AgentContentPart.Text("user instruction")
        val slice = mutableListOf(user("q"), uses("a"), user("").copy(contentParts = listOf(text, reply)))
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals(listOf(reply, text), slice[2].contentParts)
        assertSame(reply, slice[2].contentParts[0])
        assertSame(text, slice[2].contentParts[1])
    }

    @Test fun aResultSeparatedByAUserRowFromItsOwnerIsKept() {
        // Real shape: assistant(tool_use) then a user instruction, then the
        // result lands. The result is owned by that assistant, so it must be
        // re-ordered to the head of its row, not deleted.
        val reply = result("a")
        val slice = mutableListOf(user("q"), uses("a"), user("keep this instruction"),
            user("").copy(contentParts = listOf(AgentContentPart.Text("late"), reply)))
        sanitizeAgentHistoryMessages(slice)
        assertTrue("a real result must not be deleted", slice.flatMap { it.contentParts }
            .filterIsInstance<AgentContentPart.ToolResult>().any { it.id == "a" })
    }

    @Test fun anUnrelatedEarlierAssistantDoesNotOwnTheResult() {
        val slice = mutableListOf(user("q"), uses("a"), results("a"), assistant("next"),
            user("").copy(contentParts = listOf(result("a"))))
        sanitizeAgentHistoryMessages(slice)
        val results = slice.flatMap { it.contentParts }.filterIsInstance<AgentContentPart.ToolResult>()
        assertEquals("only the owner's own round may keep the id", 1, results.size)
        assertEquals("output-a", results.single().content)
    }

    @Test fun aRealResultSeparatedByAUserRowNeverCoexistsWithAPlaceholder() {
        // [U question, A(use=a), U plain text, U(real a)]: injection puts a
        // placeholder into the plain-text row, the real result sits in the next
        // row, and normalize then merges both rows. The end state must carry
        // exactly ONE result for id a - the REAL one - with the user text kept.
        val real = result("a")
        val slice = mutableListOf(
            user("question"),
            uses("a"),
            user("plain text"),
            user("").copy(contentParts = listOf(real)),
        )
        repairSliceShape(slice)
        assertLegal(slice)
        val all = slice.flatMap { it.contentParts }
        val results = all.filterIsInstance<AgentContentPart.ToolResult>()
        assertEquals("exactly one tool_result may survive", 1, results.size)
        assertSame("the surviving result must be the original real object", real, results.single())
        assertEquals("output-a", results.single().content)
        assertFalse("no placeholder may ride along",
            all.any { it is AgentContentPart.ToolResult && it.content == SANITIZE_PLACEHOLDER_RESULT_CONTENT })
        // Text may live in top-level `content` (parts empty) or in a Text part;
        // both are serialized, so check the union rather than parts alone.
        val text = slice.joinToString("|") { m ->
            m.content + "|" + m.contentParts.filterIsInstance<AgentContentPart.Text>().joinToString("|") { it.text }
        }
        assertTrue("the user text must survive: " + text, text.contains("plain text"))
        assertTrue("the question must survive: " + text, text.contains("question"))
        assertEquals(LLMMessage.Role.USER, slice.last().role)
        val once = slice.toList()
        repairSliceShape(slice)
        assertEquals("a second call must change nothing", once, slice)
    }

    @Test fun attachmentOnlyUserIsNotAnEmptyOrphan() {
        val img = LLMMessage.ImagePart(byteArrayOf(4), "image/jpeg", "/photo.jpg")
        val aud = LLMMessage.AudioPart("wav", "CCC")
        val head = user("").copy(imageParts = listOf(img), audioParts = listOf(aud), dbMessageId = "media-db")
        val answer = assistant("picture answer").copy(reasoningContent = "visual reasoning", dbMessageId = "answer-db")
        val slice = mutableListOf(head, answer)
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals(listOf(head, answer), slice)
        assertSame(head, slice[0])
        assertSame(answer, slice[1])
    }

    @Test fun orphanResultBesideMediaKeepsTheMediaRow() {
        val img = LLMMessage.ImagePart(byteArrayOf(5), "image/png", "/keep.png")
        val slice = mutableListOf(
            user("q"),
            user("").copy(contentParts = listOf(result("gone")), imageParts = listOf(img)),
            assistant("answer"),
        )
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals(2, slice.size)
        assertEquals("q", slice[0].content)
        assertEquals("an orphan result must not take the user's image with it", listOf(img), slice[0].imageParts)
    }

    @Test fun hundredLevelChainRetainsTheLegalTail() {
        val slice = chain(100)
        val tail = listOf(uses("last"), results("last"), assistant("tail answer").copy(
            reasoningContent = "tail reasoning", dbMessageId = "tail-db"))
        slice.addAll(tail)
        repairSliceShape(slice)
        assertLegal(slice)
        assertEquals(listOf(user("surviving instruction")) + tail, slice)
        tail.forEachIndexed { i, m -> assertSame(m, slice[i + 1]) }
    }
}
