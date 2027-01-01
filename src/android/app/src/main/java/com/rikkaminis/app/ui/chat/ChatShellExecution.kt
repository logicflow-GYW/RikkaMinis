package com.rikkaminis.app.ui.chat

import android.content.Context
import com.rikkaminis.app.agent.shell.BashismDetector
import com.rikkaminis.app.agent.shell.BashismReminder
import com.rikkaminis.app.agent.shell.OnDemandBash
import com.rikkaminis.app.data.AgentRuntimeLimitsPrefs
import com.rikkaminis.app.terminal.MinisOpenUrlBroker
import com.rikkaminis.app.terminal.MinisUrlMarker
import com.rikkaminis.app.sandbox.DisplayLineBuffer
import com.rikkaminis.app.sandbox.ExecutionCoordinator
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * FE-5 route B: the shell_execute engine extracted from
 * ChatViewModel.executeShellCommand.
 *
 * The engine is a pure function of (argsJson, session id, bash context) —
 * the ONLY impure dependencies are parameterized:
 *  - [onBlockUpdate] — the live tool-block content updates (countdown /
 *    streamed lines) that used to mutate toolBlocks + call
 *    updateAssistantMessage directly. NON-suspend (the coordinator's
 *    lineCallback is a plain (String) -> Unit); the ViewModel wires it to a
 *    viewModelScope.launch(Dispatchers.Main) hop exactly like the original
 *    inline closure did. The engine only decides WHAT to show.
 *  - [ExecutionCoordinator] stays a direct call (sandbox domain).
 *
 * T7 budget plumbing (t7ConsumeAndTrace / t7ResourceAcquire / release)
 * stays in the ChatViewModel wrapper — it is run-scoped trace state, not
 * shell semantics.
 */

/** A status alone cannot distinguish a missing interpreter from a script exit. */
internal const val BASH_MISSING_SENTINEL = 119

/** Wrap a script to run under bash via a guest-side self-written temp file
 *  (base64, single line, self-cleaning), guarding on `command -v bash` so a
 *  vanished bash is detected precisely for inline self-heal.
 *
 *  The whole wrapper runs inside a SUBSHELL `( … )`. This is load-bearing on
 *  Android: PersistentShell drives commands as `{cmd}; echo …_EXIT_$?…` and
 *  reads the exit code from that marker line. A bare `|| exit 119` would exit
 *  the persistent shell process itself BEFORE the marker echo runs, so no
 *  marker is emitted and PersistentShell.parseExitCode falls back to -1 —
 *  the M5 self-heal sentinel check (== 119 / 30464) then never matches and a
 *  vanished bash is never re-installed. Wrapping in a subshell makes
 *  `exit 119` leave only the subshell, so `$?` = 119 reaches the marker. */
internal fun wrapForBash(script: String, missingMarker: String): String {
    // [T-heredoc-trailing-newline] A heredoc that ends the decoded file with
    // no trailing newline fails with "unexpected end of file". Guarantee one.
    val normalized = if (script.endsWith("\n")) script else script + "\n"
    val b64 = android.util.Base64.encodeToString(
        normalized.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP)
    return "( command -v bash >/dev/null 2>&1 || { echo '$missingMarker'; exit $BASH_MISSING_SENTINEL; }; " +
        "printf %s '$b64' | base64 -d > /tmp/.minis-exec-\$\$.sh && " +
        "bash /tmp/.minis-exec-\$\$.sh; rc=\$?; rm -f /tmp/.minis-exec-\$\$.sh; exit \$rc )"
}

/** Only the pre-script guard emits this per-invocation marker. Do not replay
 * ambiguous outcomes, including truncated output or a real script exit 119. */
internal fun isBashMissingOutput(output: String, marker: String): Boolean {
    val lines = output.trim().lines()
    if (lines.firstOrNull()?.trim() != marker) return false
    // ExecutionCoordinator adds one exit-code trailer to non-zero results;
    // the shell's missing-interpreter guard is exit 119, not a script exit.
    return lines.drop(1).all { line ->
        line.isBlank() || BASH_EXIT_TRAILER.matches(line.trim())
    }
}

