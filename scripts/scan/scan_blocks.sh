#!/bin/sh
# scan_blocks.sh — DATA FILE for scripts/scan/scan_parallel.py. Do not run directly.
#
# 119 static checks, one block per check. Each block is a self-contained shell
# snippet whose verdict is carried by the RC variable: RC stays 0 on success and
# is set to 1 by the block's failure branch (a block may have several sub-checks;
# any RC=1 makes the whole block red). The runner executes each block in its own
# `sh -c` with cwd = repo root and ROOT exported, so blocks must not rely on
# variables or side effects produced by another block.
#
# Edit here to add/reorder checks; scripts/scan/scan.sh is only a driver.

# --- 1. Four-way sync check ---
echo "━━━ [1/122] Four-way sync check ━━━"
if python3 scripts/scan/four_way_sync_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 2. i18n consistency ---
#   - Orphan keys (in code but not in any values/strings*.xml) = HARD FAIL
#   - Missing translations = WARNING only (known legacy from upstream)
#   Strings may be split across several files per res folder:
#   values/strings_db_guard.xml keeps the database-downgrade guidance strings
#   out of the shared strings.xml, so the default set is the UNION over
#   strings*.xml. Reading strings.xml alone reports those keys as orphans and
#   fails the build for resources that exist.
echo "━━━ [2/122] i18n consistency check ━━━"
python3 -c "
import re, os, sys
root = '$ROOT'
res_dir = os.path.join(root, 'src/android/app/src/main/res')
def defined_in(folder):
    keys = set()
    if not os.path.isdir(folder): return keys
    for fn in sorted(os.listdir(folder)):
        if not (fn.startswith('strings') and fn.endswith('.xml')): continue
        with open(os.path.join(folder, fn)) as f:
            keys.update(re.findall(r'name=\"([a-z0-9_]+)\"', f.read()))
    return keys
defined = defined_in(os.path.join(res_dir, 'values'))
if not defined:
    print('❌ no strings*.xml found under ' + os.path.join(res_dir, 'values'))
    sys.exit(1)
code_keys = set()
src_dir = os.path.join(root, 'src/android/app/src/main')
for dirpath, _, fns in os.walk(src_dir):
    for fn in fns:
        if not fn.endswith('.kt'): continue
        with open(os.path.join(dirpath, fn)) as f:
            code_keys.update(re.findall(r'R\.string\.([a-z0-9_]+)', f.read()))
orphans = code_keys - defined
if orphans:
    print(f'❌ Orphan keys: {sorted(orphans)}')
    sys.exit(1)
else:
    print(f'✅ No orphan keys ({len(code_keys)} refs, {len(defined)} defs)')
    # Missing translations: warning only
    for loc in sorted(d for d in os.listdir(res_dir) if d.startswith('values-') and d != 'values'):
        loc_keys = defined_in(os.path.join(res_dir, loc))
        if not loc_keys: continue
        missing = (defined - loc_keys) & code_keys
        if missing:
            print(f'  ⚠️  {loc}: {len(missing)} active keys untranslated')
    sys.exit(0)
"
if [ $? -eq 1 ]; then
    RC=1
    FAIL=$((FAIL + 1))
else
    PASS=$((PASS + 1))
fi
echo ""

# --- 3. Bare valueOf check (persisted enum safety) ---
echo "━━━ [3/122] Enum parse safety check ━━━"
# Format misuse is a runtime crash, not a lint/enum error. Keep its existing
# scanner in the ALWAYS-RUN phase: test_real_repo alone is skipped on code-only pushes.
if python3 scripts/scan/enum_parse_safety_check.py "$ROOT" && python3 scripts/scan/string_format_args_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 4. Provider process-boundary guard (TF-E) ---
# Mechanical constraint: the app process must never call a provider network
# entry point directly — only :modelservice (ModelExecutionService) owns them.
echo "━━━ [4/122] Provider process-boundary guard ━━━"
if python3 scripts/scan/provider_boundary_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 5. Agent trace replay eval (golden assertions on schema 2.0 JSONL) ---
# Replays recorded/synthetic agent traces against golden expectations:
# tool sequence, terminal state, forbidden tools, all-succeed. Closes the
# loop on AgentTraceRecorder output (produce → consume). Inline selftest
# goldens keep the evaluator itself honest in CI; device traces can be added
# later under tests/traces/golden/ referencing real .jsonl files.
echo "━━━ [5/122] Agent trace replay eval ━━━"
if python3 scripts/scan/trace_eval_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 6. Legacy flat-chat pipeline guard (no new references to the dead path) ---
#   AGGREGATE_MESSAGE_ITEMS = true makes the pre-aggregate pipeline runtime-dead
#   but it is kept as the Stage-E fallback. Referencing it from a live file is
#   how the 2026-09-13 cold-open prewarm incident happened: the source list was
#   always empty and nothing ever failed, logged or warned. New references are a
#   build failure unless the file is allow-listed or justifies it inline with
#   `legacy-ok: <reason>`.
echo "━━━ [6/122] Legacy pipeline guard ━━━"
if python3 scripts/scan/legacy_pipeline_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 7. Native crash-report field host test (no NDK needed) ---
#   crash_report_fields.h backs the native crash handler's death-state capture
#   (RssAnon/RssFile/RssShmem/VmSize/MemAvailable/mapping count). The handler
#   only runs on Android after a real fatal signal, so without this the parsing
#   would ship unverified — the same header source is compiled by the host
#   compiler and asserted against fixture /proc text. Skipped (not failed) on
#   machines without a host C++ compiler.
echo "━━━ [7/122] Native crash-field host test ━━━"
if sh "$ROOT/scripts/native/crash_fields_host_test.sh" > /tmp/minis_crash_fields_host_test.log 2>&1; then
    tail -n 2 /tmp/minis_crash_fields_host_test.log
    PASS=$((PASS + 1))
    echo ""
elif command -v g++ >/dev/null 2>&1 || command -v clang++ >/dev/null 2>&1; then
    cat /tmp/minis_crash_fields_host_test.log
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
else
    echo "⚠ no host C++ compiler (g++/clang++) — skipped"
    PASS=$((PASS + 1))
    echo ""
