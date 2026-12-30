package com.rikkaminis.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import com.rikkaminis.app.scheduled.ScheduledRunMarker
import com.rikkaminis.app.scheduled.ScheduledRunRef
import com.rikkaminis.app.scheduled.ScheduledTask
import com.rikkaminis.app.scheduled.ScheduledTaskTransitions
import com.rikkaminis.app.scheduled.ScheduledTasksFile
import java.io.File
import java.util.concurrent.CountDownLatch

/**
 * [fix/da1015-sched-errorprop] Pins the run-scoped error flag that feeds
 * `SessionActivityTracker`'s completion listener — which is what
 * `ScheduledTaskRunner.onSessionSettled` combines with cancellation to report
 * RESULT_ERROR / RESULT_OK / RESULT_CANCELLED.
 *
 * Two halves, because the defect had two halves:
 *
 * 1. **Behaviour** — [StreamErrorFlags] is plain Kotlin, so mark → clear →
 *    consume is exercised directly. These arms are the run-scoping contract:
 *    a flag is reported exactly once, only for the run that set it.
 * 2. **Wiring** — the production call sites live in Android singletons and
 *    ViewModels the JVM runtime cannot instantiate (Context / viewModelScope /
 *    R.string), so they are asserted on the sources themselves, the same probe
 *    shape as [AppInitSkipGuardWiringTest]. Every wiring assertion has a
 *    negative control that mutates a copy of the real source and proves the
 *    assertion rejects it — a vanished call must not read as a green test.
 *
 * The bug this file exists for: `AgentLoopEngine` surfaces terminal failures
 * through `host.setInlineError` and then returns NORMALLY (it does not throw),
 * so the `catch (e: Exception)` blocks that used to be the flag's only writers
 * never ran. A failed run was reported as a clean completion → the scheduled
 * task's `lastRunDate` got pinned and `failStreak` reset → the fuse could
 * never trip.
 */
class SessionActivityStreamErrorTest {

    // ── 1. behaviour: the run-scoped flag store ──────────────────────────────

    /** 臂 1: a flagged run settles as an error (`isError = true`). */
    @Test
    fun `marked run settles as error exactly once`() {
        val flags = StreamErrorFlags()
        assertEquals("the first mark must set the flag", true, flags.mark("s1"))
        assertEquals(
            "setInactive broadcasts isError=true for a flagged run",
            true,
            flags.consume("s1"),
        )
        assertEquals(
            "the flag is consumed, so a second settle cannot re-report the same failure",
            false,
            flags.consume("s1"),
        )
    }

    /** 臂 2 (关键回归臂): mark → clear → settle must broadcast `isError = false`. */
    @Test
    fun `cleared run settles as success`() {
        val flags = StreamErrorFlags()
        flags.mark("s1")
        assertEquals("the clear must actually retract a set flag", true, flags.clear("s1"))
        assertEquals(
            "a run that recovered must NOT be reported as failed",
            false,
            flags.consume("s1"),
        )
    }

    /** 臂 3: the pre-existing default — never marked → `isError = false`. */
    @Test
    fun `never marked run settles as success`() {
        val flags = StreamErrorFlags()
        assertEquals(false, flags.consume("s1"))
    }

    /** 臂 4: repeated mark / clear is idempotent and never double-counts. */
    @Test
    fun `repeated mark and clear are idempotent`() {
        val flags = StreamErrorFlags()
        assertEquals(true, flags.mark("s1"))
        assertEquals("marking twice is not a second failure", false, flags.mark("s1"))
        assertEquals(false, flags.mark("s1"))
        assertEquals(true, flags.clear("s1"))
        assertEquals("clearing twice removes nothing more", false, flags.clear("s1"))
        assertEquals(false, flags.consume("s1"))
        // And the pair can be replayed for the next run of the same session.
        assertEquals(true, flags.mark("s1"))
        assertEquals(true, flags.consume("s1"))
    }

    /** Flags are per session: one failing session must not fail another. */
    @Test
    fun `flags are per session`() {
        val flags = StreamErrorFlags()
        flags.mark("failed")
        flags.mark("ok")
        flags.clear("ok")
        assertEquals(true, flags.consume("failed"))
        assertEquals(false, flags.consume("ok"))
    }

    /**
     * Run-scoping: a flag left over from a run whose `setInactive` never ran
     * (the claim-token guard skips the teardown) must not be reported as the
     * NEXT run's outcome — the exact false-"failed" that would let a healthy
     * scheduled task burn its fail budget.
     */
    @Test
    fun `stale flag from an abandoned run cannot report the next run`() {
        val flags = StreamErrorFlags()
        // Run 1 fails, but its teardown is skipped → the flag stays behind.
        flags.mark("s1")
        // Run 2 starts (setActive) and succeeds.
        flags.clear("s1")
        assertEquals(
            "the successful run must settle as success",
            false,
            flags.consume("s1"),
        )
    }