private val BASH_EXIT_TRAILER = Regex("""\(exit code: \d+\)""")

internal suspend fun runWithBashRecovery(
    missingMarker: String?,
    first: ExecutionCoordinator.CommandResult,
    retry: suspend () -> ExecutionCoordinator.CommandResult,
    restoreBash: suspend () -> Boolean,
): ExecutionCoordinator.CommandResult {
    if (missingMarker == null || !first.outcomeKnown || first.truncated ||
        (first.exitCode != BASH_MISSING_SENTINEL && first.exitCode != (BASH_MISSING_SENTINEL shl 8)) ||
        !isBashMissingOutput(first.output, missingMarker)
    ) return first
    val result = if (restoreBash()) retry() else first
    return if (isBashMissingOutput(result.output, missingMarker)) {
        result.copy(output = "Bash unavailable; script not started")
    } else result
}

/**
 * [fix/tuning-shell-timeout] Model-facing per-call timeout ceiling, seconds.
 * Unchanged from the pre-panel behaviour and still what the tool schema
 * documents ("default: 900").
 */
internal const val MAX_TOOL_TIMEOUT_SEC = 900

/**
 * [fix/tuning-shell-timeout] Resolve the effective shell-command timeout.
 *
 *  - a call that carries its own `timeout` keeps the long-standing
 *    model-facing cap ([MAX_TOOL_TIMEOUT_SEC]) — unchanged;
 *  - a call that omits it falls back to the user-tunable default
 *    (Settings → Agent Runtime → Runtime Limits, 60..1800 s).
 *
 * Before this fix the knob fed only `PersistentShell.executeCommand`'s
 * default parameter, which no caller ever relies on (ExecutionCoordinator
 * always passes an explicit timeout), so the setting was inert end to end.
 * Top-level + default-arg prefs read so the JVM unit tests can pin both
 * branches without an Android context.
 */
internal fun resolveShellTimeoutSec(
    hasExplicit: Boolean,
    explicitSec: Int,
    defaultSec: Int = AgentRuntimeLimitsPrefs.shellTimeoutSec(),
): Int = if (hasExplicit) {
    explicitSec.coerceIn(1, MAX_TOOL_TIMEOUT_SEC)
} else {
    defaultSec
}

/**
 * The shell_execute engine. See the file-level KDoc for the parameterization
 * contract. [onBlockUpdate] receives the raw display content the block
 * should show (streamed + trimmed lines); the caller owns mutating
 * toolBlocks + repainting.
 *
 * [onProgressUpdate] is a SEPARATE channel for second-scale progress
 * (delay countdown). It must never be routed into the message content —
 * per-second content rewrites invalidate the whole message item at LazyColumn
 * granularity and re-layout the full block (the 09-07 render-churn incident:
 * 1Hz firstItem re-compose + native-heap climb). Progress belongs to the
 * tool pill, not the message body. Default no-op keeps legacy callers valid.
 */