fi

# --- 8. Debug-code release boundary (source mode) ---
#   debug/ lives in src/main; release hygiene depends on R8 DCE +
#   BuildConfig.DEBUG guards at every call site. A NEW debug-package call site
#   outside the audited allow-list is the silent path by which debug code
#   (token-free loopback JSON-RPC on 127.0.0.1:5321) reaches release. The apk
#   mode (below, in build-apk.yml) verifies the artifact itself.
echo "━━━ [8/122] Debug-code release boundary (source) ━━━"
if python3 scripts/scan/debug_leak_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 9. Room migration chain (schema integrity) ---
#   Chain completeness for the hand-written Room migrations: a version gap, a
#   non-contiguous step, or a migration DECLARED in the builder but never
#   wired. The last one compiles and runs — it just never executes, so a
#   fresh install and an upgraded install end up with different schemas and
#   nothing fails until a user hits the missing column.
echo "━━━ [9/122] Room migration chain ━━━"
if python3 scripts/scan/room_migration_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 10. Process-logging coverage (TF full-coverage) ---
#   Every android:process declaration must have an explicit AppLogger.init
#   decision (wire init in that process's Application branch, or justify with
#   `logging-ok:`). The 2026-09-18 incident: :modelservice never ran init, so
#   the LLM-request process logged zero lines — 9 provider 400s, no trace.
echo "━━━ [10/122] Process-logging coverage ━━━"
if python3 scripts/scan/process_logging_gate.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 11. AlarmClock EXTRA_DAYS container type (silent-failure guard) ---
#   EXTRA_DAYS is specified as ArrayList<Integer>; the framework reads it with
#   ArrayList.class.cast(), swallows the ClassCastException and returns null --
#   so an int[] (or Kotlin's listOf()) makes a repeating alarm silently replay
#   as a one-shot. No crash, no failing test, no user-visible log. The repo has
#   two ACTION_SET_ALARM writers and they drifted apart once already.
echo "━━━ [11/122] AlarmClock EXTRA_DAYS container type ━━━"
if python3 scripts/scan/extra_days_container_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 12. Stale-closure guard (long-lived effect reads a plain parameter) ---
#   produceState/LaunchedEffect keys ARE remember() keys: when a key does not
#   change the producer closure is NOT rebuilt and keeps its captured values,
#   and `snapshotFlow { plainParam }` observes nothing so it emits exactly
#   once. The 2026-09-20 incident: FIX-4 dropped `content` from a produceState
#   key to fix a broken throttle — the throttle started working and the live
#   streaming text froze at the first composed frame (user saw the first two
#   characters of an answer until they re-entered the session). Nothing
#   crashed, no test failed. Fix is always `rememberUpdatedState`.
echo "━━━ [12/122] Stale-closure guard ━━━"
if python3 scripts/scan/stale_closure_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 13. IME-inset guard (text field hosted by a bare Scaffold) ---
#   Edge-to-edge + adjustResize: the window is NOT resized for the keyboard, so
#   Compose must consume WindowInsets.ime itself. A bare Scaffold consumes
#   systemBars ONLY (Scaffold.kt:293) — a text field under it has nothing
#   shrinking it above the IME, and BasicTextField's own "scroll caret into
#   view" parks the caret behind the keyboard. Silent: no crash, no failing
#   test, no log. User-reported 2026-09-20 (skill + memory editors) after the
#   same family had been patched piecemeal 4+ times (BrowserSettingsSheet /
#   MCPIntegrations GH#44 / EnvironmentVariables / SettingsComponents T183).
echo "━━━ [13/122] IME-inset guard ━━━"
if python3 scripts/scan/ime_inset_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 14. Stream-flow dispatch guard (blocking cold flow on the collector) ---
#   A callbackFlow/channelFlow body runs in the COLLECTOR's context. The
#   provider stream bodies block (call.execute() then reader.readLine()), so
#   without a flowOn the producer owns the collector thread and starves every
#   timer scheduled on it — including the flow's OWN watchdogs. Invisible while
#   the collector was a thread pool; 01cfcc0e (TF-D) moved it into the
#   :modelservice worker's `runBlocking`, which has no dispatcher, so the TTFB
#   watchdog, the first-data watchdog AND the worker's outer timeout all became
#   unreachable at once. 2026-09-20: a 1.6MB request sat 272s with no byte back.
#   No test can catch this (it would have to wait 30 real minutes), so it has
#   to be a static judgement.
echo "━━━ [14/122] Stream-flow dispatch guard ━━━"
if python3 scripts/scan/stream_flow_dispatch_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 15. Prefs change-listener holder guard (WeakHashMap collection) ---
#   AOSP SharedPreferencesImpl keeps listeners in a WeakHashMap whose value is a
#   sentinel that does NOT reference the key. A listener passed as a bare lambda
#   argument therefore has no strong reference: the GC collects it and the
#   callback silently stops firing, never re-registered. F-134: this was live in
#   ConfigBuiltins, so `minis-config set runtime.shellOutputKb 512` returned
#   ok:true while every reader kept serving the primed default (128 KB) until
#   process restart. Unobservable at runtime (no exception, no log), so it has
#   to be a static judgement.
echo "━━━ [15/122] Prefs listener holder guard ━━━"
if python3 scripts/scan/prefs_listener_holder_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 16. Cross-process boundary completeness ---
#   Models cross into the :modelservice worker as a named-key bundle. A field
#   added to the model but never written by the dispatcher silently falls back
#   to its default inside the worker -- no exception, no log, wrong behaviour.
#   Repeat offender. Live example (P0, 2026-09-22): LLMModel.maxOutputTokens was
#   never written, so the worker clamped 96.3% of real requests to 16384.
#   Sibling guard four_way_sync_check.py covers Model<->Entity<->snapshot for
#   ProviderInstance/ModelGroup only; it does not cover this IPC hop, nor
#   LLMModel. Any new boundary model must be registered in BOUNDARY_MODELS.
echo "━━━ [16/122] Cross-process boundary completeness ━━━"
if python3 scripts/scan/xproc_boundary_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 17. Thinking-level wiring ---
#   [T-thinking-effective-level] The picker takes `current` (drives the
#   highlight) and `requested` (drives the orange up-arrow). Both are
#   ThinkingLevel, so swapping them compiles, passes every pure-rule unit test,
#   and silently deletes the cue — on 2026-09-22 the branch's own fix did
#   exactly that (`requested` was wired to the effective flow, so isCappedBy
#   compared the level against itself: 15 of 64 (ceiling, choice) combinations
#   showed the cue before, 0 after). A @Composable call site cannot be unit
#   tested in the sandbox, so this gate reads the call site as text and checks
#   the argument's PROVENANCE (following local `val` bindings, so a rename
#   cannot defeat it).
echo "━━━ [17/122] Thinking-level wiring guard ━━━"
if python3 scripts/scan/thinking_wiring_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 18. Liveness static guard (probe census integrity) ---
#   `liveness_audit.py --strict` needs a real log window, so CI can never run
#   it. This gate enforces the log-free half: (A) every public AppLogger log
#   method is enumerated by the census — a missed method makes every probe
#   through it invisible BY CONSTRUCTION (2026-09-22: `fun debug` was missed);
#   (B) every RARE registry entry still resolves to a live declaration — an
#   entry whose probe was deleted is a dead ruler holding a permission slip
#   (2026-09-22: buildFlatChatItems.ledgerReseed); (C) census call-site counts
#   match raw counts (regex-drift guard; the D4 `[dwiev]` shape hid 47.6%).
echo "━━━ [18/122] Liveness static guard ━━━"
if python3 scripts/scan/liveness_static_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 19. Log URL redaction guard (a secret must not reach an output surface) ---
#   Added 2026-09-26 after the absorb pack shipped a trace listener logging the
#   whole request URL (`?key=` providers). Every existing gate was green because
#   they check SHAPES (keys, mappings, compiles) and this is a WIRING question:
#   can a credential reach an output through this new line? The gate flags whole
#   URL interpolation inside log calls within the credential-bearing subtrees and
#   keeps an audited allow-list (`--seed` regenerates it).
echo "━━━ [19/122] Log URL redaction guard ━━━"
if python3 scripts/scan/log_url_redaction_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 20. Discarded-return guard (a call whose value MUST be consumed) ---
#   Added 2026-09-26 after a TTFB observer called an immutable-by-copy recorder in
#   statement position: it compiled, logged, and recorded nothing, so a budget
#   silently stayed at its 30 s default. Watchlist-driven, so extending it is the
#   maintenance path when another value-returning recorder is discovered.
echo "━━━ [20/122] Discarded-return guard ━━━"
if python3 scripts/scan/discarded_return_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 21. Claim/release ownership guard ---
#   2026-10-12 14:40 field regression: a predecessor turn's teardown landed
#   after the new turn's `_isStreaming = true` but before the new claim's
#   marker was published, passed the stale-job gate, and cleared the live
#   turn's flag. Third generation of the family (09-06 unconditional clear ->
#   "fixed one side" retry paths -> 10-12 publication window).
#   Check A: ungated release with a gated sibling; Check B: claim flips before
#   the release gate's marker is published. Verified exact on history: the
#   pre-fix tree trips B at all 7 claim sites, the post-fix tree at none.
#   Audited-safe families carry an ALLOWED entry with its rationale; new
#   ungated writes get `release-ok:` / `claim-ok:` or a re-audit.
echo "━━━ [21/122] Claim/release ownership guard ━━━"
if python3 scripts/scan/claim_release_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 22. Loop counter reset guard (comment semantics vs execution position) ---
#   Added 2026-10-15 (audit2 BUG-01). The agent loop's three continuation
#   counters were reset ~640 lines ABOVE the `if (toolCalls.isEmpty())` branch,
#   at a spot every turn passes through, while their comments claimed
#   "a tool-call turn clears …". Result: the length-wall, deterministic-empty
#   and EOF-stub guards were all dead (each counter pinned to 0 before it could
#   reach its limit); only maxTurns bounded the loop. Every existing gate
#   checks shapes or wiring — this is a SEMANTICS-vs-EXECUTION-POSITION check,
#   which is why nothing caught it. Criterion is mechanical: a numeric
#   `loopState.<name> = 0` whose comment block claims tool-call semantics must
#   sit inside the brace span of a `toolCalls` positive guard.
echo "━━━ [22/122] Loop counter reset guard ━━━"
if python3 scripts/scan/loop_counter_reset_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 23. Budget-stop break guard (which loop does the break exit?) ---
#   Added 2026-10-15 (audit3 F-02). The agent loop's two execution-budget
#   gates (deadline / provider_attempt_limit) live inside the turn body's
#   retry `while`; their bare `break` left only that retry loop, so the turn
#   fell through to the success tail — route Success recorded for the member
#   whose attempt budget had just refused it, an empty ASSISTANT entry
#   appended to agentHistory, and the remaining turns burned against a
#   reducer already parked in FINALIZING. Sibling of gate 22: that one checks
#   a statement's execution position against its comment, this one checks a
#   `break` target against the branch's declared intent (t7BudgetStopReason).
#   Criterion: a `break` that follows a `t7BudgetStopReason = "<string>"`
#   assignment inside the same brace block, and is enclosed by >= 2 loops,
#   must carry the outermost loop's label (`break@turnLoop`).
echo "━━━ [23/122] Budget-stop break guard ━━━"
if python3 scripts/scan/budget_stop_break_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 24. KaTeX JS-bridge arity guard (HTML call site vs Kotlin host) ---
#   Added 2026-10-15 (deep-audit BUG-05). `assets/katex/katex-render.html`
#   calls `AndroidBridge.onRendered(w, h, error, token)` (four arguments) and
#   Chromium resolves @JavascriptInterface members by name AND arity and the
#   `KaTeXView.kt` host declared only a three-argument overload, so the call
#   died as "Method not found" *inside the page*: the callback threw out of
#   its requestAnimationFrame, `renderedBitmap` stayed null for the life of
#   the row and every uncached display formula kept its WebView alive. The
#   sibling host (`KatexWebViewPool`) had been updated in the same commit --
#   one side of a two-sided contract. Criterion: for each
#   `<iface>.<method>(...)` call site under assets/**/*.html, every Kotlin
#   file that registers that interface name must declare a matching arity.
#   Checked per file, because a union across hosts is exactly what hides this
#   bug shape.
echo "━━━ [24/122] KaTeX bridge arity guard ━━━"
if python3 scripts/scan/katex_bridge_arity_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

