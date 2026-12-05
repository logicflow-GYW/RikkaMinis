#!/usr/bin/env python3
"""Wiring probe for the daily-log read shortcut (memory-hot-path-1205).

A shape gate is not a behaviour gate, so this probe only claims what source
order can prove: the ledger decision is evaluated BEFORE the source bytes are
requested, and the one-per-call summary line reports the counters. The
behaviour itself is covered by MemoryDailyLogScanTest and the frozen-baseline
differential fixture.

Exit 0 = wired, 1 = not wired (prints every violated clause).
Negative control: run it against a pre-change copy of the file (see
evidence/contract-counterexample/MemoryRepository.base.kt.txt) and it must
exit 1.
"""
from __future__ import annotations

import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
TARGET = REPO / "src/android/app/src/main/java/com/rikkaminis/app/data/repository/MemoryRepository.kt"


def strip_comments_and_strings(source: str) -> str:
    """Mask comments and string literals with spaces, preserving offsets."""
    out = list(source)
    i, n = 0, len(source)
    while i < n:
        ch = source[i]
        if source.startswith("//", i):
            while i < n and source[i] != "\n":
                out[i] = " "
                i += 1
        elif source.startswith("/*", i):
            while i < n and not source.startswith("*/", i):
                if source[i] != "\n":
                    out[i] = " "
                i += 1
            for _ in range(2):
                if i < n:
                    out[i] = " "
                    i += 1
        elif source.startswith('"""', i):
            i += 3
            while i < n and not source.startswith('"""', i):
                if source[i] != "\n":
                    out[i] = " "
                i += 1
            i += 3
        elif ch in ('"', "'"):
            quote = ch
            out[i] = " "
            i += 1
            while i < n and source[i] != quote:
                if source[i] == "\\":
                    out[i] = " "
                    i += 1
                if i < n:
                    if source[i] != "\n":
                        out[i] = " "
                    i += 1
            if i < n:
                out[i] = " "
                i += 1
        else:
            i += 1
    return "".join(out)


def check(path: Path) -> list[str]:
    raw = path.read_text()
    code = strip_comments_and_strings(raw)
    problems: list[str] = []

    anchor = "internal fun dailyLogSizes(readDailyLog: (File) -> ByteArray)"
    if code.count(anchor) != 1:
        problems.append(f"expected exactly one seam method `{anchor}`, found {code.count(anchor)}")
        return problems
    start = code.index(anchor)
    # Offsets are preserved by the masker, so the comment boundary is read from raw.
    end = raw.index("// -- memory_write --", start)
    body = code[start:end]

    guard = "ledgerProvesSettled("
    read = "readDailyLog(file)"
    if guard not in body:
        problems.append("guard `ledgerProvesSettled(` is not evaluated inside dailyLogSizes")
        return problems
    if read not in body:
        problems.append("dailyLogSizes does not obtain bytes through `readDailyLog(file)`")
        return problems
    if body.index(guard) > body.index(read):
        problems.append("guard is evaluated AFTER the source bytes are requested")

    if "settledSkipCount++" not in body:
        problems.append("a skipped log is not counted (settledSkipCount)")
    if "readCount++" not in body:
        problems.append("a read log is not counted (readCount)")
    if body.index("settledSkipCount++") > body.index(read):
        problems.append("skip counter increments after the read attempt")

    # The statement is wrapped across source lines; check the concatenated
    # window rather than one physical line.
    occurrences = [i for i in range(len(raw)) if raw.startswith("dailyLogSizes: total=", i)]
    if len(occurrences) != 1:
        problems.append(f"expected one per-call summary, found {len(occurrences)}")
    else:
        window = raw[occurrences[0]: occurrences[0] + 400]
        for field in ("total=", "read=", "settled-skip=", "ledgerHealthy="):
            if field not in window:
                problems.append(f"summary is missing `{field}`")

    for required in ("fun ledgerProvesSettled(", "fun newestRecordsByName("):
        if required not in raw:
            problems.append(f"missing decision helper `{required}`")

    # The guard must be fed the REAL ledger verdict. Handing it literal `true`
    # for versionsHealthy/completeness makes the shortcut unconditional while
    # every shape test still looks satisfied — that is exactly the mutation the
    # behaviour tests cannot see, because they only exercise the production call.
    guard_call = body[body.index(guard): body.index(guard) + 200]
    if "parsed.versionsHealthy" not in guard_call:
        problems.append("guard is not fed the ledger health (parsed.versionsHealthy)")
    if "newestRecord[file.name]" not in guard_call:
        problems.append("guard is not fed the newest record for this file")
    if "file.lastModified()" not in guard_call:
        problems.append("guard is not fed the source's own mtime")

    # And the decision helper itself must consult the disposition + a margin.
    helper = raw[raw.index("fun ledgerProvesSettled("): raw.index("fun newestRecordsByName(")]
    for clause, why in (
        ("VersionDecision(newestRecord.disposition).complete", "disposition completeness"),
        ("marginMs", "timestamp margin"),
        ("newestRecord != null", "absent-record guard"),
    ):
        if clause not in helper:
            problems.append(f"ledgerProvesSettled is missing the {why} clause")

    # The old fallback branches must still exist: this change only inserts a
    # pre-read short circuit and must not re-implement candidacy.
    for required in ("isRollupCandidate(", "versionDecision("):
        if required not in body:
            problems.append(f"fallback path `{required}` disappeared from dailyLogSizes")
    return problems


def main() -> int:
    path = Path(sys.argv[1]) if len(sys.argv) > 1 else TARGET
    problems = check(path)
    if problems:
        for p in problems:
            print(f"FAIL: {p}")
        return 1
    print(f"OK: read shortcut is wired before the source read in {path.name}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
