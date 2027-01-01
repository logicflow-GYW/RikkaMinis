package com.rikkaminis.app.ui.chat

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [R5-C C-C-04①② / C-C-05 / C-C-06 / C-C-07①②] Wiring pins for the fixes that
 * only exist as call sites inside the ViewModel / executor / cleanup files — the
 * pure decisions are pinned by StopCleanupPlanTest and ToolLoopDetectorTest, so
 * losing a call (or moving it to the wrong side of its gate) would otherwise be
 * invisible to the suite.
 *
 * Each assertion fails when the call disappears, when the gate guard is
 * dropped, or when the single-sourced constant is inlined again.
 */
class R5C3EditToolGatesWiringTest {

    private val base = "src/android/app/src/main/java/com/rikkaminis/app/"

    private val vm by lazy { readRepoFile(base + "ui/chat/ChatViewModel.kt") }
    private val queue by lazy { readRepoFile(base + "ui/chat/ChatQueueInterruption.kt") }
    private val retryOps by lazy { readRepoFile(base + "ui/chat/ChatRetryOps.kt") }
    private val routing by lazy { readRepoFile(base + "ui/chat/ChatModelRouting.kt") }
    private val prompt by lazy { readRepoFile(base + "ui/chat/ChatPromptAndTools.kt") }
    private val plan by lazy { readRepoFile(base + "ui/chat/StopCleanupPlan.kt") }

    // ── C-C-05: edit sends skip the context gates ───────────────────────────

    @Test
    fun `edit sends skip old-history context gates`() {
        val body = vm.substringAfter("fun sendMessage(rawText: String")
            .substringBefore("internal suspend fun runAgentLoop(")
        val probe = body.indexOf("val editingSend = _editingMessageId.value != null")
        assertTrue("edit-send probe missing", probe > 0)
        assertTrue("old usage cannot reject an edit before its new projection exists",
            !body.contains("checkContextBeforeSend()"))
        assertTrue("an edit must bypass the old context-pause queue admission",
            body.contains("if (_contextPause.value != null && !editingSend)"))
        val compact = body.indexOf("if (!editingSend) maybeTriggerAutoCompact()")
        val await = body.indexOf("if (!editingSend) awaitAutoCompactIfNeeded()")
        assertTrue("auto-compact trigger must be skipped for edits ($compact > $probe)", compact > probe)
        assertTrue("auto-compact await must be skipped for edits ($await > $probe)", await > probe)
    }

    @Test
    fun `only a claimed edit consumes its editor state before rewriting history`() {
        val body = vm.substringAfter("fun sendMessage(rawText: String")
            .substringBefore("internal suspend fun runAgentLoop(")
        val claim = body.indexOf("if (!claimed) {")
        val clear = body.indexOf("_editingMessageId.value = null")
        val rewrite = body.indexOf("truncateBeforeEdit(editingId)")
        assertTrue("claim refusal and edit consumption must exist", claim >= 0 && clear > claim)
        val refusal = body.substring(claim, clear)
        assertTrue("a losing edit must return the composer text",
            refusal.contains("restoreComposerAfterRefusal(text)"))
        assertTrue("a losing edit must refuse before consuming editor state",
            refusal.contains("return SendAdmission.REJECTED"))
        assertTrue("the edit must clear its attachment snapshot before truncation",
            body.indexOf("_preEditAttachments.value = null", clear) in clear until rewrite)
        assertTrue("the edit must clear its paste snapshot before truncation",
            body.indexOf("_preEditPastes.value = null", clear) in clear until rewrite)
        assertTrue("history rewrite must follow edit consumption", rewrite > clear)
    }

    // ── C-C-04①: in-place sub-message cut clears an anchored marker ─────────

    @Test
    fun `sub-message truncation drops the marker anchored on the rewritten row`() {
        val helper = vm.indexOf("internal suspend fun ChatViewModel.dropCompactMarkerIfAnchoredOnRow(")
        assertTrue("anchored-marker helper missing", helper > 0)
        val body = vm.substring(helper, minOf(vm.length, helper + 800))
        assertTrue(
            "helper must bail out unless the marker anchors on the truncated row",
            body.contains("if (!compactMarkerAnchoredOnRow(_cachedLatestMarker, truncatedRowId)) return"),
        )
        assertTrue("helper must delete the stale marker row", body.contains("dao.deleteCompactMarkers("))
        val call = vm.indexOf("dropCompactMarkerIfAnchoredOnRow(sid, row.id)")
        assertTrue("helper must be CALLED from the sub-message cut ($call < $helper)", call in 1 until helper)
    }

    // ── C-C-04②: both sibling rollback paths clean marker + pressure ────────