echo "━━━ [25/122] Gemini base version guard ━━━"
if python3 scripts/scan/gemini_base_version_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 25. Read-only-mount write guard (call-site coverage) ---
#   Added 2026-10-16 (deep-audit FIX-C 2b). `isLinuxPathUnderReadOnlyMount` is
#   the contract every host-file write site must consult; T219 wired it into
#   `tools/FileWriteTool`/`FileEditTool` only, so `minis-model-use --output`
#   (shapeRawPassthrough / writeRunOutput) wrote into read-only mounts while the
#   same path refused through `file_write`. Criterion: a function that takes a
#   caller-supplied path parameter and writes a host file must call the guard —
#   unless its file is exempt WITH evidence, and rotted evidence fails loudly.
echo "━━━ [26/122] Read-only-mount write guard ━━━"
if python3 scripts/scan/readonly_mount_write_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 25. Execution-gate guard (heavy-permit rollback / interruptible waits) ---
#   Added 2026-10-16 (deep-audit-1016 FIX-D). Three properties of
#   ExecutionCoordinator's two shell semaphores that no compiler or unit test
#   can see: (4b) every blocking `tryAcquire` must be routed through
#   `runInterruptible(Dispatchers.IO)`, otherwise a cancelled coroutine parks in
#   the wait for the whole timeout and the shell stays reserved; (4a) the
#   global-slot acquire is the only statement that can throw between taking the
#   heavy permit and the `try` that releases it, so it must hand that permit
#   back before rethrowing; (4c) the post-recycle GC loop must be deferred off
#   the main thread instead of running inline. Criterion: exactly two
#   `tryAcquire(` in the file (one per interruptible wrapper), each wrapper body
#   containing `runInterruptible(`, the rollback helper containing
#   catch+release+throw, the dispatch wrapper containing the main-thread check,
#   and the calibrated `Thread.sleep(120)` settle still in place. Losing an
#   anchor FAILS loudly rather than passing silently.
echo "━━━ [27/122] Execution-gate guard ━━━"
if python3 scripts/scan/exec_gate_release_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 25. Scheduled-task store release guard (deep-audit-1016 B-7c) ---
#   Every function in ScheduledTasksStore.kt that drops tasks from the
#   persisted document must notify ScheduledTaskRunner, from OUTSIDE the store
#   lock. Missing call = the deleted task keeps the in-process single-flight
#   lock until the reaper fires (~30 min); a call nested inside the store lock
#   inverts the lock order against the runner's checkMutex and deadlocks.
echo "━━━ [28/122] Scheduled-task store release guard ━━━"
if python3 scripts/scan/scheduled_store_release_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 29. Tool-result image consumer guard (deep-audit-1017 FIX-A / ISSUE-01) ---
#   Every provider serializer that walks ToolResult must also put the attached
#   image on the wire: OpenAI (chat + responses) dropped it entirely while both
#   siblings already carried it, so the model saw the caption and answered blind.
#   vision-unsupported models must emit the shared T264 placeholder instead.
echo "━━━ [29/122] Tool-result image consumer guard ━━━"
if python3 scripts/scan/tool_result_image_branch_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 30. Turn-tail finalize order (deep-audit-1017 FIX-B / ISSUE-02) ---
#   The turn-tail row finalize must sit BELOW every `continue` branch of the
#   agent loop and must run exactly once: finalizing before a continue freezes
#   the assistant row (canonical isStreaming=false) and the later writes are
#   dropped by StaleStreamPublishPolicy. The turn-visibility predicate must read
#   per-turn values, never the run-scoped accumulator.
echo "━━━ [30/122] Turn-tail finalize order ━━━"
if python3 scripts/scan/turn_tail_finalize_order.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 31. Sub-agent dispatch guard (rework/spawn-agent-as-real-session) ---
#   spawn_agent is a dispatch into a REAL session now (ChatMutationMethods.prompt,
#   the same path as `minis-sessions-cli send`). The loop-internal contracts are
#   gone with the second loop; what can rot around the call is: the call itself,
#   `wait = true` + bounded timeout, the run budget charged BEFORE the call,
#   CancellationException rethrown, the parent pinned and released in a finally,
#   and the outcome mapped by SubagentSkill.resultOf (never hand-written).
echo "━━━ [31/122] Sub-agent dispatch guard ━━━"
if python3 scripts/scan/subagent_dispatch_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 32. Calendar Events nullable-column predicate guard (deep-audit-1017 FIX-D / ISSUE-06) ---
#   Events.DTEND is NULL for every recurring row (the provider rejects DTEND and
#   DURATION together), so a selection comparing it is never true -- freebusy
#   answered "free" for windows holding a weekly occurrence. Predicates must be
#   built on CalendarContract.Instances.
echo "━━━ [32/122] Calendar Events nullable-column predicate guard ━━━"
if python3 scripts/scan/calendar_events_nullable_predicate_check.py --root "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 33. android-shizuku-cli argv guard (deep-audit-1017 FIX-E / ISSUE-08) ---
#   `input text` must emit the platform's %s escape (a bare % types a literal
#   '%'); `notification channel` must read parsed positionals and declare its
#   value-less switches (otherwise a flag eats the package and is handed to
#   `cmd notification` as the target); `package clear --cache-only` must be a
#   per-package clear and must report the scope it actually cleared.
echo "━━━ [33/122] android-shizuku-cli argv guard ━━━"
if python3 scripts/scan/shizuku_args_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 34. Shell marker boundary guard (deep-audit-1017 FIX-F / ISSUE-09) ---
#   internalScanMarker must only report a hit once internalParseMinisExitCode
#   yields a real code: a bare prefix hit (the `_EXIT_<n>__` marker split at the
#   4096-char read boundary) finished the command with -1, which
#   ExecutionCoordinator maps to SHELL_DIED -> shell rebuild + retry, and the
#   remaining output of that command was discarded.
echo "━━━ [34/122] Shell marker boundary guard ━━━"
if python3 scripts/scan/marker_boundary_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 35. Accessibility CLI contract guard (deep-audit-1017 FIX-G / ISSUE-10) ---
#   A late screenshot reply must not be published into a slot whose caller has
#   already left (and the bitmap must be recycled), `tap text --contains` needs
#   "contains" declared in booleanFlags, tapText must propagate the click result
#   instead of always reporting ok, and starting the recognizer twice must tear
#   down the previous session and report the on-device state that is used.
echo "━━━ [35/122] Accessibility CLI contract guard ━━━"
if python3 scripts/scan/a11y_handler_contract_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 36. TTS voice channel + sanitizer wiring (deep-audit-1016c FIX-E / ISSUE-07) ---
#   android-speak --voice used to be silently overwritten by speak()'s
#   unconditional auto-detect (zh/en binary), and the JSON body echoed the
#   requested tag as if chosen; VoiceTextSanitizer existed with tests but had
#   zero production call sites. This gate pins: single-point language
#   resolution (policy + honest effective-voice report), sanitize-before-
#   engine-call with an honest nothing_to_speak bail, and the streaming path
#   keeping its auto-detection.
echo "━━━ [36/122] TTS voice channel + sanitizer wiring ━━━"
if python3 scripts/scan/tts_voice_and_sanitizer_check.py --root "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 37. Loop persist slice guard (ISSUE-01) ---
echo "━━━ [37/122] Loop persist slice guard (ISSUE-01) ━━━"
if python3 scripts/scan/loop_persist_slice_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 38. Offload host-path injection guard (ISSUE-02) ---
echo "━━━ [38/122] Offload host-path injection guard (ISSUE-02) ━━━"
if python3 scripts/scan/offload_host_path_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 39. Browser tab exec serialisation guard (ISSUE-03A) ---
echo "━━━ [39/122] Browser tab exec serialisation guard (ISSUE-03A) ━━━"
if python3 scripts/scan/browser_tab_exec_serial_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 40. Downloads atomic update guard (ISSUE-03C) ---
echo "━━━ [40/122] Downloads atomic update guard (ISSUE-03C) ━━━"
if python3 scripts/scan/downloads_atomic_update_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 41. Compact decision gate coverage (ISSUE-04/05) ---
echo "━━━ [41/122] Compact decision gate coverage (ISSUE-04/05) ━━━"
if python3 scripts/scan/compact_decision_gate_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 42. Schedule date source guard (ISSUE-09) ---
echo "━━━ [42/122] Schedule date source guard (ISSUE-09) ━━━"
if python3 scripts/scan/schedule_date_source_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 43. SysInfo pending-state thread guard (ISSUE-10) ---
echo "━━━ [43/122] SysInfo pending-state thread guard (ISSUE-10) ━━━"
if python3 scripts/scan/sysinfo_state_thread_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 44. RSS probe lock scope guard (ISSUE-11) ---
echo "━━━ [44/122] RSS probe lock scope guard (ISSUE-11) ━━━"
if python3 scripts/scan/rss_probe_lock_scope_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 45. A/ISSUE-01 Truncated tool-call guard ---
echo "━━━ [45/122] A/ISSUE-01 Truncated tool-call guard ━━━"
if python3 scripts/scan/truncated_call_guard_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 46. B/ISSUE-04 outcomeKnown chain ---
echo "━━━ [46/122] B/ISSUE-04 outcomeKnown chain ━━━"
if python3 scripts/scan/outcome_known_chain_check.py --root "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 47. C/ISSUE-07 compact pin truth ---
echo "━━━ [47/122] C/ISSUE-07 compact pin truth ━━━"
if python3 scripts/scan/compact_pin_truth_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 48. D/ISSUE-08 dao.loadMessages funnel ---
echo "━━━ [48/122] D/ISSUE-08 dao.loadMessages funnel ━━━"
if python3 scripts/scan/dao_loadmessages_check.py --root "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 49. E/ISSUE-09 backup remap + rollup ---
echo "━━━ [49/122] E/ISSUE-09 backup remap + rollup ━━━"
if python3 scripts/scan/backup_remap_rollup_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 50. F/ISSUE-10 router/session-slot locks ---
echo "━━━ [50/122] F/ISSUE-10 router/session-slot locks ━━━"
if python3 scripts/scan/router_lock_check.py --root "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 51. H/ISSUE-12a/b modelservice single-read + worker cap ---
echo "━━━ [51/122] H/ISSUE-12a/b modelservice single-read + worker cap ━━━"
if python3 scripts/scan/modelsvc_single_read_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 52. A/ISSUE-01 modeluse envelope dialect single-source ---
echo "━━━ [52/122] A/ISSUE-01 modeluse envelope dialect single-source ━━━"
if python3 scripts/scan/modeluse_proto_single_source_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 53. B/ISSUE-02 tool status publish pass ---
echo "━━━ [53/122] B/ISSUE-02 tool status publish pass ━━━"
if python3 scripts/scan/loop_tool_status_transition_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 54. C/ISSUE-03 fastio tar field bounds + denied exit ---
echo "━━━ [54/122] C/ISSUE-03 fastio tar field bounds + denied exit ━━━"
if python3 scripts/scan/fastio_tar_bounds_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 55. D/ISSUE-04 provider customUserAgent parity + EOF ---
echo "━━━ [55/122] D/ISSUE-04 provider customUserAgent parity + EOF ━━━"
if python3 scripts/scan/provider_ua_parity_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 56. E/ISSUE-05 session provider enabled gate ---
echo "━━━ [56/122] E/ISSUE-05 session provider enabled gate ━━━"
if python3 scripts/scan/session_provider_enabled_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 57. F/ISSUE-06 parts_json funnel ---
echo "━━━ [57/122] F/ISSUE-06 parts_json funnel ━━━"
if python3 scripts/scan/parts_json_funnel_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 58. G/ISSUE-07 katex ready race + alias lock ---
echo "━━━ [58/122] G/ISSUE-07 katex ready race + alias lock ━━━"
if python3 scripts/scan/katex_ready_race_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 59. H/ISSUE-08 browser teardown wake-up ---
echo "━━━ [59/122] H/ISSUE-08 browser teardown wake-up ━━━"
if python3 scripts/scan/browser_destroy_wakeup_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 60. J/ISSUE-10 contacts argv + config cwd ---
echo "━━━ [60/122] J/ISSUE-10 contacts argv + config cwd ━━━"
if python3 scripts/scan/offload_cli_args_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 61. A/ISSUE-01 provider models-cache wiring ---
echo "━━━ [61/122] A/ISSUE-01 provider models-cache wiring ━━━"
if python3 scripts/scan/provider_models_cache_wiring_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 62. D/ISSUE-04 webview holder url source ---
echo "━━━ [62/122] D/ISSUE-04 webview holder url source ━━━"
if python3 scripts/scan/webview_holder_url_source_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 63. E/ISSUE-05 voice cancel guard ---
echo "━━━ [63/122] E/ISSUE-05 voice cancel guard ━━━"
if python3 scripts/scan/voice_cancel_guard_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 64. F/ISSUE-06 deeplink settings routes ---
echo "━━━ [64/122] F/ISSUE-06 deeplink settings routes ━━━"
if python3 scripts/scan/deeplink_settings_routes_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 65. G/ISSUE-07 memory gate + provider UA fields ---
echo "━━━ [65/122] G/ISSUE-07 memory gate + provider UA fields ━━━"
if python3 scripts/scan/memory_gate_provider_fields_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 66. H/ISSUE-08 filepreview print bounded read ---
echo "━━━ [66/122] H/ISSUE-08 filepreview print bounded read ━━━"
if python3 scripts/scan/filepreview_print_bounded_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 67. A/ISSUE-01+10 skill restore preferredId + session cleanup ---
echo "━━━ [67/122] A/ISSUE-01+10 skill restore preferredId + session cleanup ━━━"
if python3 scripts/scan/skill_restore_session_cleanup_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 68. B/ISSUE-02+09 provider import id + backup field parity ---
echo "━━━ [68/122] B/ISSUE-02+09 provider import id + backup field parity ━━━"
if python3 scripts/scan/provider_import_id_roundtrip_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 69. C/ISSUE-03 mirror category detail route wiring ---
echo "━━━ [69/122] C/ISSUE-03 mirror category detail route wiring ━━━"
if python3 scripts/scan/mirror_category_route_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 70. D/ISSUE-05 chat menu prefs listener keys + order reload ---
echo "━━━ [70/122] D/ISSUE-05 chat menu prefs listener keys + order reload ━━━"
if python3 scripts/scan/chat_menu_prefs_listener_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 71. E/ISSUE-06 skill file save result + IO dispatch ---
echo "━━━ [71/122] E/ISSUE-06 skill file save result + IO dispatch ━━━"
if python3 scripts/scan/skill_file_save_result_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 72. F/ISSUE-07 webapp asset url single-source + addtohome cleanup ---
echo "━━━ [72/122] F/ISSUE-07 webapp asset url single-source + addtohome cleanup ━━━"
if python3 scripts/scan/webapp_asset_url_cleanup_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 73. G/ISSUE-08 speech active engine binding ---
echo "━━━ [73/122] G/ISSUE-08 speech active engine binding ━━━"
if python3 scripts/scan/speech_active_engine_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 74. H/ISSUE-11 open-url broker scheme gate ---
echo "━━━ [74/122] H/ISSUE-11 open-url broker scheme gate ━━━"
if python3 scripts/scan/open_url_broker_scheme_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 75. A/ISSUE-01 offload media base64 wire ---
echo "━━━ [75/122] A/ISSUE-01 offload media base64 wire ━━━"
if python3 scripts/scan/offload_media_b64_wire_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 76. B/ISSUE-02 draft session binding ---
echo "━━━ [76/122] B/ISSUE-02 draft session binding ━━━"
if python3 scripts/scan/session_sheet_id_binding_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 77. C/ISSUE-03 mediaplayer release guard ---
echo "━━━ [77/122] C/ISSUE-03 mediaplayer release guard ━━━"
if python3 scripts/scan/mediaplayer_release_guard.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 78. C/ISSUE-08 history save snapshot ---
echo "━━━ [78/122] C/ISSUE-08 history save snapshot ━━━"
if python3 scripts/scan/browser_history_snapshot_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 79. D/ISSUE-04 openminis compat field parity ---
echo "━━━ [79/122] D/ISSUE-04 openminis compat field parity ━━━"
if python3 scripts/scan/openminis_compat_field_parity_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 80. E/ISSUE-05 entry id rename integrity ---
echo "━━━ [80/122] E/ISSUE-05 entry id rename integrity ━━━"
if python3 scripts/scan/entry_id_rename_integrity_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 81. F/ISSUE-06 mirror vm thread/state ---
echo "━━━ [81/122] F/ISSUE-06 mirror vm thread/state ━━━"
if python3 scripts/scan/mirror_vm_thread_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 82. G/ISSUE-07 cookie section refresh ---
echo "━━━ [82/122] G/ISSUE-07 cookie section refresh ━━━"
if python3 scripts/scan/browser_cookie_ui_refresh_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 83. G/ISSUE-09 tool title error branch ---
echo "━━━ [83/122] G/ISSUE-09 tool title error branch ━━━"
if python3 scripts/scan/tool_title_error_branch_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 84. H/ISSUE-10 share dir prune wiring ---
echo "━━━ [84/122] H/ISSUE-10 share dir prune wiring ━━━"
if python3 scripts/scan/share_dir_prune_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 85. H/1021-V file preview url encode ---
echo "━━━ [85/122] H/1021-V file preview url encode ━━━"
if python3 scripts/scan/file_preview_url_encode_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 86. A/ISSUE-01 file provider paths coverage ---
echo "━━━ [86/122] A/ISSUE-01 file provider paths coverage ━━━"
if python3 scripts/scan/file_provider_paths_coverage_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 87. B/ISSUE-02 model entry override parity ---
echo "━━━ [87/122] B/ISSUE-02 model entry override parity ━━━"
if python3 scripts/scan/model_entry_override_parity_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 88. C/ISSUE-03 compact entry pin migration ---
echo "━━━ [88/122] C/ISSUE-03 compact entry pin migration ━━━"
if python3 scripts/scan/compact_entry_pin_migration_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 89. C/ISSUE-09 entry composite key guard ---
echo "━━━ [89/122] C/ISSUE-09 entry composite key guard ━━━"
if python3 scripts/scan/entry_composite_key_guard_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 90. D/ISSUE-04 collection copy on mutate ---
echo "━━━ [90/122] D/ISSUE-04 collection copy on mutate ━━━"
if python3 scripts/scan/collection_copy_on_mutate_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 91. E/ISSUE-05 skill frontmatter roundtrip ---
echo "━━━ [91/122] E/ISSUE-05 skill frontmatter roundtrip ━━━"
if python3 scripts/scan/skill_frontmatter_roundtrip_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 92. E/ISSUE-05 skill import off-main ---
echo "━━━ [92/122] E/ISSUE-05 skill import off-main ━━━"
if python3 scripts/scan/skill_import_offmain_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 93. F/ISSUE-06 chat session id binding ---
echo "━━━ [93/122] F/ISSUE-06 chat session id binding ━━━"
if python3 scripts/scan/chat_session_id_binding_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 94. G/ISSUE-07 memory ui wiring ---
echo "━━━ [94/122] G/ISSUE-07 memory ui wiring ━━━"
if python3 scripts/scan/memory_ui_wiring_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 95. H/ISSUE-08 file uri parse guard ---
echo "━━━ [95/122] H/ISSUE-08 file uri parse guard ━━━"
if python3 scripts/scan/file_uri_parse_guard_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 96. I/ISSUE-10 backup streaming export ---
echo "━━━ [96/122] I/ISSUE-10 backup streaming export ━━━"
if python3 scripts/scan/backup_streaming_export_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 97. trace step tag (analyser wiring + contract) ---
echo "━━━ [97/122] trace step tag ━━━"
if python3 scripts/scan/trace_step_tag_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 98. D/ISSUE-04 MCP OAuth credentials & bridge lifecycle ---
echo "━━━ [98/122] MCP OAuth lifecycle ━━━"
if python3 scripts/scan/mcp_oauth_lifecycle_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 99. F/ISSUE-06 thinking-rule editor preserve ---
echo "━━━ [99/122] thinking-rule editor preserve ━━━"
if python3 scripts/scan/thinking_rule_editor_preserve_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 100. H/ISSUE-08 offload permission reset sync ---
echo "━━━ [100/122] offload permission reset sync ━━━"
if python3 scripts/scan/offload_permission_reset_sync_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 101. I/ISSUE-09 offload relative path unify (ModelUse) ---
echo "━━━ [101/122] offload relative path unify ━━━"
if python3 scripts/scan/offload_relative_path_unify_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi


