package com.rikkaminis.app.ui.chat

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class ChildEngineIdentityTest {
    @Test fun bindingIsSynchronousAndOnlyTheFirstEngineCanBind() {
        val seen = mutableListOf<String>()
        val dispatch = BackgroundDispatch("id", onEnterRun = { actual ->
            assertNull(runId)
            assertEquals("user", userMessageId)
            seen += actual
        }) {}
        dispatch.persistedUser("user")
        dispatch.enterRun("actual")
        dispatch.enterRun("queue-drain")
        assertEquals(listOf("actual"), seen)
        assertEquals("actual", dispatch.runId)
    }

    @Test fun failedDurableBindingSettlesUnknownBeforeOuterFailureCanClearTheGate() {
        val seen = mutableListOf<String>()
        val dispatch = BackgroundDispatch("id", onEnterRun = { throw IllegalStateException("save failed") }) {
            seen += it
        }
        dispatch.persistedUser("user")
        assertTrue(runCatching { dispatch.enterRun("actual") }.exceptionOrNull() is IllegalStateException)
        dispatch.finish("Error")
        assertEquals(listOf("Unknown"), seen)
        assertNull(dispatch.runId)
    }

    @Test fun bothProductionDispatchesBindBeforeEngineOperationsAndRejectUnmatchedChildFallback() {
        val source = File("src/main/java/com/rikkaminis/app")
        val engine = File(source, "ui/chat/AgentLoopEngine.kt").readText()
        assertTrue(engine.indexOf("dispatch?.enterRun(runId)") in 0 until engine.indexOf("val observeBudget"))
        val cli = File(source, "debug/ChatMutationMethods.kt").readText()
        val vm = File(source, "ui/chat/ChatViewModel.kt").readText()
        for (text in listOf(cli, vm.substringAfter("    fun resume() {"))) {
            assertTrue(text.contains("onEnterRun = { actualRun ->"))
            assertTrue(text.contains("DispatchTasks.bindEnteredRun(context, id,"))
        }
        val resume = vm.substringAfter("    fun resume() {")
        val monitor = resume.indexOf("synchronized(_isStreaming)")
        val guard = resume.indexOf("receipt == null && DispatchTasks.hasUnresolvedChild")
        val claim = resume.indexOf("claimStreamingSlot(_isStreaming)")
        assertTrue(monitor in 0 until guard)
        assertTrue(guard in 0 until claim)
    }
}
