#!/usr/bin/env python3
"""Sub-agent dispatch guard — [rework/spawn-agent-as-real-session 2026-11-17].

`spawn_agent` used to be a second agent loop (`runSubagentLoop`) with its own
filtered tool set. It is now a dispatch into a REAL chat session via
`ChatMutationMethods.prompt` — the same path `minis-sessions-cli send` uses —
so the loop-internal contracts are gone and what can silently rot is the wiring
around that one call. Each criterion below is a defect that has already
happened once in this tree, in a sibling path:

  D1  The dispatch call exists in `executeSpawnAgentTool`. (A rewrite that
      drops the call must not leave a green gate behind.)
  D2  It asks for the FINAL answer — `wait = true` plus a bounded wait. A
      fire-and-forget dispatch returns a session id where the caller expects
      an answer, and the model reads "started" as "done".
  D3  The run's deadline is checked before the call. ONE provider attempt is
      charged by the shared atomic admission, before creating child work.
      The old spawn path burned provider attempts the host budget never
      counted ([FIX-R4-Q F-14]); a gate placed after the call pays the same
      bill.
  D4  `CancellationException` is caught first and RETHROWN. A user stop
      reported as "sub-agent failed" misattributes the stop to the model.
      Same contract the retired hand-back gate enforced.
  D5  The dispatcher is pinned before the call and released inside a `finally`
      — and only through the window operations
      (`SubagentDispatchPin.begin` / `.end`), never the raw bookkeeping.
  D5b The window operations themselves keep the decisions INCR-1117B fixed
      (`data/SubagentDispatchPin.kt`): both are NonCancellable, both are
      serialized per session, the open pins only the FIRST window and never
      adopts a pin it did not write, the close restores only on the LAST
      window and only after reading the current value.
  D6  The outcome mapping is delegated to `SubagentSkill.resultOf`. A
      hand-written `status == "Completed"` arm here drifts from the JVM-tested
      mapping (and re-introduces the "refusal read as an answer" class,
      [deep-audit-1044 A-04]).

[INCR-1117B T1 ROT repair] D5 used to anchor on `SubagentDispatchPin.begin(` /
`.end(` ALONE, i.e. on the token, not on the decision. When the pin bookkeeping
moved into the object (A3-a/A3-b: the count and the Room round trip are one
mutually exclusive operation), the call site kept the same two tokens — so the
gate stayed green while the very properties it exists for (serialized window,
uncancellable restore, restore only on the last window) became unasserted.
The repair is a re-anchor, not a relaxation: the call-site anchor stays (the
names stayed too) and D5b now asserts the object's decisions. The behaviour of
those decisions (interleaved windows, cancel-after-write, manual pin survives)
is JVM-tested in `SubagentDispatchPinTest`; this gate asserts that the code
shape which makes those tests meaningful is still there.

Usage: python3 scripts/scan/subagent_dispatch_check.py [repo_root] [--selftest]
Exit:  0 = contracts hold, 1 = violation (or the detector rotted)
"""
import os
import re
import sys
from pathlib import Path

_HERE = Path(__file__).resolve().parent
if str(_HERE) not in sys.path:
    sys.path.insert(0, str(_HERE))

from _kotlin_lexer import analyse, mask_comments  # noqa: E402
from _kotlin_ast import function_body, stmt_spans  # noqa: E402

TARGET = "src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatPromptAndTools.kt"
PIN_OBJECT = "src/android/app/src/main/java/com/rikkaminis/app/data/SubagentDispatchPin.kt"
COMMON_ROOT = "src/android/app/src/main/java/com/rikkaminis/app/"
PROMPT = COMMON_ROOT + "debug/ChatMutationMethods.kt"
DISPATCH = COMMON_ROOT + "service/DispatchTasks.kt"
PARENT_RUN = COMMON_ROOT + "agent/runtime/ChildDispatchPolicy.kt"
BUDGET = COMMON_ROOT + "agent/runtime/AgentExecutionBudget.kt"
SIGNATURE = "internal suspend fun ChatViewModel.executeSpawnAgentTool("

DISPATCH_CALL = "ChatMutationMethods.prompt("
WAIT_ON = '.put("wait", true)'
WAIT_BOUND = "SubagentSkill.WAIT_TIMEOUT_SECONDS"
DEADLINE_GATE = "parentBudget?.isExpired() == true"
PARENT_RUN_PARAM = '.put("parentRunId", parentRunId)'
PARENT_CAPTURE = '''val parentSessionId = activeSessionId
    val parentRunId = traceObserver.activeRunId
    val parentBudget = traceObserver.activeRunBudget
    val parentClaimToken = streamingClaimToken
    val parentClaimEpoch = streamingClaimEpoch
    val verifyParent: () -> Boolean = {
        _isStreaming.value && activeSessionId == parentSessionId &&
            !parentRunId.isNullOrBlank() && traceObserver.activeRunId == parentRunId &&
            parentBudget != null && traceObserver.activeRunBudget === parentBudget &&
            streamingClaimToken === parentClaimToken && streamingClaimEpoch == parentClaimEpoch
    }'''
CANCEL_CATCH = "catch (ce: CancellationException)"
CANCEL_RETHROW = "throw ce"
GENERIC_CATCH = "catch (t: Throwable)"
PIN_BEGIN = "SubagentDispatchPin.begin("
PIN_END = "SubagentDispatchPin.end("
PIN_FINALLY = "} finally {"
RESULT_MAP = "SubagentSkill.resultOf("
HANDWRITTEN_COMPLETED = 'status == "Completed"'
# The raw bookkeeping is private now: touching it at the call site is exactly
# the "two suspend calls outside the window" shape that produced A3-a/A3-b.
RAW_BOOKKEEPING = ("SubagentDispatchPin.noteWrittenPin(", "SubagentDispatchPin.takeWrittenPin(")

PIN_BEGIN_SIG = "suspend fun begin("
PIN_END_SIG = "suspend fun end("
NON_CANCELLABLE = "withContext(NonCancellable)"
WINDOW_LOCK = "withLock"


def function_region(src: str, signature: str) -> str:
    """Body text of the declaration starting at [signature], cut at the next
    top-level declaration (column-0 `@` / `internal` / `private` / `fun`)."""
    at = src.find(signature)
    if at < 0:
        return ""
    rest = src[at + len(signature):]
    end = len(rest)
    for marker in ("\n@", "\ninternal ", "\nprivate ", "\npublic ", "\nfun "):
        k = rest.find(marker)
        if 0 <= k < end:
            end = k
    return rest[:end]