# --- 102. D/ISSUE-04 browser tabs lifecycle (deleted sessions + orphans) ---
echo "━━━ [102/122] browser_tabs_lifecycle_check ━━━"
if python3 scripts/scan/browser_tabs_lifecycle_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 103. E/ISSUE-05 envvar config surface group field ---
echo "━━━ [103/122] envvar_config_group_check ━━━"
if python3 scripts/scan/envvar_config_group_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 104. F/ISSUE-06 provider list remember keys ---
echo "━━━ [104/122] provider_remember_key_check ━━━"
if python3 scripts/scan/provider_remember_key_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 105. I/ISSUE-09 provider rpc symmetry (debug vs mutation) ---
echo "━━━ [105/122] provider_rpc_symmetry_check ━━━"
if python3 scripts/scan/provider_rpc_symmetry_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi


# --- 106. D/ISSUE-04 models collection provider field + composite-key normalization ---
echo "━━━ [106/122] models_provider_field_check ━━━"
if python3 scripts/scan/models_provider_field_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi


# --- 107. ARCH-01 provider write rules single source (W1-W4) ---
echo "━━━ [107/122] provider_write_rules_check ━━━"
if python3 scripts/scan/provider_write_rules_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 108. ARCH-03 provider type registry exhaustiveness (T1-T4) ---
echo "━━━ [108/122] provider_type_registry_check ━━━"
if python3 scripts/scan/provider_type_registry_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 109. dv16 FIX-4 chat UI interaction wiring (slash MCP rows / main-chat \
#     table copy actions + per-table registry key / swipe send eligibility) ---
echo "━━━ [109/122] chat_ui_interaction_check ━━━"
if python3 scripts/scan/chat_ui_interaction_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 110. deep-audit-1046 B3 Anthropic thinking budget (budget_tokens must be derived from the
#     clamped max_tokens; no interleaved-thinking beta while thinking is disabled) ---
echo "━━━ [110/122] anthropic_thinking_budget_check ━━━"
if python3 scripts/scan/anthropic_thinking_budget_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 111. deep-audit-1046 C6 tool-overlay show/hide intent latch (async isShown cannot gate
#     hide(); the queued attach must re-check the intent) ---
echo "━━━ [111/122] overlay_show_hide_latch_check ━━━"
if python3 scripts/scan/overlay_show_hide_latch_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 112. auto-approve mode overlays stay behind their designed single
#     points (policy consult in write path / single gate call site / pure
#     level policy / mode invisible to minis-config) ---
echo "━━━ [112/122] auto_approve_bypass_check ━━━"
if python3 scripts/scan/auto_approve_bypass_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 113. Storage budget loop: shouldNotify gets the PERSISTED baseline /
#     ensureChannel guards on channel EXISTENCE / TMPDIR-TMP on the guest path
#     (W-1027 C1/C2/C3 — the loop had zero gate coverage before this block) ---
echo "━━━ [113/122] storage_budget_check ━━━"
if python3 scripts/scan/storage_budget_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 114. model-defaults-1112: the fetched-model capability chain has ONE
#     owner per source — tri-state image decision, cache-path re-enrich,
#     registry floor/304/atomic write ---
echo "━━━ [114/122] model_defaults_capability_source_check ━━━"
if python3 scripts/scan/model_defaults_capability_source_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 115. gateway-context-1112: the endpoint's OWN /v1/models metadata is the
#     first source of truth (context window / output cap / display name /
#     supports_*), it outranks the models.dev registry, the registry lookup
#     falls back to the vendor-stripped id, there is ONE context-window
#     heuristic, and the prefilled guess is not pinned as an override ---
echo "━━━ [115/122] gateway_context_metadata_check ━━━"
if python3 scripts/scan/gateway_context_metadata_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 116. surgery-1122 G1: assistant-row writes follow plan -> write -> commit ---
#   A row the user can see is not delivered until a durable plan names its id and
#   a commit marker settles the spool. Judged on the ARGUMENT that reaches each
#   derived write site inside its own function body (a sibling function's plan or
#   commit no longer satisfies the check), with the persistTranscriptRow wrapper
#   judged through its own body instead of being exempted.
echo "━━━ [116/122] transcript_commit_order_check ━━━"
if python3 scripts/scan/transcript_commit_order_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 117. surgery-1122 G2: every provider dispatch is cancellable ---
#   The cancel check must sit on the same run, synchronously, immediately before
#   the request leaves: either executeOrCancel() (shared bridge reads the run's
#   CallDispatchGuard before execute) or a blocking execute() with a
#   StreamCancelBridge armed FIRST in the same function. The bridge's own
#   synchronous preflight is pinned too — removing it is invisible to the
#   streaming tests and reopens the "cancel landed, request still went out" gap.
echo "━━━ [117/122] provider_dispatch_cancel_check ━━━"
if python3 scripts/scan/provider_dispatch_cancel_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 118. surgery-1122 G3: the worker reap decision is process-scoped ---
#   selfReap() kills the whole :modelservice PROCESS and stopSelf does not end
#   it, so the counters, ACKs, generation, state and lock must live in the
#   companion. Also pins the holdsLock assertion and requires every call to sit
#   in a locked scope (synchronized(lifecycleLock), or a …Locked() helper whose
#   call sites are themselves locked — checked transitively, not assumed).
echo "━━━ [118/122] worker_process_scope_check ━━━"
if python3 scripts/scan/worker_process_scope_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 119. surgery-1122 G4: every fixture anchor still exists in the tree ---
#   The fixture self-test is skipped when scripts/scan/** is untouched, so a
#   src-only change can re-spell the text an arm is pinned to and leave that arm
#   unable to run — a gate failing OPEN with nothing red. This check never runs a
#   fixture; it only asks whether each literal anchor still occurs. Proven on the
#   11-22 surgery: it reports backup_remap_rollup_check's w6 arm on that tree.
echo "━━━ [119/122] fixture_anchor_check ━━━"
if python3 scripts/scan/fixture_anchor_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 120. Tool-argument log redaction guard (args must pass a redactor) ---
#   Added 2026-11-23 after the tool-output-redaction release shipped with all
#   four `ToolCallComplete ... args=` log sites unredacted: the sibling
#   `output=` expression had been wrapped, so every shape gate was green while a
#   synthetic canary placed only inside a `file_write` argument showed up as raw
#   bytes in minis-*.log. The 300-char truncation makes it worse — a cut slices
#   a credential in half and the fragment matches no rule. Judged by VALUE FLOW
#   (a local bound to a redactor result is exempt; a counter access is exempt),
#   not by the name, so a rename cannot defeat it.
echo "━━━ [120/122] Tool-argument log redaction guard ━━━"
if python3 scripts/scan/tool_args_log_redaction_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 121. Per-item credential re-read guard (redaction inside a loop) ---
#   Added 2026-11-23 after 1.0.0+3485 made opening a conversation take ~1s:
#   redactToolHistoryForModel called the single-shot redactor once per content
#   part, and that call DECRYPTS every env var (AES-GCM) plus every provider API
#   key. Measured: 935-1375 ms for a 266-part session whose pure rule matching
#   is ~30 ms. The gate flags a single-shot redaction inside a loop over items
#   in the credential-bearing subtrees; the fix is to hoist
#   `EnvVarRedactor.snapshot()` and call redactWithSnapshot(...).
echo "━━━ [121/122] Per-item credential re-read guard ━━━"
if python3 scripts/scan/redaction_loop_snapshot_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi

# --- 122. Privacy-mode switch scope guard (model-facing sinks agree) ---
#   Added 2026-11-24 after the tool-output-redaction release masked the PERSISTED
#   copy of every tool result unconditionally: a session reload then handed the
#   model `[MINIS_REDACTED]` in place of the argument it had to execute (device
#   log: `/bin/sh: eval: line 892: [MINIS_REDACTED]: not found`). Every shape gate
#   was green — the store had a default, the UI had a switch, the redactor was
#   wired. What was missing was a SCOPE agreement between sinks, which no shape
#   gate can see. Judged at decision points: the default value, the two persisted
#   payload builders, the offload write, the transcript map (with the
#   sensitive-command rule kept unconditional), the `privacyRedacted` flag's
#   meaning, and the diagnostics path staying switch-independent.
echo "━━━ [122/122] Privacy-mode switch scope guard ━━━"
if python3 scripts/scan/privacy_switch_scope_check.py "$ROOT"; then
    PASS=$((PASS + 1))
    echo ""
else
    RC=1
    FAIL=$((FAIL + 1))
    echo ""
fi