    @Test
    fun `both sibling rollback paths drop the marker and reset pressure`() {
        for ((name, src) in listOf("ChatRetryOps.kt" to retryOps, "ChatModelRouting.kt" to routing)) {
            val rollback = src.indexOf("rollbackIncompleteTurn()")
            val marker = src.indexOf("dropCompactMarkerIfRewound(")
            val pressure = src.indexOf("resetContextPressureState()")
            assertTrue("$name: rollback missing", rollback > 0)
            assertTrue("$name: marker rewind missing", marker > rollback)
            assertTrue("$name: pressure reset missing", pressure > rollback)
        }
    }

    // ── C-C-06: reminder written after the slot, orphan cleaned up ──────────

    @Test
    fun `resume writes the reminder only after the slot it waits on`() {
        val write = vm.indexOf("val reminder = CONTINUATION_REMINDER_TEXT")
        assertTrue("reminder write missing", write > 0)
        val slot = vm.lastIndexOf("SessionConcurrencyManager.acquireSlot(activeSessionId)", write)
        assertTrue("reminder write must come after its slot acquisition ($slot < $write)", slot in 1 until write)
        val claim = vm.indexOf("resume streamJob aborted after slot (claim revoked")
        assertTrue("claim re-validation missing", claim in slot until write)
        assertTrue(
            "reminder text must stay single-sourced in StopCleanupPlan.kt",
            !vm.contains("The user stopped the previous response") &&
                plan.contains("The user stopped the previous response"),
        )
    }

    @Test
    fun `stop cleanup removes the orphan reminder and keeps the bubble resumable`() {
        assertTrue(
            "cleanup must probe the reminder tail explicitly",
            queue.contains("isContinuationReminderTail(it.role, it.content)"),
        )
        assertTrue(
            "the placeholder arm must honour the plan's reminder drop",
            queue.contains("if (stopPlan.dropContinuationReminder) dropContinuationReminderTail()"),
        )
        assertTrue(
            "the orphan remover must exist",
            queue.contains("internal fun ChatViewModel.dropContinuationReminderTail()"),
        )
        assertTrue(
            "the DB delete must refuse a partial delete when the row is not the tail",
            queue.contains("is not the DB tail — kept (no partial delete)"),
        )
    }

    // ── C-C-07①: dispatch is budgeted before the child runs ─────────────────

    @Test
    fun `sub-agent dispatch charges the run's budget before the child runs`() {
        val at = prompt.indexOf("internal suspend fun ChatViewModel.executeSpawnAgentTool(")
        assertTrue("the dispatch function is gone", at > 0)
        val body = prompt.substring(at)
        val call = body.indexOf("ChatMutationMethods.prompt(")
        assertTrue("the dispatch call site is gone", call > 0)
        assertTrue(
            "dispatch must refuse past the run deadline before prompting",
            body.indexOf("parentBudget?.isExpired() == true") in 0 until call,
        )
        // The single dispatch charge moved to the common admission transaction:
        // charging here would double-charge spawn and omit native CLI children.
        assertTrue("the shared path must identify this exact parent run",
            body.indexOf(".put(\"parentRunId\", parentRunId)") in 0 until call)
        assertTrue("the frozen run must originate in the active engine turn",
            body.indexOf("val parentRunId = traceObserver.activeRunId") in 0 until call)
        assertTrue("both initial and atomic admission must recheck this caller",
            body.contains("verifyCaller = verifyParent"))
        assertTrue(body.contains("streamingClaimToken === parentClaimToken"))
        assertTrue(body.contains("streamingClaimEpoch == parentClaimEpoch"))
        assertTrue(body.contains("traceObserver.activeRunBudget === parentBudget"))
        assertSharedDispatchCharge(dispatchChargeSources())
    }

    @Test
    fun `negative control - losing any shared dispatch charge link is rejected`() {
        val sources = dispatchChargeSources()
        for ((file, token) in listOf(
            "debug/ChatMutationMethods.kt" to "DispatchTasks.begin(",
            "service/DispatchTasks.kt" to "DispatchAdmission.reserve(",
            "service/DispatchTasks.kt" to "ParentRunDispatches.admit(",
            "service/DispatchTasks.kt" to "publish(true)",
            "agent/runtime/ChildDispatchPolicy.kt" to "return run.budget.admitChildDispatch(reserve)",
            "agent/runtime/AgentExecutionBudget.kt" to "providerAttemptsUsed++",
        )) {
            val original = sources.getValue(file)
            val mutated = original.replace(token, "REMOVED_DISPATCH_CHARGE_LINK")
            assertTrue("mutation must change $file", original != mutated)
            var rejected = false
            try {
                assertSharedDispatchCharge(sources + (file to mutated))
            } catch (_: AssertionError) {
                rejected = true
            }
            assertTrue("missing dispatch charge link must fail: $file", rejected)
        }
    }