    /**
     * Thread-safety: marks arrive from the agent-loop coroutine (IO) while the
     * teardown consumes from whichever thread the `finally` lands on. Each
     * thread owns its own session, so every mark/consume pair is a
     * deterministic invariant (no ordering assumption between threads).
     */
    @Test
    fun `concurrent mark and consume never lose or duplicate a flag`() {
        val flags = StreamErrorFlags()
        val threads = 8
        val rounds = 500
        val start = CountDownLatch(1)
        val failures = java.util.Collections.synchronizedList(mutableListOf<String>())
        val workers = (0 until threads).map { t ->
            Thread {
                start.await()
                val sid = "s$t"
                repeat(rounds) {
                    if (!flags.mark(sid)) failures += "mark($sid) did not set the flag"
                    if (!flags.consume(sid)) failures += "consume($sid) lost the flag"
                }
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        workers.forEach { it.join(30_000) }
        assertEquals("no thread may observe a lost or duplicated flag: $failures", 0, failures.size)
    }

    // ── 2. wiring: the production call sites ─────────────────────────────────

    @Test
    fun `terminal failure funnel flags the session before the run unwinds`() {
        val body = bodyOf(inlineErrorSource(), "internal fun ChatViewModel.setInlineError(", INLINE_ERROR_FILE)
        assertWiring(setInlineErrorFlags(body), audience = "setInlineError")
    }

    @Test
    fun `recovery retracts the flag, unconditionally and before any early return`() {
        val body = bodyOf(promptToolsSource(), "internal fun ChatViewModel.clearInlineError()", PROMPT_TOOLS_FILE)
        assertWiring(clearInlineErrorRetracts(body), audience = "clearInlineError")
    }

    @Test
    fun `a new run drops the previous run's flag`() {
        val body = bodyOf(trackerSource(), "fun setActive(sessionId: String, onStop: (() -> Unit)? = null)", TRACKER_FILE)
        assertWiring(setActiveDropsStale(body), audience = "setActive")
    }

    @Test
    fun `setInactive consumes the flag as the completion verdict`() {
        val body = bodyOf(trackerSource(), "fun setInactive(sessionId: String, canResumeAtEnd: Boolean)", TRACKER_FILE)
        assertWiring(setInactiveConsumes(body), audience = "setInactive")
    }

    @Test
    fun `stop records cancellation before cancelling the stream job`() {
        val body = bodyOf(chatViewModelSource(), "fun cancelStream()", CHAT_VM_FILE)
        val mark = "SessionActivityTracker.markStreamCancelled(activeSessionId)"
        assertTrue("stop must record the cancellation", contains(body, mark))
        assertTrue("stop must cancel the stream job", contains(body, "streamJob?.cancel()"))
        assertTrue(
            "the job's finally may settle immediately, so its cancellation flag must already exist",
            indexOf(body, mark) < indexOf(body, "streamJob?.cancel()"),
        )
    }

    @Test
    fun `stop before tracker activation still reaches the scheduled dispatch`() {
        val body = bodyOf(trackerSource(), "fun markStreamCancelled(sessionId: String)", TRACKER_FILE)
        val inactive = bodyOf(body, "if (!wasActive)", TRACKER_FILE)
        assertTrue(
            "a run waiting for a concurrency slot must settle as cancelled rather than be reaped as failed",
            contains(inactive, "completionListener?.invoke(sessionId, SessionRunOutcome.CANCELLED)"),
        )
        assertTrue("active runs must retain their stop intent for the winning teardown",
            contains(body, "pendingCancellationFlag.mark(sessionId)"))
        val runner = bodyOf(appSource(RUNNER_REL),
            "fun onSessionSettled(context: Context, sessionId: String, outcome: SessionRunOutcome)", RUNNER_REL)
        assertTrue("duplicate cancellation and finally callbacks must claim a dispatch only once",
            contains(runner, "val dispatch = dispatched.remove(sessionId) ?: return"))
    }

    @Test
    fun `both flag mutators exist and write the run-scoped store`() {
        val source = trackerSource()
        assertWiring(markMutatorWritesStore(source), audience = "markStreamError")
        assertWiring(clearMutatorWritesStore(source), audience = "clearStreamError")
    }

    /**
     * Every run boundary flags the tracker — the audit found the drain and
     * resume boundaries missing it. The counts are literals so a NEW boundary
     * that forgets to flag (or a deleted one) fails here rather than silently
     * reporting a clean completion.
     */
    @Test
    fun `every run boundary flags the tracker`() {
        val boundary = "SessionActivityTracker.markStreamError(activeSessionId)"
        val expected = mapOf(
            "ui/chat/ChatViewModel.kt" to 2,        // send + resume
            "ui/chat/ChatRetryOps.kt" to 1,         // retryLast
            "ui/chat/ChatQueueInterruption.kt" to 1, // queued drain
            "ui/chat/ChatTurnPersistence.kt" to 1,  // persistence-path call sites
        )
        for ((rel, count) in expected) {
            val text = appSource(rel)
            assertEquals(
                "$rel must flag the tracker in $count run-boundary catch block(s)",
                count,
                occurrences(text, boundary),
            )
        }
    }

    /**
     * Cancellation is not a failure: every mark must sit inside a
     * `catch (e: Exception)` handler, never in the adjacent
     * `catch (e: CancellationException)` one. A user-stopped run reports the
     * separate CANCELLED outcome instead of consuming the failure budget.
     */
    @Test
    fun `marks live in Exception handlers, never in cancellation handlers`() {
        val files = listOf(
            "ui/chat/ChatViewModel.kt",
            "ui/chat/ChatRetryOps.kt",
            "ui/chat/ChatQueueInterruption.kt",
            "ui/chat/ChatTurnPersistence.kt",
        )
        for (rel in files) {
            val body = normalize(appSource(rel))
            assertWiring(notInCancellationHandler(body, rel), audience = "cancel-is-not-error ($rel)")
        }
    }

    /**
     * The engine must keep funnelling its terminal failures through
     * `setInlineError` — a failure branch that surfaces an error some other
     * way would bypass the tracker again. One funnel, two shapes: immediate
     * sites call `host.setInlineError` inline, and [deep-audit-1015 BUG-01b]
     * deferred sites park the banner in `loopState.pendingInlineError` for
     * the turn tail to drain through `TerminalErrorPlacement` into the SAME
     * funnel — an inline call before the turn's row exists would stamp the
     * banner onto the previous turn's row. Each real site is named by its
     * call and owning control-flow block below: adding another site must not
     * compensate for losing one. Production and mutation assertions share
     * that exact manifest. Context capacity now has a separate persisted pause
     * outcome; it must never enter this terminal-error funnel.
     */
    @Test
    fun `the engine keeps a single error funnel and no bypass channel`() {
        assertWiring(engineFunnelIntact(engineSource()), audience = "AgentLoopEngine funnel")
    }

    /**
     * The consequence chain this fix exists for, end to end on the pure
     * surfaces: flag → the run's verdict → the outcome `ScheduledTaskRunner`
     * records → the policy's streak / daily gate. Before the fix the failing
     * path produced RESULT_OK here, which pinned `lastRunDate` and reset
     * `failStreak` — the fuse could not trip no matter how often a run failed.
     */
    @Test
    fun `the verdict still drives the scheduled-task outcome and its streak`() {
        val runner = bodyOf(
            appSource(RUNNER_REL),
            "fun onSessionSettled(context: Context, sessionId: String, outcome: SessionRunOutcome)",
            RUNNER_REL,
        )
        assertWiring(runnerMapsVerdict(runner), audience = "ScheduledTaskRunner.onSessionSettled")

        // [A03] A settle is credited only for the run the document names, so
        // the fixture is the fire pass's own state: task + ITS marker.
        val file = ScheduledTasksFile(
            globalEnabled = true,
            tasks = listOf(
                ScheduledTask(
                    id = "t-1",
                    title = "briefing",
                    prompt = "summarize",
                    windowStart = "07:00",
                    windowEnd = "23:00",
                    lastRunDate = null,
                    failStreak = 0,
                ),
            ),
            running = ScheduledRunMarker(taskId = "t-1", sessionId = "s1", startedAt = 1_000L),
        )

        // A flagged run settles as failed (RESULT_ERROR = "error").
        val flags = StreamErrorFlags()
        flags.mark("s1")
        val outcome = if (flags.consume("s1")) ScheduledTask.RESULT_ERROR else ScheduledTask.RESULT_OK
        assertEquals("error", outcome)
        val failed = ScheduledTaskTransitions.completeRun(file, ScheduledRunRef("t-1", "s1"), outcome, "2026-10-15")
        assertEquals("a failed run counts one failure", 1, failed.task!!.failStreak)
        assertNull(
            "a failed run must NOT advance the daily gate — that is what keeps the day's retry open",
            failed.task.lastRunDate,
        )
        assertFalse("one failure is below the fuse threshold", failed.fuseTripped)

        // An unflagged run settles as success: gate advanced, streak cleared.
        val clean = StreamErrorFlags()
        val cleanOutcome =
            if (clean.consume("s1")) ScheduledTask.RESULT_ERROR else ScheduledTask.RESULT_OK
        assertEquals("ok", cleanOutcome)
        val ok = ScheduledTaskTransitions.completeRun(file, ScheduledRunRef("t-1", "s1"), cleanOutcome, "2026-10-15")
        assertEquals(0, ok.task!!.failStreak)
        assertEquals("2026-10-15", ok.task.lastRunDate)
    }

    // ── 3. negative controls (mutate a real-source copy, expect a red) ───────

    @Test
    fun `mutating the flag wiring out turns the wiring assertions red`() {
        // Each entry is the SAME assertion the production-source tests above
        // run, bound to a mutated input — so a mutation that removes the call
        // makes this list throw instead of quietly passing.
        val assertions: List<Pair<String, (String) -> Unit>> = listOf(
            "setInlineError mark" to { src: String ->
                assertWiring(
                    setInlineErrorFlags(bodyOf(src, SET_INLINE_ERROR_SIG, INLINE_ERROR_FILE)),
                    audience = "setInlineError (mutated)",
                )
            },
            "clearInlineError clear" to { src: String ->
                assertWiring(
                    clearInlineErrorRetracts(bodyOf(src, CLEAR_INLINE_ERROR_SIG, PROMPT_TOOLS_FILE)),
                    audience = "clearInlineError (mutated)",
                )
            },
            "setActive stale drop" to { src: String ->
                assertWiring(
                    setActiveDropsStale(bodyOf(src, SET_ACTIVE_SIG, TRACKER_FILE)),
                    audience = "setActive (mutated)",
                )
            },
            "setActive cancellation drop" to { src: String ->
                assertWiring(
                    setActiveDropsStale(bodyOf(src, SET_ACTIVE_SIG, TRACKER_FILE)),
                    audience = "setActive cancellation (mutated)",
                )
            },
            "setActive pause drop" to { src: String ->
                assertWiring(setActiveDropsStale(bodyOf(src, SET_ACTIVE_SIG, TRACKER_FILE)),
                    audience = "setActive pause (mutated)")
            },
            "setInactive consume" to { src: String ->
                assertWiring(
                    setInactiveConsumes(bodyOf(src, SET_INACTIVE_SIG, TRACKER_FILE)),
                    audience = "setInactive (mutated)",
                )
            },
            "setInactive cancellation consume" to { src: String ->
                assertWiring(
                    setInactiveConsumes(bodyOf(src, SET_INACTIVE_SIG, TRACKER_FILE)),
                    audience = "setInactive cancellation (mutated)",
                )
            },
            "setInactive pause consume" to { src: String ->
                assertWiring(setInactiveConsumes(bodyOf(src, SET_INACTIVE_SIG, TRACKER_FILE)),
                    audience = "setInactive pause (mutated)")
            },
            "setInactive outcome resolution" to { src: String ->
                assertWiring(
                    setInactiveConsumes(bodyOf(src, SET_INACTIVE_SIG, TRACKER_FILE)),
                    audience = "setInactive outcome (mutated)",
                )
            },
            "markStreamError store write" to { src: String ->
                assertWiring(markMutatorWritesStore(src), audience = "markStreamError (mutated)")
            },
            "clearStreamError store write" to { src: String ->
                assertWiring(clearMutatorWritesStore(src), audience = "clearStreamError (mutated)")
            },
            "cancel-is-not-error" to { src: String ->
                assertWiring(
                    notInCancellationHandler(normalize(src), "ui/chat/ChatViewModel.kt"),
                    audience = "cancel-is-not-error (mutated)",
                )
            },
            "engine funnel" to { src: String ->
                assertWiring(engineFunnelIntact(src), audience = "engine funnel (mutated)")
            },
            "engine deferred site" to { src: String ->
                assertWiring(engineFunnelIntact(src), audience = "engine deferred site (mutated)")
            },
            "engine tail drain" to { src: String ->
                assertWiring(engineFunnelIntact(src), audience = "engine tail drain (mutated)")
            },
        )
        val mutated = mapOf(
            "setInlineError mark" to inlineErrorSource().replace(
                "if (sid.isNotEmpty()) SessionActivityTracker.markStreamError(sid)",
                "if (sid.isNotEmpty()) { /* flag removed */ }",
            ),
            "clearInlineError clear" to promptToolsSource().replace(
                "SessionActivityTracker.clearStreamError(sid)",
                "/* clear removed */",
            ),
            "setActive stale drop" to trackerSource().replace(
                "pendingErrorFlag.clear(sessionId)\n",
                "",
            ),
            "setActive cancellation drop" to trackerSource().replace(
                "pendingCancellationFlag.clear(sessionId)",
                "/* cancellation clear removed */",
            ),
            "setActive pause drop" to trackerSource().replace(
                "pendingContextPauseFlag.clear(sessionId)",
                "/* pause clear removed */",
            ),
            "setInactive consume" to trackerSource().replace(
                "val wasError = pendingErrorFlag.consume(sessionId)",
                "val wasError = false",
            ),
            "setInactive cancellation consume" to trackerSource().replace(
                "val wasCancelled = pendingCancellationFlag.consume(sessionId)",
                "val wasCancelled = false",
            ),
            "setInactive pause consume" to trackerSource().replace(
                "val wasContextPaused = pendingContextPauseFlag.consume(sessionId)",
                "val wasContextPaused = false",
            ),
            "setInactive outcome resolution" to trackerSource().replace(
                "SessionRunOutcome.fromFlags(wasError, wasCancelled, wasContextPaused)",
                "SessionRunOutcome.fromFlags(wasError, wasCancelled, false)",
            ),
            "markStreamError store write" to trackerSource().replace(
                "if (pendingErrorFlag.mark(sessionId)) {",
                "if (false) {",
            ),
            "clearStreamError store write" to trackerSource().replace(
                "if (pendingErrorFlag.clear(sessionId)) {",
                "if (false) {",
            ),
            "cancel-is-not-error" to chatViewModelSource().replace(
                "catch (e: Exception) {\n                            AppLogger.error(TAG_STREAM, \"resume runAgentLoop EXCEPTION",
                "catch (e: CancellationException) {\n                            AppLogger.error(TAG_STREAM, \"resume runAgentLoop EXCEPTION",
            ),
            "engine funnel" to engineSource().replace(
                "host.setInlineError(host.string(R.string.error_content_filtered))",
                "host.someOtherErrorChannel(host.string(R.string.error_content_filtered))",
            ),
            "engine deferred site" to engineSource().replace(
                "loopState.pendingInlineError = host.string(R.string.error_stream_interrupted)",
                "host.someOtherErrorChannel(host.string(R.string.error_stream_interrupted))",
            ),
            "engine tail drain" to engineSource().replace(
                "terminalErrorToSurface(pendingInlineError, persistedRowId)",
                "terminalErrorToSurface(null, persistedRowId)",
            ),
        )
        for ((name, assertion) in assertions) {
            val source = mutated.getValue(name)
            if (source == originalSourceFor(name)) {
                // The production source no longer carries the wiring this
                // control edits (it was removed for real — e.g. while mutation
                // testing this very tree), so the edited copy is identical.
                // The meaningful check then is the inverse: the assertion must
                // reject the LIVE source, which is what the removal proves.
                val rejected = try {
                    assertion(source)
                    false
                } catch (e: AssertionError) {
                    true
                }
                assertTrue(
                    "the live source lost '$name' but the wiring assertion still accepts it",
                    rejected,
                )
                continue
            }
            val threw = try {
                assertion(source)
                false
            } catch (e: AssertionError) {
                true
            }
            assertTrue("removing '$name' must turn its wiring assertion red", threw)
        }
    }

    @Test
    fun `the funnel probe rejects a second error channel`() {
        val leaked = engineSource().replace(
            "loopState.terminalErrorSurfaced = true",
            "_error.value = \"bypassed\"\n                    loopState.terminalErrorSurfaced = true",
        )
        val threw = try {
            assertWiring(engineFunnelIntact(leaked), audience = "engine funnel (leaked channel)")
            false
        } catch (e: AssertionError) {
            true
        }
        assertTrue("a second error channel in the engine must fail the funnel probe", threw)
    }

    @Test
    fun `each real funnel site independently rejects deletion and duplication`() {
        val body = normalize(engineCode(engineSource()))
        assertWiring(engineFunnelIntact(body), "unmodified real source")
        for (site in engineFunnelSites()) {
            val position = funnelSiteOffsets(body, site).single()
            val deleted = body.removeRange(position, position + site.call.length)
            assertFunnelRejected(deleted, "delete ${site.name}")
            val duplicated = body.substring(0, position) + site.call + "; " + body.substring(position)
            assertFunnelRejected(duplicated, "duplicate ${site.name}")
            println("FUNNEL_NEGATIVE delete+duplicate ${site.name}")
        }
    }

    @Test
    fun `same resource sibling or new site cannot compensate for a missing site`() {
        val body = normalize(engineCode(engineSource()))
        val sites = engineFunnelSites()
        val missing = sites.single { it.name == "deterministic empty wall" }
        val sibling = sites.single { it.name == "repetition-dominated wall" }
        val missingAt = funnelSiteOffsets(body, missing).single()
        val lost = body.removeRange(missingAt, missingAt + missing.call.length)
        val siblingAt = funnelSiteOffsets(lost, sibling).single()
        // Same key and SAME total: duplicate another owner cannot replace it.
        assertFunnelRejected(lost.substring(0, siblingAt) + sibling.call + "; " + lost.substring(siblingAt),
            "same resource sibling compensation")
        assertFunnelRejected(lost + "\n" + missing.call, "relocated out of its owning guard")
        assertFunnelRejected(body + "\nhost.setInlineError(host.string(R.string.error_stream_interrupted))",
            "unlisted added direct site")
        assertFunnelRejected(body + "\nloopState.pendingInlineError = host.string(R.string.error_context_window_exceeded)",
            "unlisted added deferred site")
    }

    @Test
    fun `comments strings and inert guard names cannot replace an owned site`() {
        val body = normalize(engineCode(engineSource()))
        val quote = '"'
        for (site in engineFunnelSites()) {
            val position = funnelSiteOffsets(body, site).single()
            val head = body.substring(0, position)
            val tail = body.substring(position + site.call.length)
            for (decoy in listOf("/* ${site.call} */", "// ${site.call}\n", "$quote${site.call}$quote")) {
                assertFunnelRejected(head + decoy + tail, "decoy ${site.name}")
            }
        }
        val guarded = engineFunnelSites().single { it.name == "deterministic empty wall" }
        val owner = guarded.owners.last()
        val inertOwner = body.replace(owner, "if (false) { /* $owner */")
        assertFunnelRejected(inertOwner, "commented owning deterministic-empty guard")
        val decoys = "/* outer /* nested */ end */\nval s = " + quote + "URL // " + '$' +
            "{" + quote + "x" + quote + "} /* text */" + quote
        assertFalse("literal content must not become code", engineCode(decoys).contains("URL"))
        assertWiring(engineFunnelIntact(body + "\n/* ${guarded.call} */\n" + quote + guarded.call + quote),
            "harmless non-code duplicates")
    }

    @Test
    fun `context capacity persists a pause instead of a terminal error`() {
        val source = engineSource()
        assertWiring(contextPauseIntact(source), "context pause")
        for (call in listOf("persistTranscriptRow(", "contextPause = ContextPauseDescriptor(")) {
            val guard = "if (TruncatedToolCallPolicy.isContextWindowTruncated(turnFinishReason)) {"
            val start = source.indexOf(guard)
            val at = source.indexOf(call, start)
            assertTrue("context branch must contain $call", at > start)
            val mutated = source.replaceRange(at, at + call.length, "removedContextBoundary(")
            assertTrue("removing $call must reject the pause boundary", contextPauseIntact(mutated) != null)
        }
        val leaked = source.replace(
            "contextPause = ContextPauseDescriptor(",
            "host.setInlineError(host.string(R.string.error_context_window_exceeded))\ncontextPause = ContextPauseDescriptor(",
        )
        assertTrue("capacity pause cannot also settle as a provider error", contextPauseIntact(leaked) != null)
    }

    private fun contextPauseIntact(source: String): String? {
        val branch = bodyOf(source,
            "if (TruncatedToolCallPolicy.isContextWindowTruncated(turnFinishReason))", ENGINE_FILE)
        return when {
            !contains(branch, "persistTranscriptRow(") -> "context pause lost transcript persistence"
            !contains(branch, "contextPause = ContextPauseDescriptor(") -> "context pause lost its descriptor"
            indexOf(branch, "persistTranscriptRow(") > indexOf(branch, "contextPause = ContextPauseDescriptor(") ->
                "context pause must save before claiming progress is safe"
            contains(branch, "host.setInlineError(") || contains(branch, "loopState.pendingInlineError =") ->
                "capacity pause must not enter the terminal-error funnel"
            !contains(branch, "break@turnLoop") -> "context pause must stop the next dispatch"
            else -> null
        }
    }

    private fun assertFunnelRejected(source: String, audience: String) {
        val rejected = try {
            assertWiring(engineFunnelIntact(source), audience)
            false
        } catch (_: AssertionError) {
            true
        }
        assertTrue("$audience must fail the SAME production wiring assertion", rejected)
    }

    // ── the wiring assertions themselves (reused by the controls) ────────────

    private fun assertWiring(verdict: String?, audience: String) {
        if (verdict != null) fail("wiring assertion failed for $audience: $verdict")
    }

    private fun setInlineErrorFlags(body: String): String? = when {
        !contains(body, "SessionActivityTracker.markStreamError(sid)") ->
            "setInlineError must flag the session: no markStreamError(sid) call in its body"
        indexOf(body, "SessionActivityTracker.markStreamError(sid)") >
            indexOf(body, "if (lastAssistantIdx >= 0) {") ->
            "the flag must be set for EVERY terminal failure, not only when an assistant bubble exists"
        indexOf(body, "SessionActivityTracker.markStreamError(sid)") >
            indexOf(body, "flushAllStreamingDeltas()") ->
            "the flag must be set before the banner is built (and well before the run unwinds)"
        else -> null
    }

    private fun clearInlineErrorRetracts(body: String): String? = when {
        !contains(body, "SessionActivityTracker.clearStreamError(sid)") ->
            "clearInlineError must retract the flag: no clearStreamError(sid) call in its body"
        indexOf(body, "SessionActivityTracker.clearStreamError(sid)") >
            indexOf(body, "return") ->
            "the retraction must run before the early returns, or a recovery that has no banner cannot undo the flag"
        else -> null
    }

    private fun setActiveDropsStale(body: String): String? = when {
        !contains(body, "pendingErrorFlag.clear(sessionId)") ->
            "setActive must drop the previous run's flag: no pendingErrorFlag.clear(sessionId)"
        !contains(body, "pendingCancellationFlag.clear(sessionId)") ->
            "setActive must also drop a cancellation left by the previous run"
        !contains(body, "pendingContextPauseFlag.clear(sessionId)") ->
            "setActive must also drop a pause outcome left by the previous run"
        else -> null
    }

    private fun setInactiveConsumes(body: String): String? = when {
        !contains(body, "val wasError = pendingErrorFlag.consume(sessionId)") ->
            "setInactive must consume the terminal error flag"
        !contains(body, "val wasCancelled = pendingCancellationFlag.consume(sessionId)") ->
            "setInactive must consume the explicit cancellation flag"
        !contains(body, "val wasContextPaused = pendingContextPauseFlag.consume(sessionId)") ->
            "setInactive must consume the explicit context pause flag"
        !contains(body, "SessionRunOutcome.fromFlags(wasError, wasCancelled, wasContextPaused)") ->
            "setInactive must resolve all three flags into the completion outcome"
        else -> null
    }

    private fun markMutatorWritesStore(source: String): String? {
        val body = bodyOf(source, "fun markStreamError(sessionId: String)", TRACKER_FILE)
        return when {
            !contains(body, "pendingErrorFlag.mark(sessionId)") ->
                "markStreamError must write the run-scoped store"
            contains(body, "pendingErrorFlag.consume(") ->
                "markStreamError must not consume the flag it just set"
            else -> null
        }
    }

    private fun clearMutatorWritesStore(source: String): String? {
        val body = bodyOf(source, "fun clearStreamError(sessionId: String)", TRACKER_FILE)
        return when {
            !contains(body, "pendingErrorFlag.clear(sessionId)") ->
                "clearStreamError must retract the flag in the run-scoped store"
            contains(body, "completionListener?.invoke") ->
                "clearStreamError must not fire the completion listener — setInactive owns that"
            else -> null
        }
    }

    private fun notInCancellationHandler(body: String, rel: String): String? {
        val needle = "SessionActivityTracker.markStreamError(activeSessionId)"
        var from = 0
        while (true) {
            val idx = body.indexOf(needle, from)
            if (idx < 0) return null
            val previousCatch = body.lastIndexOf("catch (e:", idx)
            if (previousCatch < 0) return "$rel: mark without a preceding catch"
            val handler = body.substring(previousCatch, idx)
            if (!handler.startsWith("catch (e: Exception)")) {
                return "$rel: mark sits in `$handler` — a cancelled run must not be reported as failed"
            }
            from = idx + 1
        }
    }

    private fun runnerMapsVerdict(body: String): String? = when {
        !contains(body, "when (outcome)") -> "the runner must branch on the tracker outcome"
        !contains(body, "SessionRunOutcome.ERROR -> ScheduledTask.RESULT_ERROR") ->
            "the runner must map a flagged run to RESULT_ERROR"
        !contains(body, "SessionRunOutcome.SUCCESS -> ScheduledTask.RESULT_OK") ->
            "the runner must map a clean run to RESULT_OK"
        !contains(body, "SessionRunOutcome.CANCELLED -> ScheduledTask.RESULT_CANCELLED") ->
            "the runner must preserve explicit cancellation as RESULT_CANCELLED"
        else -> null
    }

    private data class FunnelSite(
        val name: String,
        val call: String,
        val owners: List<String>,
        val outside: List<String> = emptyList(),
    )

    /** Resource/call + owning real branch, not the total number of banners.
     * The five output-wall sites share a key, but never share an owner. */
    private fun engineFunnelSites(): List<FunnelSite> {
        val noTools = "if (toolCalls.isEmpty()) {"
        val errorFinish = "if (toolCalls.isEmpty() && ContentFilterFinishPolicy.isErrorShapedFinish(turnFinishReason)) {"
        val errorPartial = "if (turnTextRaw.isNotEmpty()) {"
        val length = "if (TruncatedToolCallPolicy.isTruncatedFinish(turnFinishReason)) {"
        val emptyWall = "if (turnText.isEmpty()) {"
        val deterministic = "if (loopState.deterministicEmptyStreak >= com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.deterministicEmptyLimit()) {"
        val deferred = "loopState.pendingInlineError = host.string(R.string."
        val outputWall = deferred + "error_output_truncated_repeated)"
        return listOf(
            FunnelSite("error-shaped partial ceiling", deferred + "error_stream_interrupted)", listOf(errorFinish, errorPartial),
                listOf("if (loopState.eofStubContinues < eofStubMax) {")),
            FunnelSite("error-shaped empty after retry", "host.setInlineError(host.string(R.string.error_stream_interrupted))",
                listOf(errorFinish), listOf(errorPartial)),
            FunnelSite("content-filter refusal", "host.setInlineError(host.string(R.string.error_content_filtered))",
                listOf("if (blockedEmptyReply) {")),
            FunnelSite("deterministic empty wall", outputWall, listOf(noTools, length, emptyWall, deterministic)),
            FunnelSite("empty wall retry ceiling", outputWall, listOf(noTools, length, emptyWall), listOf(deterministic)),
            FunnelSite("repetition-dominated wall", outputWall, listOf(noTools, length, "if (isRepetitionDominated(turnText)) {")),
            FunnelSite("visible wall continuation ceiling", outputWall, listOf(noTools, length,
                "if (loopState.lengthWallContinues >= com.rikkaminis.app.data.AgentRuntimeLimitsPrefs.lengthWallContinues()) {")),
            FunnelSite("empty clean-turn hint", "loopState.pendingInlineError = hint", listOf(noTools,
                "if (TurnVisibleContent.isEmptyTurn(turnText, turnVisibleBlocks, turnFinishReason, turnTruncated)) {")),
            FunnelSite("EOF partial continuation ceiling", outputWall,
                listOf(noTools, "if (turnTruncated && hasVisibleContent) {")),
            FunnelSite("persisted tail banner drain", "host.setInlineError(banner)", listOf(noTools, "?.let { banner ->")),
        )
    }

    private fun funnelSiteOffsets(body: String, site: FunnelSite): List<Int> {
        fun scopes(guard: String): List<IntRange> = Regex(Regex.escape(guard)).findAll(body).mapNotNull {
            val open = body.indexOf('{', it.range.first)
            val close = matchingBrace(body, open)
            if (close > open) open..close else null
        }.toList()
        val inside = site.owners.map { scopes(it) }
        val outside = site.outside.map { scopes(it) }
        if (inside.any { it.isEmpty() } || outside.any { it.isEmpty() }) return emptyList()
        return Regex(Regex.escape(site.call)).findAll(body).map { it.range.first }
            .filter { p -> inside.all { group -> group.any { p in it } } &&
                outside.none { group -> group.any { p in it } } }.toList()
    }

    /** Blank comments and literals without changing offsets; interpolation
     * strings and nested block comments cannot forge a code-site or guard. */
    private fun engineCode(source: String): String {
        val out = source.toCharArray()
        var i = 0
        while (i < source.length) {
            val end = when {
                source.startsWith("//", i) || source.startsWith("/*", i) -> engineCommentEnd(source, i)
                source[i] == '"' || source[i] == '\'' -> engineLiteralEnd(source, i)
                else -> { i++; continue }
            }
            for (p in i until end) if (out[p] != '\n') out[p] = ' '
            i = end
        }
        return String(out)
    }

    private fun engineCommentEnd(s: String, start: Int): Int {
        if (s.startsWith("//", start)) return s.indexOf('\n', start).let { if (it < 0) s.length else it }
        var depth = 1
        var i = start + 2
        while (i < s.length && depth > 0) {
            when {
                s.startsWith("/*", i) -> { depth++; i += 2 }
                s.startsWith("*/", i) -> { depth--; i += 2 }
                else -> i++
            }
        }
        return i
    }

    private fun engineLiteralEnd(s: String, start: Int): Int {
        val quote = s[start]
        val triple = s.startsWith("\"\"\"", start)
        var i = start + if (triple) 3 else 1
        while (i < s.length) {
            when {
                triple && s.startsWith("\"\"\"", i) -> return i + 3
                !triple && s[i] == '\\' -> i += 2
                !triple && s[i] == quote -> return i + 1
                quote == '"' && s.startsWith("\${", i) -> i = engineTemplateEnd(s, i + 2)
                else -> i++
            }
        }
        return s.length
    }

    private fun engineTemplateEnd(s: String, start: Int): Int {
        var depth = 1
        var i = start
        while (i < s.length && depth > 0) {
            when {
                s.startsWith("//", i) || s.startsWith("/*", i) -> i = engineCommentEnd(s, i)
                s[i] == '"' || s[i] == '\'' -> i = engineLiteralEnd(s, i)
                s[i] == '{' -> { depth++; i++ }
                s[i] == '}' -> { depth--; i++ }
                else -> i++
            }
        }
        return i
    }

    private fun engineFunnelIntact(source: String): String? {
        val body = normalize(engineCode(source))
        val actual = Regex("""host\.setInlineError\s*\(|loopState\.pendingInlineError\s*=(?!\s*null\b)""")
            .findAll(body).map { it.range.first }.toSet()
        val owned = mutableSetOf<Int>()
        for (site in engineFunnelSites()) {
            val matches = funnelSiteOffsets(body, site)
            if (matches.size != 1) return "${site.name}: expected exactly its own funnel site, found ${matches.size}"
            if (!owned.add(matches.single())) return "${site.name}: two manifest entries claimed one site"
        }
        if (actual != owned) return "unlisted or missing funnel sites: actual=$actual owned=$owned"
        // The deferred slot must actually drain: the tail hands BOTH the
        // banner and the persist result to TerminalErrorPlacement and puts
        // what comes back onto the same funnel. A slot nobody drains would
        // swallow the banner instead of surfacing it.
        if (!contains(body, "terminalErrorToSurface(pendingInlineError, persistedRowId)")) {
            return "the turn tail no longer drains the deferred banner through TerminalErrorPlacement"
        }
        if (!contains(body, "host.setInlineError(banner)")) {
            return "the deferred banner flush no longer surfaces through the setInlineError funnel"
        }
        if (contains(body, "_error.value =")) {
            return "the engine opened a second error channel (_error.value) that bypasses setInlineError"
        }
        return null
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun originalSourceFor(name: String): String = when (name) {
        "setInlineError mark" -> inlineErrorSource()
        "clearInlineError clear" -> promptToolsSource()
        "setActive stale drop", "setActive cancellation drop", "setActive pause drop", "setInactive consume",
        "setInactive cancellation consume", "setInactive pause consume", "setInactive outcome resolution",
        "markStreamError store write", "clearStreamError store write" -> trackerSource()
        "cancel-is-not-error" -> chatViewModelSource()
        "engine funnel", "engine deferred site", "engine tail drain" -> engineSource()
        else -> error("unknown control '$name'")
    }

    private fun contains(haystack: String, needle: String) = haystack.contains(needle)

    private fun indexOf(haystack: String, needle: String) = haystack.indexOf(needle)

    /** Drop comments, then collapse whitespace so multi-line code matches one literal. */
    private fun normalize(text: String): String {
        val noComments = text
            .replace(Regex("""//[^\n]*"""), " ")
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), " ")
        return noComments.replace(Regex("""\s+"""), " ").trim()
    }

    private fun occurrences(text: String, needle: String): Int {
        var count = 0
        var from = 0
        while (from <= text.length - needle.length) {
            val hit = text.indexOf(needle, from)
            if (hit < 0) return count
            count++
            from = hit + 1
        }
        return count
    }

    /** The normalized body of the function declared by [signature]. */
    private fun bodyOf(source: String, signature: String, rel: String): String {
        val body = normalize(source)
        val start = body.indexOf(signature)
        assertTrue("'$signature' not found in $rel", start >= 0)
        val open = body.indexOf('{', start)
        assertTrue("no body after '$signature' in $rel", open > start)
        val close = matchingBrace(body, open)
        assertTrue("unbalanced body for '$signature' in $rel", close > open)
        return body.substring(open, close + 1)
    }

    /** Index of the `}` matching the `{` at [openIndex]; -1 when unbalanced. */
    private fun matchingBrace(text: String, openIndex: Int): Int {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in openIndex until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    /** A source under `src/main/java/com/rikkaminis/app/` (package-relative [rel]). */
    private fun appSource(rel: String): String =
        sourceFile("src/main/java/com/rikkaminis/app/$rel").readText()

    private fun trackerSource(): String = sourceFile(TRACKER_FILE).readText()
    private fun inlineErrorSource(): String = sourceFile(INLINE_ERROR_FILE).readText()
    private fun promptToolsSource(): String = sourceFile(PROMPT_TOOLS_FILE).readText()
    private fun chatViewModelSource(): String = sourceFile(CHAT_VM_FILE).readText()
    private fun engineSource(): String = sourceFile(ENGINE_FILE).readText()

    /** Walk up from the CWD (same technique as [AppInitSkipGuardWiringTest]). */
    private fun sourceFile(rel: String): File {
        val viaAndroid = "src/android/app/$rel"
        var dir: File? = File(".").absoluteFile
        while (dir != null) {
            val d = dir
            if (File(d, rel).isFile) return File(d, rel)
            if (File(d, viaAndroid).isFile) return File(d, viaAndroid)
            dir = d.parentFile
        }
        error("'$rel' not found from ${File(".").absoluteFile}")
    }

    private companion object {
        const val TRACKER_FILE = "src/main/java/com/rikkaminis/app/service/SessionActivityTracker.kt"
        const val INLINE_ERROR_FILE = "src/main/java/com/rikkaminis/app/ui/chat/ChatInlineErrorExt.kt"
        const val PROMPT_TOOLS_FILE = "src/main/java/com/rikkaminis/app/ui/chat/ChatPromptAndTools.kt"
        const val CHAT_VM_FILE = "src/main/java/com/rikkaminis/app/ui/chat/ChatViewModel.kt"
        const val ENGINE_FILE = "src/main/java/com/rikkaminis/app/ui/chat/AgentLoopEngine.kt"

        /** Package-relative (under `com/rikkaminis/app/`) path used by [appSource]. */
        const val RUNNER_REL = "scheduled/ScheduledTaskRunner.kt"

        const val SET_INLINE_ERROR_SIG = "internal fun ChatViewModel.setInlineError("
        const val CLEAR_INLINE_ERROR_SIG = "internal fun ChatViewModel.clearInlineError()"
        const val SET_ACTIVE_SIG = "fun setActive(sessionId: String, onStop: (() -> Unit)? = null)"
        const val SET_INACTIVE_SIG = "fun setInactive(sessionId: String, canResumeAtEnd: Boolean)"
    }
}
