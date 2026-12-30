package com.rikkaminis.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRunOutcomeTest {

    @Test
    fun `success failure and cancellation remain distinct`() {
        assertEquals(SessionRunOutcome.SUCCESS, SessionRunOutcome.fromFlags(false, false))
        assertEquals(SessionRunOutcome.ERROR, SessionRunOutcome.fromFlags(true, false))
        assertEquals(SessionRunOutcome.CANCELLED, SessionRunOutcome.fromFlags(false, true))
        assertEquals(SessionRunOutcome.CANCELLED, SessionRunOutcome.fromFlags(true, true))
    }

    @Test
    fun `context pause has its own outcome and explicit stop still wins`() {
        assertEquals(SessionRunOutcome.CONTEXT_PAUSED, SessionRunOutcome.fromFlags(false, false, true))
        assertEquals(SessionRunOutcome.CONTEXT_PAUSED, SessionRunOutcome.fromFlags(true, false, true))
        assertEquals(SessionRunOutcome.CANCELLED, SessionRunOutcome.fromFlags(true, true, true))
    }

    @Test
    fun `a manual stop overrides a pending failure`() {
        val errors = StreamErrorFlags()
        val cancellations = StreamCancellationFlags()
        errors.mark("scheduled")
        cancellations.mark("scheduled")

        assertEquals(SessionRunOutcome.CANCELLED, consumeOutcome(errors, cancellations, "scheduled"))
        assertFalse("settlement consumes the error as well", errors.consume("scheduled"))
        assertFalse("settlement consumes the cancellation as well", cancellations.consume("scheduled"))
    }

    @Test
    fun `clearing a recovered error does not retract a manual stop`() {
        val errors = StreamErrorFlags()
        val cancellations = StreamCancellationFlags()
        errors.mark("scheduled")
        cancellations.mark("scheduled")
        errors.clear("scheduled")

        assertEquals(SessionRunOutcome.CANCELLED, consumeOutcome(errors, cancellations, "scheduled"))
    }

    @Test
    fun `cancellation is idempotent and consumed once`() {
        val flags = StreamCancellationFlags()
        assertFalse(flags.consume("scheduled"))
        assertTrue(flags.mark("scheduled"))
        assertFalse(flags.mark("scheduled"))
        assertTrue(flags.consume("scheduled"))
        assertFalse(flags.consume("scheduled"))
    }

    @Test
    fun `cancelled session cannot change another sessions outcome`() {
        val errors = StreamErrorFlags()
        val cancellations = StreamCancellationFlags()
        cancellations.mark("cancelled")
        errors.mark("failed")

        assertEquals(SessionRunOutcome.SUCCESS, consumeOutcome(errors, cancellations, "clean"))
        assertEquals(SessionRunOutcome.ERROR, consumeOutcome(errors, cancellations, "failed"))
        assertEquals(SessionRunOutcome.CANCELLED, consumeOutcome(errors, cancellations, "cancelled"))
    }

    @Test
    fun `new run clears an abandoned cancellation before reporting its own outcome`() {
        val errors = StreamErrorFlags()
        val cancellations = StreamCancellationFlags()
        errors.mark("scheduled")
        cancellations.mark("scheduled")
        // setActive starts a fresh run, even when the previous finally was skipped.
        errors.clear("scheduled")
        assertTrue(cancellations.clear("scheduled"))
        assertFalse(cancellations.clear("scheduled"))

        assertEquals(SessionRunOutcome.SUCCESS, consumeOutcome(errors, cancellations, "scheduled"))
        errors.mark("scheduled")
        assertEquals(SessionRunOutcome.ERROR, consumeOutcome(errors, cancellations, "scheduled"))
        cancellations.mark("scheduled")
        assertEquals(SessionRunOutcome.CANCELLED, consumeOutcome(errors, cancellations, "scheduled"))
    }

    private fun consumeOutcome(
        errors: StreamErrorFlags,
        cancellations: StreamCancellationFlags,
        sessionId: String,
    ): SessionRunOutcome = SessionRunOutcome.fromFlags(errors.consume(sessionId), cancellations.consume(sessionId))
}