def balanced_region(src: str, marker: str) -> str:
    """Text of [marker]'s own body, brace matched from its opening `{`.

    Member functions are indented, so `function_region`'s column-0 cut cannot
    end them; the pin object's ops are members."""
    at = src.find(marker)
    if at < 0:
        return ""
    open_at = src.find("{", at + len(marker))
    if open_at < 0:
        return ""
    depth = 0
    for i in range(open_at, len(src)):
        c = src[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return src[at:i + 1]
    return ""


def _depth_var(region: str):
    """Name of the variable holding this window's remaining depth, if any."""
    m = re.search(r"\b(?:val|var)\s+(\w+)\s*=\s*depths\.(?:compute|merge)\(", region)
    return m.group(1) if m else None


_TERMINAL_RE = re.compile(r"\b(?:return|throw)\b")


def _if_condition_end(region: str, open_idx: int) -> int:
    """Index of the `)` closing the `(` at `open_idx`, or -1 if unbalanced."""
    depth = 0
    j = open_idx
    while j < len(region):
        c = region[j]
        if c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth == 0:
                return j
        j += 1
    return -1


def _block_end(region: str, open_idx: int) -> int:
    """Index of the `}` closing the `{` at `open_idx`, or -1 if unbalanced."""
    depth = 0
    j = open_idx
    while j < len(region):
        c = region[j]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return j
        j += 1
    return -1


def _statement_end(region: str, k: int) -> int:
    """Index of the `;` or newline that ends the statement starting at `k`
    (at bracket depth 0), or len(region) if it runs to the end."""
    depth = 0
    j = k
    while j < len(region):
        c = region[j]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif depth == 0 and (c == ";" or c == "\n"):
            return j
        j += 1
    return len(region)


def _statement_is_conditional(body: str, idx: int) -> bool:
    """True when the statement containing offset [idx] is a brace-less
    `if (…)` / `when (…)` / `while (…)` / `for (…)`.

    [F-04] A `return` / `throw` at brace depth 0 is only an UNCONDITIONAL early
    exit when the statement it sits in is not itself conditional. In
    `if (left != 0) { if (false) return@withLock true }` the inner `return` is
    at depth 0 of the outer block, but it fires only when `false` holds, so the
    `unpin(` after the block is NOT guarded by it. Walking back to the start of
    the statement — skipping over a balanced parenthesised condition — is what
    separates the two; a brace-ful `if (c) { … return … }` stops the walk at its
    own `{`, so a terminal inside it is still read as unconditional."""
    i, depth = idx - 1, 0
    while i >= 0:
        c = body[i]
        if c == ")":
            depth += 1
        elif c == "(":
            if depth == 0:
                pass  # the condition's own opening paren: keep walking back
            else:
                depth -= 1
        elif depth == 0 and c in ";{}\n":
            break
        i -= 1
    return re.match(r"\s*(?:if|when|while|for)\s*\(", body[i + 1:idx]) is not None

def _block_has_top_level_terminal(body: str) -> bool:
    """True when a `{…}` interior ends its enclosing flow with an
    UNCONDITIONAL `return` / `throw` at brace depth 0 (an early-exit block).

    [F-04] "At brace depth 0" is not the same fact as "unconditional": in a
    brace-less `if (c) return` the `return` is at depth 0 as well, and treating
    it as an early exit made `if (left != 0) { if (false) return@withLock true }`
    count as a guard on the `unpin(` after it — so the close op restored the pin
    on every window while the gate stayed green. A terminal has to be a
    control-flow fact, so a terminal whose own statement is a brace-less
    conditional is not one."""
    for m in _TERMINAL_RE.finditer(body):
        depth = 0
        for c in body[:m.start()]:
            if c == "{":
                depth += 1
            elif c == "}":
                depth -= 1
        if depth == 0 and not _statement_is_conditional(body, m.start()):
            return True
    return False

_CMP_RE = re.compile(r"([A-Za-z_]\w*|\d[\w]*)\s*(==|!=|<=|>=|<|>)\s*([A-Za-z_]\w*|\d[\w]*)")
_MIRROR_OP = {"<": ">", "<=": ">=", ">": "<", ">=": "<=", "==": "==", "!=": "!="}

def _var_lower_bound(region: str, var: str):
    """Lower bound of [var]'s value, read from its own declaration, or None.

    `val depth = depths.merge(…) ?: 1` starts at 1; `val left = … ?: 0` at 0.
    The bound is what turns "the condition mentions the variable" into "the
    condition can actually be false" ([F-05]): without it the words
    `depth >= 1` cannot be recognised as a statement that holds on every single
    window."""
    m = re.search(r"\b(?:val|var)\s+%s\s*=" % re.escape(var), region)
    if not m:
        return None
    i, depth = m.end(), 0
    while i < len(region):
        c = region[i]
        if c in "([{":
            depth += 1
        elif c in ")]}":
            if depth == 0:
                return None
            depth -= 1
        elif depth == 0 and c == "?":
            j = i + 1
            while j < len(region) and region[j] in " \t":
                j += 1
            if j < len(region) and region[j] == ":":
                k = j + 1
                while k < len(region) and region[k] in " \t":
                    k += 1
                lit = re.match(r"(\d+)", region[k:])
                if lit:
                    return int(lit.group(1))
        i += 1
    return None

def _condition_guards_the_boundary(cond: str, var: str, lower) -> bool:
    """True when [cond] compares [var] in a way that can actually be false.

    [F-05] A guard that cannot fail guards nothing. `depths.merge` starts at 1,
    so `if (depth >= 1)` and `if (depth > 0)` hold on EVERY window: an `if`
    carrying them does not select the first window, it selects all of them, and
    the old verdict — "the condition mentions the variable, so it guards the
    pin" — stayed green while the pin ran on every window.

    The equivalence class is the BOUNDARY TEST, not the spelling: `depth == 1`,
    `depth <= 1`, `depth < 2` and their mirrored forms `1 == depth`,
    `1 >= depth`, `2 > depth` select the same set and can all be false. The
    negated form is the same decision too — the close op's
    `if (left != 0) return` guards the `unpin(` after it exactly as
    `if (left == 0) { unpin(…) }` guards the one inside it. Only the forms that
    cannot be false (`>` / `>=` against the variable's own lower bound) are
    refused. A condition with no numeric comparison of the variable at all is
    still accepted: the gate does not claim to see through a boolean alias
    (`val isFirst = depth == 1; if (isFirst) …`), and refusing what it cannot
    read would trade a blind spot for a false red."""
    if lower is None:
        return True
    saw_comparison = False
    for m in _CMP_RE.finditer(cond):
        left, op, right = m.group(1), m.group(2), m.group(3)
        if left == var:
            lit_s, op_s = right, op
        elif right == var:
            lit_s, op_s = left, _MIRROR_OP[op]
        else:
            continue
        lit = re.fullmatch(r"(\d+)[Ll]?", lit_s)
        if not lit:
            continue
        saw_comparison = True
        bound = int(lit.group(1))
        if op_s == ">" and lower > bound:
            continue  # `var > n` with n below the bound: true on every value
        if op_s == ">=" and lower >= bound:
            continue  # `var >= n` with n at or below the bound: same
        return True
    return not saw_comparison


def _guard_controls(region: str, upto: int, var: str) -> bool:
    """True when an `if (<…var…>)` actually CONTROLS the code at [upto].

    [F-03] The old check only asked whether some `if (…)` before [upto]
    mentioned `var` — a spelling check, not a guard check. An empty
    `if (depth == 1) { }` followed by an unconditional `pin(…)` matched it and
    the gate stayed green while pinning on every window. A mention guards the
    target only when the target sits in the `if`'s controlled region:

      · block body          `if (c) { … }`          — target inside the braces;
      · early-exit block     `if (c) { …; return }`  — target after the block;
      · early-exit statement `if (c) return`         — target after the statement;
      · single statement     `if (c) pin(…)`         — target inside the statement
        ([F-05]: the brace-less form is a legal Kotlin guard and was reported
        as `pin-open-every-window`).

    Deliberately not anchored on the comparison operator's spelling:
    `if (left != 0) return`, `if (left == 0) { … }`, `if (0 == left) …` and
    `if (left < 1) …` are the same decision, and pinning the spelling is how a
    gate goes blind. What IS anchored is the semantics — [F-05] the condition
    must compare the window variable against a number it can actually fail, so
    a tautology over the counter's own domain (`if (depth >= 1)`) is refused
    while every boundary spelling of the same decision is accepted. See
    `_condition_guards_the_boundary`."""
    lower = _var_lower_bound(region, var)
    for m in re.finditer(r"\bif\s*\(", region[:upto]):
        open_idx = m.end() - 1
        close_idx = _if_condition_end(region, open_idx)
        if close_idx < 0:
            continue
        cond = region[open_idx + 1:close_idx]
        if var not in cond:
            continue
        if not _condition_guards_the_boundary(cond, var, lower):
            continue
        k = close_idx + 1
        while k < len(region) and region[k] in " \t\r\n":
            k += 1
        if k >= len(region):
            continue
        if region[k] == "{":
            block_close = _block_end(region, k)
            if block_close < 0:
                continue
            if k < upto < block_close:
                return True
            if upto > block_close and _block_has_top_level_terminal(region[k + 1:block_close]):
                return True
        else:
            stmt_end = _statement_end(region, k)
            if _TERMINAL_RE.match(region[k:stmt_end]):
                # `if (c) return` / `if (c) throw` — the target is guarded when
                # it sits after the statement the early exit skips past.
                if upto >= stmt_end:
                    return True
            elif k <= upto < stmt_end:
                # [F-05] `if (c) pin(…)` — a brace-less single-statement guard
                # controls the statement itself. The old code accepted only a
                # `return` / `throw` in this position, so the legal one-line
                # form was reported as `pin-open-every-window` (a false red on
                # correct code, the mirror image of the tautology's false green).
                return True
    return False


def check_source(src: str) -> list:
    """Return [(code, line, message)] for every violated call-site criterion."""
    member = _member(src, "executeSpawnAgentTool") if SIGNATURE in mask_comments(src) else None
    if member is None:
        return [("dispatch-missing", 0, SIGNATURE + " not found")]
    body = member[0]
    problems = []

    call = body.find(DISPATCH_CALL)
    if call < 0:
        problems.append(("dispatch-call-missing", 0,
                         "the session dispatch call is gone — this gate is blind"))
        return problems

    if WAIT_ON not in body:
        problems.append(("dispatch-not-synchronous", 0,
                         "dispatch must ask for the final answer (" + WAIT_ON + ")"))
    if WAIT_BOUND not in body:
        problems.append(("dispatch-wait-unbounded", 0,
                         "the wait must be bounded (" + WAIT_BOUND + ")"))

    # Capture the original authority before suspension. Re-reading a replacement
    # run at the call, or a verifier whose result is ignored, must not pass.
    statements = _statements(body)
    captures = _statements(PARENT_CAPTURE)
    before_call = _compact(body[:call])
    code = analyse(body)[2]["code"]
    if (not all(s in statements and s in before_call for s in captures) or
            not re.search(r'ChatMutationMethods\.prompt\(\s*context\s*,\s*params\s*,\s*'
                          r'verifyCaller\s*=\s*verifyParent\s*\)', code)):
        problems.append(("budget-parent-authority", 0,
                         "dispatch must capture session/run/budget/claim and pass their live verifier"))
    deadline = body.find(DEADLINE_GATE)
    deadline_statement = next((s for s in statements
                               if s.startswith('if(parentBudget?.isExpired()==true){')), '')
    if (not 0 <= deadline < call or not deadline_statement or
            not deadline_statement.startswith('if(parentBudget?.isExpired()==true){returnToolExecutionResult(')):
        problems.append(("budget-deadline-after-call", 0,
                         "the run deadline must be checked BEFORE the dispatch call"))
    if (not 0 <= body.find(PARENT_RUN_PARAM) < call or
            not any(s.startswith('valparams=JSONObject()') and
                    _compact(PARENT_RUN_PARAM) in s for s in statements) or
            'valparentRunId=traceObserver.activeRunId' not in statements):
        problems.append(("budget-parent-run-missing", 0,
                         "shared admission must receive the original parent run id"))
    if "consumeProviderAttempt(" in body:
        problems.append(("budget-double-charge", 0,
                         "provider-attempt charging belongs to shared atomic admission only"))

    cancel = body.find(CANCEL_CATCH)
    generic = body.find(GENERIC_CATCH)
    if cancel < 0:
        problems.append(("cancel-catch-missing", 0,
                         "CancellationException must be caught before the generic arm"))
    else:
        if generic >= 0 and cancel > generic:
            problems.append(("cancel-catch-after-generic", 0,
                             "the CancellationException arm must precede catch (t: Throwable)"))
        rethrow = body.find(CANCEL_RETHROW, cancel)
        if rethrow < 0 or (generic >= 0 and rethrow > generic):
            problems.append(("cancel-not-rethrown", 0,
                             "a user stop must be rethrown, not reported as a failure"))

    # D5 (call site): open before the child, close inside a finally, and only
    # through the window ops — the raw bookkeeping is private because calling
    # it here is the shape that let A3-a/A3-b happen.
    begin = body.find(PIN_BEGIN)
    if not 0 <= begin < call:
        problems.append(("dispatch-pin-missing", 0,
                         "the dispatcher must be pinned BEFORE the child runs "
                         "(through " + PIN_BEGIN + ")"))
    finally_at = body.find(PIN_FINALLY)
    end = body.find(PIN_END)
    if end < 0:
        problems.append(("dispatch-unpin-missing", 0,
                         "the pin taken for the dispatch must be released "
                         "(through " + PIN_END + ")"))
    elif finally_at < 0 or end < finally_at:
        problems.append(("dispatch-unpin-outside-finally", 0,
                         "the release must live in a `finally` (a throw must not leak a pin"))
    for token in RAW_BOOKKEEPING:
        if token in body:
            problems.append(("dispatch-pin-bypasses-window", 0,
                             token + " at the call site skips the per-session lock and the "
                             "NonCancellable block that make the window atomic"))

    if RESULT_MAP not in body:
        problems.append(("result-map-not-delegated", 0,
                         "outcome mapping must go through " + RESULT_MAP))
    if HANDWRITTEN_COMPLETED in body:
        problems.append(("handwritten-completed-arm", 0,
                         "a hand-written `" + HANDWRITTEN_COMPLETED + "` arm duplicates "
                         "SubagentSkill.resultOf and will drift from its JVM tests"))
    return problems


def _compact(src: str) -> str:
    return re.sub(r"\s+", "", src)


def _statements(src: str):
    code = analyse(src)[2]["code"]
    return [_compact(src[a:b]) for a, b in stmt_spans(code)]


def _member(src: str, name: str, owner: str = None):
    """Read one real function body using lexer-preserved offsets, never literals.

    These small authority functions deliberately have a pinned decision shape.
    A dead wrapper, ignored refusal, conditional charge or post-charge reserve
    must fail closed rather than leave a token-only green gate.
    """
    if owner is not None:
        src = _type_body(src, owner)
    ok, reason, views = analyse(src)
    if not ok:
        return None
    span = function_body(views["code"], name)
    if span is None:
        return None
    start, end, _ = span
    declaration = views["code"].rfind("fun ", 0, start)
    return (views["comments"][start:end],
            views["code"][max(0, declaration - 40):declaration])


def _type_body(src: str, name: str) -> str:
    ok, _, views = analyse(src)
    if not ok:
        return ""
    matches = list(re.finditer(r'\b(?:class|object)\s+' + re.escape(name) + r'\b', views["code"]))
    if len(matches) != 1:
        return ""
    match = matches[0]
    start = views["code"].find('{', match.end())
    end = _block_end(views["code"], start) if start >= 0 else -1
    return views["comments"][start + 1:end] if end >= 0 else ""


def check_common_admission(sources: dict) -> list:
    """D3 across spawn/CLI's common admission, including its actual decisions."""
    problems = []

    def fail(code, message):
        problems.append((code, 0, message))

    members, raw_members = {}, {}
    for path, name in ((PROMPT, "prompt"), (DISPATCH, "begin"), (DISPATCH, "reserve"),
                       (PARENT_RUN, "admit"), (BUDGET, "admitChildDispatch")):
        owner = {"prompt": "ChatMutationMethods", "begin": "DispatchTasks",
                 "reserve": "DispatchAdmission", "admit": "ParentRunDispatches",
                 "admitChildDispatch": "AgentExecutionBudget"}[name]
        member = _member(sources.get(path, ""), name, owner)
        if member is None:
            fail("common-admission-missing", path + ": cannot inspect " + name)
        else:
            members[name] = (_compact(member[0]), _compact(member[1]))
            raw_members[name] = member[0]
    if len(members) != 5:
        return problems

    prompt, _ = members["prompt"]
    begin_call = ("DispatchTasks.begin(context,dispatchId,parentId,sessionId,mode.childDispatch,"
                  "parentRunId,verifyCaller)?.let{returnrefusal(it)}")
    begin_at = prompt.find(begin_call)
    prompt_raw = raw_members["prompt"]
    prompt_statements = _statements(prompt_raw)
    work = [prompt.find(token) for token in
            ("HeadlessChatRunner.ensureSession(", "HeadlessChatRunner.prompt(")]
    mode_statements = _statements(_type_body(sources.get(PROMPT, ""), "PromptDispatchMode"))
    if ("valmode=PromptDispatchMode(existingId,parentId)" not in prompt_statements or
            'valcreateSession:Boolean=existingSessionId==null' not in mode_statements or
            'valchildDispatch:Boolean=parentId!=null' not in mode_statements or
            begin_call not in prompt_statements or begin_at < 0 or
            any(at < 0 or at < begin_at for at in work)):
        fail("common-admission-before-work", "prompt must return a refused shared admission "
             "before creating a session or starting its work")

    # Follow the extracted helper, including the callback's Boolean. Pin whole
    # executable bodies, not mentions: dead guards/ignored returns/async publish
    # and publishing before the locked budget transaction must all fail closed.
    begin, annotation = members["begin"]
    begin_decision = _compact('''load(context)
        val task = DispatchTask(id, parentId?.takeIf { it.isNotBlank() }, sessionId,
            "Running", System.currentTimeMillis(), childProfile = childDispatch)
        val capacity = SessionConcurrencyManager.effectiveMax + AgentRuntimeLimitsPrefs.queueAdmission()
        return DispatchAdmission.reserve({ rows.value }, task, capacity, parentRunId, verifyCaller) { sync ->
            publish(context, listOf(task) + rows.value, sync)
        }''')
    reserve, reserve_annotation = members["reserve"]
    reserve_decision = _compact('''if (task.parentId != null && !task.childProfile) return "dispatch_child_required"
        if ((task.childProfile && task.parentId.isNullOrBlank()) ||
            (task.childProfile && parentRunId.isNullOrBlank()) ||
            (!task.childProfile && parentRunId != null)) return "parent_run_unavailable"
        if (task.childProfile && verifyCaller == null) return "dispatch_owner_changed"
        if (verifyCaller?.invoke() == false) return "dispatch_owner_changed"
        if (task.parentId != null && ParentRunDispatches.isChild(task.parentId, parentRunId)) return "dispatch_nested"
        DispatchIndex.refusal(receipts(), task, capacity)?.let { return it }
        if (task.childProfile) {
            return ParentRunDispatches.admit(requireNotNull(task.parentId), parentRunId, verifyCaller) {
                publish(true)
            }
        }
        publish(false)
        return null''')
    if (not annotation.endswith("@Synchronized") or begin != begin_decision or
            not reserve_annotation.endswith("@Synchronized") or reserve != reserve_decision):
        fail("common-admission-durable-reserve", "begin and locked reserve must preserve child identity, "
             "caller/gate refusals and atomic durable child publication before charge/work")

    parent, annotation = members["admit"]
    parent_decision = ("valrun=runs[sessionId]?.takeIf{it.id==runId}?:return\"parent_run_unavailable\""
                       "if(run.isChild)return\"dispatch_nested\""
                       "if(verifyCaller?.invoke()==false)return\"dispatch_owner_changed\""
                       "returnrun.budget.admitChildDispatch(reserve)")
    if not annotation.endswith("@Synchronized") or parent != parent_decision:
        fail("common-admission-exact-run", "shared admission must verify the exact current run, "
             "child role and caller before delegating to that run's budget")

    budget, _ = members["admitChildDispatch"]
    budget_decision = ("synchronized(lock){when{"
                       "isExpiredLocked()->\"parent_deadline_reached\""
                       "childDispatchStarted->\"parent_run_child_capacity\""
                       "providerAttemptsUsed>=maxProviderAttempts->\"parent_provider_attempt_limit\""
                       "else->{reserve()providerAttemptsUsed++childDispatchStarted=truenull}}}")
    if budget != budget_decision:
        fail("common-admission-budget-decision", "locked admission must refuse expired, spent "
             "or exhausted runs; only its live else may reserve then charge exactly once")
    return problems


def check_pin_object(src: str) -> list:
    """D5b: the window ops must still keep the decisions INCR-1117B fixed."""
    masked = mask_comments(src)
    begin = balanced_region(masked, PIN_BEGIN_SIG)
    end = balanced_region(masked, PIN_END_SIG)
    problems = []
    if not begin:
        problems.append(("pin-window-missing", 0, PIN_BEGIN_SIG + " not found — the window open op is gone"))
    if not end:
        problems.append(("pin-window-missing", 0, PIN_END_SIG + " not found — the window close op is gone"))
    if not begin or not end:
        return problems

    for side, region in (("open", begin), ("close", end)):
        if NON_CANCELLABLE not in region:
            problems.append(("pin-window-cancellable-" + side, 0,
                             "the " + side + " half of the window must run under "
                             + NON_CANCELLABLE + ": a stop that lands between the pin write "
                             "and its bookkeeping used to leave the parent pinned for good"))
        if WINDOW_LOCK not in region:
            problems.append(("pin-window-unsynchronized-" + side, 0,
                             "the " + side + " half must hold the per-session lock: without it a "
                             "new window reads a pin the previous restore is about to undo"))

    depth_var = _depth_var(begin)
    if depth_var is None:
        problems.append(("pin-open-no-depth-count", 0,
                         "the open op must count the window (depths.merge)"))
    pin_at = begin.find("pin(")
    if pin_at < 0:
        problems.append(("pin-open-never-pins", 0, "the first window must pin the dispatcher"))
    elif depth_var is not None and not _guard_controls(begin, pin_at, depth_var):
        problems.append(("pin-open-every-window", 0,
                         "only the FIRST window may pin — the pin must sit inside a guard on "
                         "the window count (an empty `if (depth…) {}` before an unconditional "
                         "pin does not guard it)"))
    read_at = begin.find("readPinnedAt(")
    if read_at < 0 or (pin_at >= 0 and read_at > pin_at):
        problems.append(("pin-open-adopts-existing", 0,
                         "the current pin must be read BEFORE pinning: a session the user "
                         "pinned already was adopted as ours and later unpinned"))
    elif not re.search(r"null", begin[read_at:read_at + 200]):
        problems.append(("pin-open-adopts-existing", 0,
                         "the read pin must be compared with null (an existing pin is not ours)"))

    restore_at = end.find("unpin(")
    close_depth = _depth_var(end)
    if restore_at < 0:
        problems.append(("pin-close-never-restores", 0,
                         "the last window must undo the pin it took"))
    else:
        if close_depth is None:
            problems.append(("pin-close-no-depth-count", 0,
                             "the close op must count the window down (depths.compute)"))
        elif not _guard_controls(end, restore_at, close_depth):
            problems.append(("pin-close-restores-early", 0,
                             "only the LAST window may restore — the undo must sit inside a "
                             "guard on the remaining depth (an empty `if (left…) {}` before an "
                             "unconditional unpin does not guard it)"))
        read_close = end.find("readPinnedAt(")
        if read_close < 0 or read_close > restore_at:
            problems.append(("pin-close-undone-blindly", 0,
                             "the current value must be read before undoing: a manual pin "
                             "taken during the window must survive the restore"))
    return problems


# ── Fixtures ────────────────────────────────────────────────────────────────

GOOD = '''internal suspend fun ChatViewModel.executeSpawnAgentTool(argsJson: String): ToolExecutionResult {
    ''' + PARENT_CAPTURE + '''
    if (parentBudget?.isExpired() == true) {
        return ToolExecutionResult("Error: refused", false)
    }
    val params = JSONObject()
        .put("parentRunId", parentRunId)
        .put("wait", true)
        .put("waitTimeout", SubagentSkill.WAIT_TIMEOUT_SECONDS)
    SubagentDispatchPin.begin(
        sessionId = activeSessionId,
        readPinnedAt = { chatRepository.getSession(it)?.pinnedAt },
        pin = { chatRepository.pinSession(it, true) },
    )
    val result = try {
        try {
            ChatMutationMethods.prompt(context, params, verifyCaller = verifyParent)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return ToolExecutionResult("Error", false)
        }
    } finally {
        val restored = SubagentDispatchPin.end(
            sessionId = activeSessionId,
            readPinnedAt = { chatRepository.getSession(it)?.pinnedAt },
            unpin = { chatRepository.pinSession(it, false) },
        )
        if (!restored) {
            AppLogger.warning("TAG", "restore failed")
        }
    }
    return SubagentSkill.resultOf("Completed", "x", "s", false)
}
'''

# Small, independent companions exercise the same authority bodies as production.
GOOD_COMMON = {
    PROMPT: '''internal class PromptDispatchMode(existingSessionId: String?, parentId: String?) {
        val createSession: Boolean = existingSessionId == null
        val childDispatch: Boolean = parentId != null
    }
    internal object ChatMutationMethods {
    suspend fun prompt(context: Context, params: JSONObject): JSONObject {
        val mode = PromptDispatchMode(existingId, parentId)
        DispatchTasks.begin(context, dispatchId, parentId, sessionId, mode.childDispatch, parentRunId, verifyCaller)?.let { return refusal(it) }
        HeadlessChatRunner.ensureSession(context)
        return HeadlessChatRunner.prompt(context)
    }
    }''',
    DISPATCH: '''internal object DispatchAdmission {
        @Synchronized
        fun reserve(): String? {
            if (task.parentId != null && !task.childProfile) return "dispatch_child_required"
            if ((task.childProfile && task.parentId.isNullOrBlank()) ||
                (task.childProfile && parentRunId.isNullOrBlank()) ||
                (!task.childProfile && parentRunId != null)) return "parent_run_unavailable"
            if (task.childProfile && verifyCaller == null) return "dispatch_owner_changed"
            if (verifyCaller?.invoke() == false) return "dispatch_owner_changed"
            if (task.parentId != null && ParentRunDispatches.isChild(task.parentId, parentRunId)) return "dispatch_nested"
            DispatchIndex.refusal(receipts(), task, capacity)?.let { return it }
            if (task.childProfile) {
                return ParentRunDispatches.admit(requireNotNull(task.parentId), parentRunId, verifyCaller) {
                    publish(true)
                }
            }
            publish(false)
            return null
        }
    }
    internal object DispatchTasks {
        @Synchronized
        fun begin(context: Context): String? {
            load(context)
            val task = DispatchTask(id, parentId?.takeIf { it.isNotBlank() }, sessionId,
                "Running", System.currentTimeMillis(), childProfile = childDispatch)
            val capacity = SessionConcurrencyManager.effectiveMax + AgentRuntimeLimitsPrefs.queueAdmission()
            return DispatchAdmission.reserve({ rows.value }, task, capacity, parentRunId, verifyCaller) { sync ->
                publish(context, listOf(task) + rows.value, sync)
            }
        }
    }''',
    PARENT_RUN: '''internal object ParentRunDispatches {
    @Synchronized
    fun admit(sessionId: String): String? {
        val run = runs[sessionId]?.takeIf { it.id == runId } ?: return "parent_run_unavailable"
        if (run.isChild) return "dispatch_nested"
        if (verifyCaller?.invoke() == false) return "dispatch_owner_changed"
        return run.budget.admitChildDispatch(reserve)
    }
    }''',
    BUDGET: '''class AgentExecutionBudget {
    internal fun admitChildDispatch(reserve: () -> Unit): String? = synchronized(lock) {
        when {
            isExpiredLocked() -> "parent_deadline_reached"
            childDispatchStarted -> "parent_run_child_capacity"
            providerAttemptsUsed >= maxProviderAttempts -> "parent_provider_attempt_limit"
            else -> {
                reserve()
                providerAttemptsUsed++
                childDispatchStarted = true
                null
            }
        }
    }
    }''',
}

# (name, companion path, old text, replacement, expected decision code)
COMMON_DIRTY = [
    ("IGNORE_SHARED_REFUSAL", PROMPT, "?.let { return refusal(it) }", "",
     "common-admission-before-work"),
    ("ADMIT_AFTER_SESSION_CREATION", PROMPT,
     "        val mode = PromptDispatchMode(existingId, parentId)",
     "        HeadlessChatRunner.ensureSession(context)\n        val mode = PromptDispatchMode(existingId, parentId)",
     "common-admission-before-work"),
    ("DISABLE_CHILD_PROFILE", PROMPT, "val childDispatch: Boolean = parentId != null",
     "val childDispatch: Boolean = false", "common-admission-before-work"),
    ("EXISTING_SESSION_BYPASS", PROMPT, "val childDispatch: Boolean = parentId != null",
     "val childDispatch: Boolean = existingSessionId == null && parentId != null", "common-admission-before-work"),
    ("DROP_CREATION_DISTINCTION", PROMPT, "val createSession: Boolean = existingSessionId == null",
     "val createSession: Boolean = parentId != null", "common-admission-before-work"),
    ("DROP_ORIGINAL_RUN", PROMPT, "mode.childDispatch, parentRunId, verifyCaller", "mode.childDispatch, null, verifyCaller",
     "common-admission-before-work"),
    ("DEAD_SHARED_ADMISSION", PROMPT, "        DispatchTasks.begin(", "        if (false) DispatchTasks.begin(",
     "common-admission-before-work"),
    ("LITERAL_ONLY_CHILD_PROFILE", PROMPT, "val childDispatch: Boolean = parentId != null",
     'val fake = "val childDispatch: Boolean = parentId != null"\n        val childDispatch: Boolean = false',
     "common-admission-before-work"),
    ("NO_DISPATCH_MONITOR", DISPATCH, "        @Synchronized\n        fun begin", "        fun begin",
     "common-admission-durable-reserve"),
    ("NO_RESERVE_MONITOR", DISPATCH, "        @Synchronized\n        fun reserve", "        fun reserve",
     "common-admission-durable-reserve"),
    ("ASYNC_RESERVATION", DISPATCH, "publish(true)", "publish(false)",
     "common-admission-durable-reserve"),
    ("DROP_SYNC_CALLBACK", DISPATCH, "publish(context, listOf(task) + rows.value, sync)",
     "publish(context, listOf(task) + rows.value, false)", "common-admission-durable-reserve"),
    ("DEAD_CHILD_RESERVATION", DISPATCH, "if (task.childProfile) {", "if (false && task.childProfile) {",
     "common-admission-durable-reserve"),
    ("IGNORE_RUN_REFUSAL", DISPATCH, "return ParentRunDispatches.admit", "ParentRunDispatches.admit",
     "common-admission-durable-reserve"),
    ("IGNORE_RESERVE_REFUSAL", DISPATCH, "return DispatchAdmission.reserve", "DispatchAdmission.reserve",
     "common-admission-durable-reserve"),
    ("DROP_CALLER_REQUIRED", DISPATCH, 'if (task.childProfile && verifyCaller == null) return "dispatch_owner_changed"',
     '', "common-admission-durable-reserve"),
    ("DROP_CALLER_CHECK", DISPATCH, 'if (verifyCaller?.invoke() == false) return "dispatch_owner_changed"',
     '', "common-admission-durable-reserve"),
    ("DOWNGRADE_CHILD", DISPATCH, "childProfile = childDispatch", "childProfile = false",
     "common-admission-durable-reserve"),
    ("ALLOW_LINKED_DOWNGRADE", DISPATCH, 'if (task.parentId != null && !task.childProfile) return "dispatch_child_required"',
     '', "common-admission-durable-reserve"),
    ("PUBLISH_BEFORE_ADMIT", DISPATCH, "return ParentRunDispatches.admit", "publish(true)\n                return ParentRunDispatches.admit",
     "common-admission-durable-reserve"),
    ("LITERAL_ONLY_SESSION_GATE", DISPATCH,
     "DispatchIndex.refusal(receipts(), task, capacity)?.let { return it }",
     'val fake = "DispatchIndex.refusal(receipts(), task, capacity)?.let { return it }"',
     "common-admission-durable-reserve"),
    ("NO_RUN_MONITOR", PARENT_RUN, "@Synchronized", "",
     "common-admission-exact-run"),
    ("BORROW_CURRENT_RUN", PARENT_RUN, "?.takeIf { it.id == runId }", "",
     "common-admission-exact-run"),
    ("DEAD_NESTED_GATE", PARENT_RUN, "if (run.isChild)", "if (false && run.isChild)",
     "common-admission-exact-run"),
    ("NO_CALLER_RECHECK", PARENT_RUN,
     '        if (verifyCaller?.invoke() == false) return "dispatch_owner_changed"\n', "",
     "common-admission-exact-run"),
    ("IGNORE_BUDGET_REFUSAL", PARENT_RUN, "return run.budget.admitChildDispatch(reserve)",
     "run.budget.admitChildDispatch(reserve)\n        return null", "common-admission-exact-run"),
    ("NO_BUDGET_LOCK", BUDGET, "synchronized(lock)", "run",
     "common-admission-budget-decision"),
    ("DEAD_BUDGET_DEADLINE", BUDGET, "isExpiredLocked() ->", "false && isExpiredLocked() ->",
     "common-admission-budget-decision"),
    ("NO_ONCE_RUN_GATE", BUDGET, '            childDispatchStarted -> "parent_run_child_capacity"\n', "",
     "common-admission-budget-decision"),
    ("NO_PROVIDER_CAP", BUDGET, "providerAttemptsUsed >= maxProviderAttempts", "false",
     "common-admission-budget-decision"),
    ("NO_PROVIDER_CHARGE", BUDGET, "                providerAttemptsUsed++\n", "",
     "common-admission-budget-decision"),
    ("DEAD_PROVIDER_CHARGE", BUDGET, "providerAttemptsUsed++", "if (false) providerAttemptsUsed++",
     "common-admission-budget-decision"),
    ("CHARGE_BEFORE_RESERVE", BUDGET, "reserve()\n                providerAttemptsUsed++",
     "providerAttemptsUsed++\n                reserve()", "common-admission-budget-decision"),
    ("CHARGE_TWICE", BUDGET, "providerAttemptsUsed++", "providerAttemptsUsed++\n                providerAttemptsUsed++",
     "common-admission-budget-decision"),
    ("NO_ONCE_RUN_COMMIT", BUDGET, "childDispatchStarted = true", "childDispatchStarted = false",
     "common-admission-budget-decision"),
    ("COMMENT_ONLY_CHARGE", BUDGET, "providerAttemptsUsed++", "/* providerAttemptsUsed++ */",
     "common-admission-budget-decision"),
]

GOOD_PIN = '''object SubagentDispatchPin {

    private val depths = ConcurrentHashMap<String, Int>()
    private val writtenPins = ConcurrentHashMap<String, Long>()
    private val windowLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(sessionId: String): Mutex =
        windowLocks.computeIfAbsent(sessionId) { Mutex() }

    suspend fun begin(
        sessionId: String,
        readPinnedAt: suspend (String) -> Long?,
        pin: suspend (String) -> Long?,
    ): Int = withContext(NonCancellable) {
        lockFor(sessionId).withLock {
            val depth = depths.merge(sessionId, 1, Int::plus) ?: 1
            if (depth == 1 && readPinnedAt(sessionId) == null) {
                pin(sessionId)?.let { writtenPins[sessionId] = it }
            }
            depth
        }
    }

    suspend fun end(
        sessionId: String,
        readPinnedAt: suspend (String) -> Long?,
        unpin: suspend (String) -> Unit,
    ): Boolean = withContext(NonCancellable) {
        lockFor(sessionId).withLock {
            val left = depths.compute(sessionId) { _, v ->
                if (v == null || v <= 1) null else v - 1
            } ?: 0
            if (left != 0) return@withLock true
            val ourPin = writtenPins[sessionId] ?: return@withLock true
            val current = readPinnedAt(sessionId)
            if (current == ourPin) {
                unpin(sessionId)
            }
            writtenPins.remove(sessionId)
            true
        }
    }
}
'''

# [F-05] The brace-less single-statement guard is legal Kotlin and has to be
# read as a guard: the old verdict reported it as `pin-open-every-window`.
GOOD_PIN_SINGLE_LINE = GOOD_PIN.replace(
    """            if (depth == 1 && readPinnedAt(sessionId) == null) {
                pin(sessionId)?.let { writtenPins[sessionId] = it }
            }
""",
    """            if (depth == 1 && readPinnedAt(sessionId) == null) pin(sessionId)?.let { writtenPins[sessionId] = it }
""")

# [F-05] The mirrored spelling of the same boundary decision (`1 == depth`).
GOOD_PIN_MIRRORED_BOUND = GOOD_PIN.replace(
    "if (depth == 1 && readPinnedAt(sessionId) == null) {",
    "if (1 == depth && readPinnedAt(sessionId) == null) {")

# (name, mutant source, expected code, which checker)
DIRTY = {
    "NO_CALL": (GOOD.replace("ChatMutationMethods.prompt(context, params, verifyCaller = verifyParent)",
                             "chatRepository.observeSessions()"), "dispatch-call-missing", "call"),
    "FIRE_AND_FORGET": (GOOD.replace('.put("wait", true)', '.put("wait", false)'),
                        "dispatch-not-synchronous", "call"),
    "UNBOUNDED": (GOOD.replace('.put("waitTimeout", SubagentSkill.WAIT_TIMEOUT_SECONDS)',
                               '.put("waitTimeout", 999999999)'), "dispatch-wait-unbounded", "call"),
    "GATE_AFTER_CALL": (GOOD.replace(
        '''    if (parentBudget?.isExpired() == true) {
        return ToolExecutionResult("Error: refused", false)
    }
''', '').replace(
        '''    return SubagentSkill.resultOf("Completed", "x", "s", false)''',
        '''    if (parentBudget?.isExpired() == true) {
        return ToolExecutionResult("Error: refused", false)
    }
    return SubagentSkill.resultOf("Completed", "x", "s", false)'''), "budget-deadline-after-call", "call"),
    "NO_CANCEL_ARM": (GOOD.replace('''        } catch (ce: CancellationException) {
            throw ce
''', ''), "cancel-catch-missing", "call"),
    "CANCEL_SWALLOWED": (GOOD.replace("            throw ce\n",
                                      "            return ToolExecutionResult(\"Error\", false)\n"),
                         "cancel-not-rethrown", "call"),
    "NO_PIN": (GOOD.replace('''    SubagentDispatchPin.begin(
        sessionId = activeSessionId,
        readPinnedAt = { chatRepository.getSession(it)?.pinnedAt },
        pin = { chatRepository.pinSession(it, true) },
    )
''', ''), "dispatch-pin-missing", "call"),
    "PIN_AFTER_CALL": (GOOD.replace('''    SubagentDispatchPin.begin(
        sessionId = activeSessionId,
        readPinnedAt = { chatRepository.getSession(it)?.pinnedAt },
        pin = { chatRepository.pinSession(it, true) },
    )
''', '').replace("            ChatMutationMethods.prompt(context, params, verifyCaller = verifyParent)",
                 "            ChatMutationMethods.prompt(context, params, verifyCaller = verifyParent)\n            SubagentDispatchPin.begin(1) { it }"),
                       "dispatch-pin-missing", "call"),
    "PIN_LEAK": (GOOD.replace("    } finally {", "    } catch (x: Throwable) {"),
                 "dispatch-unpin-outside-finally", "call"),
    "UNPIN_MISSING": (GOOD.replace('''        val restored = SubagentDispatchPin.end(
            sessionId = activeSessionId,
            readPinnedAt = { chatRepository.getSession(it)?.pinnedAt },
            unpin = { chatRepository.pinSession(it, false) },
        )
''', ''), "dispatch-unpin-missing", "call"),
    "RAW_BOOKKEEPING": (GOOD.replace('''    val result = try {''',
                                     '''    SubagentDispatchPin.noteWrittenPin(activeSessionId, 1L)
    val result = try {'''), "dispatch-pin-bypasses-window", "call"),
    "HANDWRITTEN": (GOOD.replace(
        'return SubagentSkill.resultOf("Completed", "x", "s", false)',
        'if (status == "Completed") return ToolExecutionResult("x", true)\n    return ToolExecutionResult("e", false)'),
                    "handwritten-completed-arm", "call"),
    # D5b — the object's own decisions
    "PIN_OBJ_NO_NONCANCELLABLE": (GOOD_PIN.replace("withContext(NonCancellable)", "run"),
                                  "pin-window-cancellable-open", "pin"),
    "PIN_OBJ_CLOSE_CANCELLABLE": (GOOD_PIN.replace(
        "    ): Boolean = withContext(NonCancellable) {", "    ): Boolean = run {"),
                                  "pin-window-cancellable-close", "pin"),
    "PIN_OBJ_NO_LOCK": (GOOD_PIN.replace("lockFor(sessionId).withLock {", "lockFor(sessionId).run {"),
                        "pin-window-unsynchronized-open", "pin"),
    "PIN_OBJ_PINS_EVERY_WINDOW": (GOOD_PIN.replace("if (depth == 1 && readPinnedAt(sessionId) == null) {",
                                                   "if (readPinnedAt(sessionId) == null) {"),
                                   "pin-open-every-window", "pin"),
    "PIN_OBJ_ADOPTS_EXISTING": (GOOD_PIN.replace("if (depth == 1 && readPinnedAt(sessionId) == null) {",
                                                 "if (depth == 1) {"),
                                "pin-open-adopts-existing", "pin"),
    "PIN_OBJ_RESTORES_EARLY": (GOOD_PIN.replace("            if (left != 0) return@withLock true\n", ""),
                               "pin-close-restores-early", "pin"),
    "PIN_OBJ_BLIND_UNDO": (GOOD_PIN.replace('''            val current = readPinnedAt(sessionId)
            if (current == ourPin) {
                unpin(sessionId)
            }
''', '''            unpin(sessionId)
'''), "pin-close-undone-blindly", "pin"),
    "PIN_OBJ_NO_RESTORE": (GOOD_PIN.replace("                unpin(sessionId)\n", ""),
                           "pin-close-never-restores", "pin"),
    # [F-03] The bypass the old `_guard_mentions` could not see: the `if` still
    # mentions the window-count variable, but its block is EMPTY and the pin /
    # unpin sit outside it. A spelling check matched the mention and stayed
    # green; the controlled-region check must go red.
    "PIN_OBJ_EMPTY_GUARD_PIN": (GOOD_PIN.replace(
        """            if (depth == 1 && readPinnedAt(sessionId) == null) {
                pin(sessionId)?.let { writtenPins[sessionId] = it }
            }
""",
        """            if (depth == 1 && readPinnedAt(sessionId) == null) {
            }
            pin(sessionId)?.let { writtenPins[sessionId] = it }
"""), "pin-open-every-window", "pin"),
    "PIN_OBJ_EMPTY_GUARD_UNPIN": (GOOD_PIN.replace(
        "            if (left != 0) return@withLock true\n",
        "            if (left != 0) {\n            }\n"),
        "pin-close-restores-early", "pin"),
    # [F-04] The bypass the depth-0 terminal check could not see: the inner
    # `return` sits at brace depth 0 of the outer block, but it is the body of a
    # brace-less `if (false)`, so it is not an early exit — the `unpin(` after
    # the block is reached on every window while the gate stayed green.
    "PIN_OBJ_CONDITIONAL_RETURN_UNPIN": (GOOD_PIN.replace(
        "            if (left != 0) return@withLock true\n",
        "            if (left != 0) { if (false) return@withLock true }\n"),
        "pin-close-restores-early", "pin"),
    # [F-05] The tautology: `depths.merge` starts at 1, so `depth >= 1` holds on
    # every window and the `if` selects all of them — the pin is not guarded.
    "PIN_OBJ_TAUTOLOGY_GUARD_PIN": (GOOD_PIN.replace(
        "if (depth == 1 && readPinnedAt(sessionId) == null) {",
        "if (depth >= 1 && readPinnedAt(sessionId) == null) {"),
        "pin-open-every-window", "pin"),
    # [F-05] The same tautology on the close side: `left` starts at 0, so
    # `left >= 0` is always true, the early return fires on every window and the
    # restore below it never runs.
    "PIN_OBJ_TAUTOLOGY_GUARD_UNPIN": (GOOD_PIN.replace(
        "            if (left != 0) return@withLock true\n",
        "            if (left >= 0) return@withLock true\n"),
        "pin-close-restores-early", "pin"),
}


def selftest() -> int:
    ok = True
    problems = check_source(GOOD)
    if problems:
        ok = False
        print("SELFTEST FAIL: GOOD call-site fixture is red: %r" % (problems,))
    common_problems = check_common_admission(GOOD_COMMON)
    if common_problems:
        ok = False
        print("SELFTEST FAIL: GOOD shared-admission fixture is red: %r" % (common_problems,))
    pin_problems = check_pin_object(GOOD_PIN)
    if pin_problems:
        ok = False
        print("SELFTEST FAIL: GOOD pin-object fixture is red: %r" % (pin_problems,))
    # [F-05] The legal spellings the boundary criterion must still accept. A
    # dirty-only selftest cannot tell "the criterion got sharper" from "it went
    # blind in the other direction" — both read as more red lines, so the
    # accepted forms are witnessed here as well. A fixture whose anchor drifted
    # silently equals GOOD_PIN and would prove nothing.
    for label, pin_src in (
        ("brace-less single-statement guard", GOOD_PIN_SINGLE_LINE),
        ("mirrored boundary spelling (1 == depth)", GOOD_PIN_MIRRORED_BOUND),
    ):
        if pin_src == GOOD_PIN:
            ok = False
            print("SELFTEST FAIL: %r fixture is a no-op (anchor drifted)" % label)
            continue
        pin_problems = check_pin_object(pin_src)
        if pin_problems:
            ok = False
            print("SELFTEST FAIL: GOOD pin-object fixture %r is red: %r"
                  % (label, pin_problems))
    arms = 0
    for name, path, old, replacement, expect in COMMON_DIRTY:
        sources = dict(GOOD_COMMON)
        sources[path] = sources[path].replace(old, replacement, 1)
        arms += 1
        if sources == GOOD_COMMON:
            ok = False
            print("SELFTEST FAIL: %s companion fixture is a no-op" % name)
            continue
        codes = [p[0] for p in check_common_admission(sources)]
        if expect not in codes:
            ok = False
            print("SELFTEST FAIL: %s went red as %r, expected %s" % (name, codes, expect))
        else:
            print("SELFTEST arm %-26s red: %s" % (name, expect))
    for name, path, helper, owner, old, replacement, expected in (
        ("SIBLING_RESERVE_DECOY", DISPATCH, "reserve", "DispatchAdmission", "publish(true)", "publish(false)",
         "common-admission-durable-reserve"),
        ("SIBLING_BEGIN_DECOY", DISPATCH, "begin", "DispatchTasks", "return DispatchAdmission.reserve", "DispatchAdmission.reserve",
         "common-admission-durable-reserve"),
        ("SIBLING_PROMPT_DECOY", PROMPT, "prompt", "ChatMutationMethods", "?.let { return refusal(it) }", "",
         "common-admission-before-work"),
        ("SIBLING_PARENT_RUN_DECOY", PARENT_RUN, "admit", "ParentRunDispatches",
         'if (run.isChild) return "dispatch_nested"', 'if (false) return "dispatch_nested"',
         "common-admission-exact-run"),
        ("SIBLING_BUDGET_DECOY", BUDGET, "admitChildDispatch", "AgentExecutionBudget", "providerAttemptsUsed++", "Unit",
         "common-admission-budget-decision"),
    ):
        sources = dict(GOOD_COMMON)
        original = _member(sources[path], helper, owner)
        assert original is not None
        decoy = 'object DeadDecoy { @Synchronized fun ' + helper + '() {\n' + original[0] + '\n} }\n'
        assert old in sources[path], name + " mutation must apply"
        sources[path] = decoy + sources[path].replace(old, replacement, 1)
        arms += 1
        if expected not in [p[0] for p in check_common_admission(sources)]:
            ok = False
            print('SELFTEST FAIL: %s sibling hides broken real helper' % name)
    # Missing companions and a local extra charge must not pass via the other path.
    for name, source, expect in (
        ("NO_PARENT_RUN", GOOD.replace(PARENT_RUN_PARAM, ""), "budget-parent-run-missing"),
        ("BORROW_REPLACEMENT_RUN", GOOD.replace('val parentRunId = traceObserver.activeRunId',
         'val parentRunId = replacementRunId'), "budget-parent-authority"),
        ("BORROW_REPLACEMENT_BUDGET", GOOD.replace('val parentBudget = traceObserver.activeRunBudget',
         'val parentBudget = replacementBudget'), "budget-parent-authority"),
        ("DEAD_AUTHORITY_CAPTURE", GOOD.replace('val parentClaimEpoch = streamingClaimEpoch',
         'if (false) { val parentClaimEpoch = streamingClaimEpoch }'), "budget-parent-authority"),
        ("NO_PARENT_VERIFIER", GOOD.replace('verifyCaller = verifyParent',
         'verifyCaller = null'), "budget-parent-authority"),
        ("ALWAYS_TRUE_VERIFIER", GOOD.replace('streamingClaimEpoch == parentClaimEpoch',
         'true'), "budget-parent-authority"),
        ("DEAD_DEADLINE", GOOD.replace('if (parentBudget?.isExpired() == true)',
         'if (false && parentBudget?.isExpired() == true)'), "budget-deadline-after-call"),
        ("IGNORED_DEADLINE", GOOD.replace('return ToolExecutionResult("Error: refused", false)',
         'ToolExecutionResult("Error: refused", false)'), "budget-deadline-after-call"),
        ("DOUBLE_LOCAL_CHARGE", GOOD.replace("    val params = JSONObject()",
         "    budget.consumeProviderAttempt()\n    val params = JSONObject()"), "budget-double-charge"),
    ):
        arms += 1
        if expect not in [p[0] for p in check_source(source)]:
            ok = False
            print("SELFTEST FAIL: %s call-site fixture is green" % name)
    for path in GOOD_COMMON:
        arms += 1
        missing = dict(GOOD_COMMON)
        del missing[path]
        if not check_common_admission(missing):
            ok = False
            print("SELFTEST FAIL: missing companion %s is green" % path)
    for name in sorted(DIRTY):
        src, expect, which = DIRTY[name]
        problems = check_source(src) if which == "call" else check_pin_object(src)
        codes = [p[0] for p in problems]
        arms += 1
        if not codes:
            ok = False
            print("SELFTEST FAIL: %s fixture is green (gate has no teeth)" % name)
        elif expect not in codes:
            ok = False
            print("SELFTEST FAIL: %s went red as %r, expected %r" % (name, codes, expect))
        else:
            print("SELFTEST arm %-26s red: %s" % (name, expect))
    if ok:
        print("SELFTEST OK (%d arms)" % arms)
    return 0 if ok else 1


def main() -> int:
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if "--selftest" in sys.argv:
        return selftest()
    root = Path(args[0]) if args else Path(".")
    target = root / TARGET
    if not target.exists():
        print("FAIL: %s not found" % target)
        return 1
    problems = check_source(target.read_text(encoding="utf-8"))
    problems += check_common_admission({
        path: (root / path).read_text(encoding="utf-8")
        for path in GOOD_COMMON if (root / path).exists()
    })
    pin_target = root / PIN_OBJECT
    if pin_target.exists():
        problems += check_pin_object(pin_target.read_text(encoding="utf-8"))
    else:
        problems.append(("pin-window-missing", 0, "%s not found" % PIN_OBJECT))
    if not problems:
        print("OK: sub-agent dispatch wiring holds (call site + shared atomic admission + pin-window decisions)")
        return 0
    for code, line, message in problems:
        print("FAIL [%s]: %s" % (code, message))
    return 1


if __name__ == "__main__":
    sys.exit(main())