internal suspend fun executeShellCommandEngine(
    argsJson: String,
    dispatchSessionId: String,
    context: Context,
    toolKey: String,
    onBlockUpdate: (displayContent: String) -> Unit,
    onProgressUpdate: (displayContent: String) -> Unit = {},
    dispatchRunId: String? = null,
): ToolResultShell {
    val args = JSONObject(argsJson)
    var command = args.optString("command", "")
    // [fix/tuning-shell-timeout] Explicit per-call timeout keeps its 900 s
    // cap; omitted timeouts use the user-tunable default (Runtime Limits).
    // `optInt(..., MAX_TOOL_TIMEOUT_SEC)` keeps the old fallback for
    // malformed values ("timeout": "abc" → 900, same as before).
    val timeoutSec = resolveShellTimeoutSec(
        hasExplicit = args.has("timeout"),
        explicitSec = args.optInt("timeout", MAX_TOOL_TIMEOUT_SEC),
    )
    val delaySec = args.optInt("delay", 0).coerceAtLeast(0)
    val toolTitle = args.optString("tool_title", "shell_execute")

    if (command.isBlank()) {
        return ToolResultShell.error("'command' is required", toolTitle)
    }

    // [T-android-overlay-finalize item 1] Removed the
    // shell-specific status hack ("shell: $toolTitle"). Since the
    // dispatch loop (~5003) now surfaces `tool_title` in the overlay
    // label uniformly via SessionActivityTracker.updateToolStatus(
    // status, toolName, isRunning, toolTitle), the per-tool override
    // produced redundant "shell / shell: <title>" rows. Lifecycle
    // status ("Running: shell_execute") set by the dispatch loop is
    // sufficient.

    // Delay execution: block the agent flow without occupying the shell,
    // allowing other concurrent tasks to use it during the wait period.
    // [render-churn-1] The countdown is PROGRESS, not content: it goes to
    // the tool-pill channel ([onProgressUpdate]) so the message body never
    // churns at 1Hz. The trailing onProgressUpdate("") clears the pill
    // badge; the message block itself is never touched by the countdown.
    if (delaySec > 0) {
        try {
            for (remaining in delaySec downTo 1) {
                val mm = remaining / 60
                val ss = remaining % 60
                val countdown = if (mm > 0) String.format("%d:%02d", mm, ss) else "${ss}s"
                onProgressUpdate("⏳ Waiting $countdown before executing...")
                kotlinx.coroutines.delay(1000)
            }
        } finally {
            // [audit-0917] Clear the pill badge in a finally: the countdown
            // delay throws CancellationException on user cancel, which used to
            // skip the trailing clear and leave "⏳ Waiting 0:07…" stuck on the
            // tool pill of an already-cancelled run.
            onProgressUpdate("")
        }
    }

    // [T-bash-on-demand] Detect busybox-ash-incompatible bash syntax and,
    // if found, transparently install + switch to bash. Install time is
    // NOT charged against the command timeout (OnDemandBash has its own
    // budget). `command` is rewritten to the bash-wrapped form on the S/E
    // path; `bashReminder` is attached if we fall back to sh. Only this
    // agent path runs here; the in-app terminal is untouched.
    BashismDetector.ensureLoaded(context)
    val bashism = BashismDetector.detect(command)
    var bashReminder: String? = null
    var missingMarker: String? = null
    if (bashism.needsBash) {
        val executor = OnDemandBash.Executor { c, t ->
            ExecutionCoordinator.execute(sessionId = dispatchSessionId, command = c, timeout = t).exitCode
        }
        when (val outcome = OnDemandBash.ensureBash(context, executor)) {
            is OnDemandBash.Outcome.Available -> {
                if (bashism.mustSwitchInterpreter) {
                    // §3.2 M3: self-write the script in the guest (base64,
                    // single line, self-cleaning) and run it under bash.
                    missingMarker = "MINIS_BASH_MISSING_${java.util.UUID.randomUUID()}"
                    command = wrapForBash(command, missingMarker)
                }
                // T1-only (script invokes bash itself) → run as-is under sh.
            }
            is OnDemandBash.Outcome.Unavailable ->
                bashReminder = BashismReminder.build(bashism.hits, outcome.reason)
        }
    }

    // [audit-0917] Hoisted so the bash self-heal re-run below reuses the SAME
    // line callback. The retry used to call ExecutionCoordinator.execute with
    // no lineCallback, so the UI block never received the retry's streamed
    // output and the displayed content diverged from the final result.
    val shellLineCallback: (String, Boolean) -> Unit = lc@{ rawLine, isPartial ->
        if (missingMarker != null && rawLine.trim() == missingMarker) return@lc
        // Strip any OSC MinisOpenURL markers emitted by
        // /usr/local/bin/minis-open and forward the captured
        // URLs to the broker so the chat screen can present the
        // in-app preview. Lines that were *entirely* a marker
        // (nothing visible afterwards) are dropped so the tool
        // output doesn't grow blank rows.
        val (cleanedLine, capturedUrls) = MinisUrlMarker.extract(rawLine)
        for (raw in capturedUrls) MinisOpenUrlBroker.offer(raw)
        if (cleanedLine.isEmpty() && rawLine.isNotEmpty()) return@lc

        // Streaming display: accumulate into this tool's window and
        // push the trimmed last-50-lines each time. `isPartial` marks an
        // unterminated read-chunk tail — it overwrites the previous
        // fragment instead of starting a new line.
        streamedLinesForDisplay(rawLine, toolKey, isPartial)?.let { onBlockUpdate(it) }
    }

    command = commandWithAgentRun(command, dispatchRunId)
    var result = ExecutionCoordinator.execute(
        sessionId = dispatchSessionId,
        command = command,
        timeout = timeoutSec * 1000L,
        lineCallback = shellLineCallback,
        agentRunId = dispatchRunId,
    )
    result = runWithBashRecovery(missingMarker, result, retry = {
        ExecutionCoordinator.execute(
            sessionId = dispatchSessionId,
            command = command,
            timeout = timeoutSec * 1000L,
            lineCallback = shellLineCallback,
            agentRunId = dispatchRunId,
        )
    }) {
        OnDemandBash.markDisappeared()
        val executor = OnDemandBash.Executor { c, t ->
            ExecutionCoordinator.execute(sessionId = dispatchSessionId, command = c, timeout = t).exitCode
        }
        OnDemandBash.ensureBash(context, executor) is OnDemandBash.Outcome.Available
    }

    // Also scrub markers from the aggregated one-shot output and
    // broker any URLs that only appeared there (defensive — handles
    // executors that don't fire lineCallback for every line).
    val (cleanedOutput, oneShotUrls) = MinisUrlMarker.extract(result.output)
    for (raw in oneShotUrls) MinisOpenUrlBroker.offer(raw)
    val output = if (cleanedOutput.isBlank()) "(no output)" else cleanedOutput
    val exitInfo = if (result.exitCode != 0) " (exit code ${result.exitCode})" else ""
    // Exit code 124 is the BusyBox/GNU timeout-utility convention for
    // a command that exceeded its budget. PersistentShell returns this
    // when its `withTimeoutOrNull(timeout)` wrapper fires.
    val timedOut = result.exitCode == 124

    // Redact env-var values that leaked into the captured output
    // before the model sees them. No-op when Privacy Mode is OFF.
    // Done after exitInfo is appended so the suffix can't accidentally
    // contain a secret that escaped masking. The user-visible streamed
    // content (onBlockUpdate above) is intentionally left unmasked.
    val finalOutput = "$output$exitInfo"
    val (redactedOut, redactHits) = com.rikkaminis.app.data.EnvVarRedactor.redactIfEnabled(finalOutput)
    if (redactHits > 0) {
        android.util.Log.i("EnvVarRedact", "shell_execute: masked $redactHits env-var value(s) in tool result")
    }

    // [T-bash-on-demand] M5 self-heal: bash disappeared (user apk del'd)
    // → re-probe next time.
    if (result.exitCode == 127 && bashism.mustSwitchInterpreter) {
        OnDemandBash.markDisappeared()
    }
    // §4.2: append the bashism reminder when we fell back to sh and the
    // command failed OR any silent-class rule was hit (S-class exit-0
    // exception, default-on).
    val withReminder = bashReminder?.let { rem ->
        if (result.exitCode != 0 || bashism.hasSilent) "$redactedOut\n\n$rem" else redactedOut
    } ?: redactedOut

    return ToolResultShell(
        output = withReminder,
        success = result.exitCode == 0,
        toolTitle = toolTitle,
        timedOut = timedOut,
        // [deep-audit-1018 ISSUE-03] stamp from the coordinator verdict, so a
        // withheld replay reaches the trace layer as an unknown outcome.
        outcomeKnown = result.outcomeKnown,
        privacyRedacted = redactHits > 0 || (result.truncated && com.rikkaminis.app.data.EnvVarPrivacyStore.isEnabled),
    )
}

