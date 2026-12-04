#!/usr/bin/env python3
"""L3 wiring probe for the S-01 nested L2S target guard.

Reads the real production source text and asserts the guard is WIRED — not that
it works (the JVM tests own behaviour, the mutation arms own "would it be
caught"). Exit 0 when every wiring assertion holds, 1 otherwise.

Why a separate probe when a Kotlin wiring test already exists: this one runs
without kotlinc, so it can be re-run by the batch controller on the union tree
in seconds. It asserts the same three facts:

  1. the replacement point asks the shared classifier, naming the TARGET (not
     the source file);
  2. the answer is consulted BEFORE the host unlink;
  3. a refusal returns without deleting, and the UNKNOWN arm reaches the engine
     through the seam (otherwise the fail-closed arm is untestable).
"""
import re
import sys
from pathlib import Path

REPO = Path(sys.argv[1] if len(sys.argv) > 1 else ".")
COPY = REPO / "src/android/app/src/main/java/com/rikkaminis/app/sandbox/offload/FastioCopy.kt"
L2S = REPO / "src/android/app/src/main/java/com/rikkaminis/app/sandbox/offload/FastioL2s.kt"

failures = []


def strip_comments(text: str) -> str:
    """Drop // and /* */ comments so KDoc quoting an anchor cannot satisfy it."""
    out, i, n = [], 0, len(text)
    while i < n:
        ch = text[i]
        if ch == '"':
            j = i + 1
            while j < n:
                if text[j] == "\\":
                    j += 2
                    continue
                if text[j] == '"':
                    j += 1
                    break
                j += 1
            out.append(text[i:j])
            i = j
            continue
        if text.startswith("//", i):
            j = text.find("\n", i)
            i = n if j < 0 else j
            continue
        if text.startswith("/*", i):
            j = text.find("*/", i + 2)
            i = n if j < 0 else j + 2
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def section(code: str, start_marker: str, end_marker: str):
    s = code.find(start_marker)
    if s < 0:
        return None
    e = code.find(end_marker, s)
    return code[s:] if e < 0 else code[s:e]


copy_code = strip_comments(COPY.read_text())
l2s_code = strip_comments(L2S.read_text())

# 1. the seam reaches the engine
if "inspectTarget: (Path) -> L2sInspection" not in copy_code:
    failures.append("copyTree does not accept the L2sInspection observation seam")

visit = section(copy_code, "override fun visitFile(", "override fun visitFileFailed(")
if visit is None:
    failures.append("copyTree.visitFile cannot be sliced - re-point this probe")
else:
    ask = visit.find("l2sTargetRefusal(")
    unlink = visit.find("Files.delete(target)")
    if ask < 0:
        failures.append("copyTree.visitFile never asks l2sTargetRefusal")
    elif unlink < 0:
        failures.append("copyTree.visitFile no longer unlinks the target - re-point this probe")
    elif ask > unlink:
        failures.append("the target classification sits AFTER the host unlink")
    else:
        between = visit[ask:unlink]
        if not re.search(r"if\s*\(\s*targetRefusal\s*!=\s*null\s*\)", between):
            failures.append("the classifier's answer is not tested for null before the unlink")
        if "FileVisitResult.CONTINUE" not in between:
            failures.append("a refusal does not return before the unlink")
        # The classifier must be asked about the TARGET, never the source.
        if not re.search(r"l2sTargetRefusal\(\s*target\.toString\(\)\s*,\s*target\b", visit):
            failures.append("the classifier is not asked about the target path")
        if re.search(r"l2sTargetRefusal\([^)]*\bfile\b", visit):
            failures.append("the classifier is asked about the SOURCE entry in visitFile")

# 2. the shared classifier still fails closed on UNKNOWN
target_fn = section(l2s_code, "internal fun l2sTargetRefusal(", "internal fun l2sLinkNameRefusal(")
if target_fn is None:
    failures.append("l2sTargetRefusal is gone - re-point this probe")
elif not re.search(
    r"if\s*\(\s*state\s+is\s+L2sInspection\.Unknown\s*\)\s*return\s+unknownRefusal\(", target_fn
):
    failures.append("l2sTargetRefusal no longer fails closed on UNKNOWN")

if failures:
    for f in failures:
        print("FAIL: " + f)
    sys.exit(1)
print("wiring ok: per-target classification sits before the unlink and fails closed")
sys.exit(0)