    private fun dispatchChargeSources(): Map<String, String> = listOf(
        "debug/ChatMutationMethods.kt", "service/DispatchTasks.kt",
        "agent/runtime/ChildDispatchPolicy.kt", "agent/runtime/AgentExecutionBudget.kt",
    ).associateWith { readRepoFile(base + it) }

    private fun assertSharedDispatchCharge(sources: Map<String, String>) {
        val common = sources.getValue("debug/ChatMutationMethods.kt")
            .substringAfter("    suspend fun prompt(")
        val begin = common.indexOf("DispatchTasks.begin(")
        val create = common.indexOf("HeadlessChatRunner.ensureSession(")
        assertTrue("common admission must reserve before creating a child session",
            begin >= 0 && create > begin)
        assertTrue("admission refusal must return before starting a child",
            common.substring(begin, create).contains("?.let { return refusal(it) }"))
        assertTrue("creation and child policy must come from the tested mode",
            common.contains("val mode = PromptDispatchMode(existingId, parentId)"))
        assertTrue(common.contains("sessionId, mode.childDispatch, parentRunId, verifyCaller)"))
        assertTrue(common.contains("val dispatch = mode.background(dispatchId,"))
        val source = sources.getValue("service/DispatchTasks.kt")
        val dispatch = source.substringAfter("    fun begin(").substringBefore("    fun bindPendingSend(")
        assertTrue("all prompt modes must enter the tested admission transaction",
            dispatch.contains("DispatchAdmission.reserve({ rows.value }, task, capacity, parentRunId, verifyCaller)"))
        assertTrue("the admission transaction must durably publish the actual receipt",
            dispatch.contains("publish(context, listOf(task) + rows.value, sync)"))
        val admission = source.substringAfter("internal object DispatchAdmission {")
            .substringBefore("internal object DispatchTasks {")
        assertTrue("children must enter the exact parent-run budget transaction",
            admission.contains("return ParentRunDispatches.admit(requireNotNull(task.parentId), parentRunId, verifyCaller) {"))
        assertTrue("only the child transaction requests synchronous publication",
            admission.substringAfter("ParentRunDispatches.admit(").contains("publish(true)"))
        val registry = sources.getValue("agent/runtime/ChildDispatchPolicy.kt")
            .substringAfter("    fun admit(").substringBefore("    fun isChild(")
        assertTrue("the registry must select this run rather than a replacement",
            registry.contains("runs[sessionId]?.takeIf { it.id == runId }"))
        assertTrue("the registry must spend that run's existing budget",
            registry.contains("return run.budget.admitChildDispatch(reserve)"))
        val budget = sources.getValue("agent/runtime/AgentExecutionBudget.kt")
            .substringAfter("    internal fun admitChildDispatch(")
            .substringBefore("    fun consumeTurn(")
        val reserve = budget.indexOf("reserve()")
        val charge = budget.indexOf("providerAttemptsUsed++")
        val lease = budget.indexOf("childDispatchStarted = true")
        assertTrue("dispatch reservation and charge must share the budget lock",
            budget.contains("synchronized(lock)"))
        assertTrue("provider refusal must precede durable reservation",
            budget.indexOf("providerAttemptsUsed >= maxProviderAttempts") in 0 until reserve)
        assertTrue("only a successful durable reservation may charge once and consume the child lease",
            reserve >= 0 && charge > reserve && lease > charge)
    }

    // ── C-C-07②: provider-null fallback obeys the final-failure predicate ───

    @Test
    fun `provider-null title fallback obeys the final-failure predicate`() {
        val predicate = prompt.indexOf("fun titleFailureIsFinal(): Boolean")
        val nullBranch = prompt.indexOf("if (provider == null) {")
        assertTrue("titleFailureIsFinal missing", predicate > 0)
        assertTrue("provider==null branch missing", nullBranch > predicate)
        val window = prompt.substring(nullBranch, minOf(prompt.length, nullBranch + 1600))
        assertTrue(
            "the fallback must be gated by titleFailureIsFinal",
            window.contains("if (!titleFailureIsFinal()) {"),
        )
        assertTrue(
            "the gated fallback must be the first-message title write",
            window.contains("applyFallbackTitleFromFirstMessage(\"no provider available\")"),
        )
    }

    /** Walks up from user.dir so the test runs from the module dir or the repo root. */
    private fun readRepoFile(relative: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: error("user.dir unset"))
        while (dir != null) {
            val f = java.io.File(dir, relative)
            if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw java.io.FileNotFoundException("$relative not found from user.dir=${System.getProperty("user.dir")}")
    }
}