/** Engine result — mapped to ToolExecutionResult by the VM wrapper. */
internal data class ToolResultShell(
    val output: String,
    val success: Boolean,
    val toolTitle: String,
    val timedOut: Boolean,
    /**
     * [deep-audit-1018 ISSUE-03] Mirrors [com.rikkaminis.app.sandbox.ExecutionCoordinator.CommandResult.outcomeKnown]:
     * false means "the command may have run but its result is not trustworthy"
     * (the retry policy withheld a replay). Defaults to true for the
     * construction sites that are known-outcome by construction (syntax errors,
     * rejected input), so the field can never be silently dropped on a new path.
     */
    val outcomeKnown: Boolean = true,
    val privacyRedacted: Boolean = false,
) {
    companion object {
        fun error(message: String, toolTitle: String) =
            ToolResultShell("Error: $message", false, toolTitle, timedOut = false)
    }
}

/**
 * [deep-audit-1018 ISSUE-03] The single mapping from the shell engine's result
 * to the tool-dispatch result. Living here (not inlined at the VM call site)
 * keeps the outcomeKnown hop in one place: the field has to survive four
 * layers (coordinator CommandResult -> ToolResultShell -> ToolExecutionResult ->
 * AgentRunEvent.ToolFinished.resultKnown), and an inlined construction is
 * exactly where a later field addition silently drops it.
 */
