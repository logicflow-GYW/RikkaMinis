package com.rikkaminis.app.ui.chat

import com.rikkaminis.app.sandbox.offload.ChatStreamErrorPolicyKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Real ChatStreamErrorPolicy: the local "not accepted" failure must not be
 * laundered into a retry/fallback by the pre-existing 0-chunk heuristic, while
 * every other transport classification stays byte-identical.
 */
class ChatStreamErrorPolicyAcceptTest {

    @Test
    fun `local non-acceptance is terminal for the engine`() {
        val f = ChatStreamErrorPolicy.decideStreamFailure(hasChunks = false, kind = null, localNotAccepted = true)
        assertFalse("must not auto-retry a new run", f.isTransient)
        assertFalse("must not fall back to another model", f.fallbackNow)
        assertEquals("local service did not accept", f.basis)
    }

    @Test
    fun `local non-acceptance overrides a stray stamped kind`() {
        val f = ChatStreamErrorPolicy.decideStreamFailure(false, ChatStreamErrorPolicyKind.KIND_NETWORK, true)
        assertFalse(f.isTransient)
        assertFalse(f.fallbackNow)
    }

    @Test
    fun `legacy zero-chunk behaviour is unchanged`() {
        val f = ChatStreamErrorPolicy.decideStreamFailure(hasChunks = false, kind = null)
        assertTrue("unstamped 0-chunk still auto-retries", f.isTransient)
        assertFalse(f.fallbackNow)
    }

    @Test
    fun `stamped network and provider kinds are unchanged`() {
        assertTrue(ChatStreamErrorPolicy.decideStreamFailure(false, ChatStreamErrorPolicyKind.KIND_NETWORK).isTransient)
        val p = ChatStreamErrorPolicy.decideStreamFailure(false, ChatStreamErrorPolicyKind.KIND_PROVIDER)
        assertFalse(p.isTransient)
        assertTrue(p.fallbackNow)
    }

    @Test
    fun `mid-stream failure still does not resend`() {
        val f = ChatStreamErrorPolicy.decideStreamFailure(hasChunks = true, kind = null)
        assertFalse(f.isTransient)
        assertFalse(f.fallbackNow)
    }
}