internal fun ToolResultShell.toToolExecutionResult(): com.rikkaminis.app.tools.ToolExecutionResult =
    com.rikkaminis.app.tools.ToolExecutionResult(
        output = output,
        success = success,
        toolTitle = toolTitle,
        timedOut = timedOut,
        outcomeKnown = outcomeKnown,
        privacyRedacted = privacyRedacted,
    )

/**
 * The streamed-line accumulator the original inline closure owned as
 * `toolBlocks[idx].content`. The engine keeps its own window so the
 * parameterized [onBlockUpdate] contract stays "here is the display text".
 */
private val displayLineBuffers = java.util.concurrent.ConcurrentHashMap<String, DisplayLineBuffer>()

/**
 * Feed one streamed line into [toolKey]'s display window and return the
 * trimmed last-50-lines text.
 *
 * [isPartial] marks an unterminated tail of the current read chunk: it
 * REPLACES the previous fragment instead of appending a new line, so a chunk
 * boundary landing mid-line no longer injects a phantom line break (the
 * fragment is superseded by its completed form on the next chunk). See
 * [splitDisplayLines] / [DisplayLineBuffer].
 */
internal fun streamedLinesForDisplay(
    rawLine: String,
    toolKey: String = "default",
    isPartial: Boolean = false,
): String? {
    val (cleanedLine, _) = MinisUrlMarker.extract(rawLine)
    if (cleanedLine.isEmpty() && rawLine.isNotEmpty()) return null
    val buf = displayLineBuffers.computeIfAbsent(toolKey) { DisplayLineBuffer() }
    if (isPartial) buf.onPartialLine(cleanedLine) else buf.onCompleteLine(cleanedLine)
    return buf.render()
}

internal fun resetDisplayBuffer(toolKey: String = "default") {
    displayLineBuffers.remove(toolKey)
}

/** Stamp every command, including a command without an agent run, to prevent stale shell identity. */
internal fun commandWithAgentRun(command: String, runId: String?): String {
    require(runId == null || Regex("[A-Za-z0-9-]{1,128}").matches(runId))
    val assignment = if (runId == null) "unset MINIS_AGENT_RUN_ID" else
        "export MINIS_AGENT_RUN_ID='$runId'"
    return "$assignment\n$command"
}
