#!/usr/bin/env python3
"""[memory-maintenance-batch-1203] L3 wiring probe.

Reads SOURCE TEXT (never runs the app) and asserts the chain is actually
connected end to end:

  daily-log write  →  pending registration
  loop             →  model call through the ONE provider path
  loop             →  validated rules  →  atomic publish + ledger
  publish          →  injected prompt carries rules only
  settings         →  the loop's own model choice (never the session chain)

Exit 0 = wired, 1 = broken. Every check names the file it read, so a move is
an explicit edit here rather than a silent pass.

Usage: python3 probe/memory_maintenance_wiring.py <repo_root>
"""
import re
import sys
from pathlib import Path

ROOT = Path(sys.argv[1] if len(sys.argv) > 1 else ".")

APP = "src/android/app/src/main/java/com/rikkaminis/app"


def read(rel):
    p = ROOT / rel
    if not p.is_file():
        return None
    return p.read_text(encoding="utf-8")


def code_only(text):
    """Blank // and /* */ comments and string bodies, keeping offsets."""
    out = list(text)
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if c == '/' and i + 1 < n and text[i + 1] == '/':
            while i < n and text[i] != '\n':
                out[i] = ' '
                i += 1
            continue
        if c == '/' and i + 1 < n and text[i + 1] == '*':
            depth = 0
            while i < n:
                if text.startswith('/*', i):
                    depth += 1
                    out[i] = out[i + 1] = ' '
                    i += 2
                    continue
                if text.startswith('*/', i):
                    depth -= 1
                    out[i] = out[i + 1] = ' '
                    i += 2
                    if depth == 0:
                        break
                    continue
                if text[i] != '\n':
                    out[i] = ' '
                i += 1
            continue
        if c == '"':
            out[i] = ' '
            i += 1
            while i < n:
                if text[i] == '\\':
                    out[i] = ' '
                    if i + 1 < n:
                        out[i + 1] = ' '
                    i += 2
                    continue
                if text[i] == '"':
                    out[i] = ' '
                    i += 1
                    break
                if text[i] != '\n':
                    out[i] = ' '
                i += 1
            continue
        i += 1
    return ''.join(out)


failures = []


def need(cond, msg):
    if not cond:
        failures.append(msg)


# ── 1. the write path registers pending work (no model call inline) ──────
repo = read(f"{APP}/data/repository/MemoryRepository.kt")
need(repo is not None, "MemoryRepository.kt missing")
if repo:
    code = code_only(repo)
    need("onDailyLogWritten" in code,
         "MemoryRepository has no onDailyLogWritten hook — a daily-log write "
         "cannot start the loop's wait clock")
    m = re.search(r"fun writeMemory\(", code)
    need(m is not None, "writeMemory( not found — probe ROT")
    if m:
        body = code[m.start():m.start() + 4000]
        need("onDailyLogWritten" in body,
             "writeMemory does not invoke onDailyLogWritten — the event "
             "trigger is not wired to the write path")
        need("ProviderExecutionGateway" not in body and "modelCall" not in body,
             "writeMemory reaches a model call inline — a write must only "
             "register local work")

# ── 2. the loop exists, is locked, and calls the gateway ─────────────────
runner = read(f"{APP}/workspace/MemoryMaintenanceRunner.kt")
need(runner is not None, "MemoryMaintenanceRunner.kt missing")
if runner:
    code = code_only(runner)
    need("Mutex()" in code, "runner has no Mutex — manual and automatic writes can interleave")
    need("lock.withLock" in code, "runner does not take its lock")
    need("runManual" in code, "runner has no manual entry point")
    need("formClaim" in code, "runner never forms a claim — no fencing")
    need("staleSources" in code, "runner never re-checks source hashes before publishing")
    need("MemoryMaintenanceModel.validate" in code, "runner never validates the model answer")
    need("MemoryRollupDocument.withCommit" in code,
         "runner does not write the ledger/rules document — publish would "
         "leave coverage unknown")
    # Publish and budget state both go through a private sibling-temp atomic replace.
    fileOps = read(f"{APP}/workspace/MemoryMaintenanceFileOps.kt") or ""
    need("MemoryMaintenanceFileOps::replace" in runner and
         "File.createTempFile" in fileOps and "ATOMIC_MOVE" in fileOps and
         "REPLACE_EXISTING" in fileOps,
         "maintenance writes must use the strict atomic replacement helper")
    # The batch is bounded through the policy — the claim is formed by the
    # model, which is where takeBatch lives (checked in group 2b).
    need("formClaim" in code, "runner never forms a claim")

# ── 2b. the model bounds the batch and fences publishes ──────────────────
model = read(f"{APP}/workspace/MemoryMaintenanceModel.kt")
need(model is not None, "MemoryMaintenanceModel.kt missing")
if model:
    code = code_only(model)
    need("MemoryMaintenancePolicy.takeBatch" in code,
         "formClaim does not bound the batch through the policy — one batch "
         "could carry an unbounded corpus")
    need("claim.generation != state.generation" in code,
         "staleSources does not fence on generation — a late result of a "
         "superseded batch could publish")
    need("MAX_RULE_CHARS" in code or "MAX_RULES_BYTES" in code,
         "validate has no per-rule / total budget")

# ── 3. the host goes through the ONE provider path ───────────────────────
host = read(f"{APP}/workspace/MemoryMaintenanceHost.kt")
need(host is not None, "MemoryMaintenanceHost.kt missing")
if host:
    code = code_only(host)
    need("ProviderExecutionGateway.send(" in code,
         "host does not dispatch through ProviderExecutionGateway — the "
         "maintenance loop must not build its own HTTP path")
    need("ProviderFactory" not in code and "OkHttp" not in code,
         "host constructs a provider / HTTP client itself")
    need("ThinkingLevel.OFF" in code, "host does not pin thinking off")
    need("tools" not in code.lower().replace("notools", ""),
         "host offers tools to a JSON-only call")
    # [fix after CI run 47047997827] A gateway call site that does not record
    # into the cost ledger spends the user's tokens invisibly. The JVM suite
    # catches this structurally (InternalUsageWiringTest), but that test needs
    # the source tree, so the probe carries the same arm — a future call site
    # added here is then caught by BOTH the probe and CI instead of only CI.
    need("InternalUsageRecorder.record(" in code,
         "host calls the gateway without recording into the cost ledger — its "
         "tokens would be invisible on the usage page")
    need("InternalUsageSources.MEMORY_MAINTENANCE" in code,
         "host records under some other source id — the maintenance spend must "
         "have its own row")
    need("withTimeout(" in code and "CALL_DEADLINE_MS" in code,
         "host has no per-call deadline of its own — a worker that never "
         "answers would hold the batch claim instead of being recorded as "
         "'attempted, outcome unknown'")

# ── 4. the app wires the loop to a real execution opportunity ────────────
app = read(f"{APP}/MinisApp.kt")
need(app is not None, "MinisApp.kt missing")
if app:
    code = code_only(app)
    need("runMemoryMaintenanceIfDue" in code, "MinisApp has no maintenance entry point")
    need("onActivityResumed" in code, "MinisApp registers no lifecycle hook")
    m = re.search(r"onActivityResumed\([^)]*\)\s*\{", code)
    need(m is not None, "onActivityResumed body not found — probe ROT")
    if m:
        body = code[m.end():m.end() + 1200]
        need("runMemoryMaintenanceIfDue" in body,
             "the resume hook does not run maintenance — the loop would never "
             "get an execution opportunity")
    need("noteDailyLogWritten" in code,
         "MinisApp does not connect the write hook")

# ── 5. the settings screen owns the model choice ─────────────────────────
screen = read(f"{APP}/ui/settings/MemoryManagementScreen.kt")
need(screen is not None, "MemoryManagementScreen.kt missing")
if screen:
    code = code_only(screen)
    need("MemoryMaintenanceSection" in code, "settings screen has no maintenance section")
    need("memoryMaintenancePrimaryEntryId" in code,
         "settings screen does not read/write the maintenance primary id")
    need("memoryMaintenanceAiEnabled" in code,
         "settings screen does not own the AI consent switch")
    need("compactModelEntryId" not in code,
         "the maintenance section borrows the compaction model — it must have "
         "its own choice")
    need("registerOnSharedPreferenceChangeListener" in code,
         "the section does not re-read external writes")

# ── 6. the injected prompt is the rules body ─────────────────────────────
if repo:
    code = code_only(repo)
    m = re.search(r"fun loadRollupFragment\(", code)
    need(m is not None, "loadRollupFragment( not found — probe ROT")
    if m:
        body = code[m.start():m.start() + 3000]
        projection = read(f"{APP}/workspace/MemoryRuleProjection.kt") or ""
        need("loadRollupView()?.fragment" in body and "MemoryRuleProjection.project" in code and
             "MemoryRollupDocument.injectableBody" in projection,
             "loadRollupFragment must reach the complete-entry rules-only projection, not raw metadata")

# ── 7. the manual tool goes through the same loop ────────────────────────
execu = read(f"{APP}/ui/chat/ChatToolExecutors.kt")
need(execu is not None, "ChatToolExecutors.kt missing")
if execu:
    code = code_only(execu)
    need("maintenance" in code, "the rollup executor has no maintenance parameter")
    need("runManual" in code or "maintenance()" in code,
         "the rollup executor never reaches the loop")
    need("memoryToolDisabledMessage(memoryEnabled)" in code,
         "the memory switch gate was removed from the rollup executor")

wrapper = read(f"{APP}/ui/chat/ChatPromptAndTools.kt")
if wrapper:
    code = code_only(wrapper)
    need("MemoryMaintenanceHost.runManual()" in code and "MemoryMaintenanceHost.runner" not in code,
         "the ChatViewModel wrapper must use the shared owner, not construct another runner")
    need("runManual" in code, "the wrapper never runs the manual path")
    need("_memoryEnabled.value" in code,
         "the wrapper no longer forwards the live memory switch")

# ── 8. backup round-trips the new fields ─────────────────────────────────
backup = read(f"{APP}/backup/ConfigBackup.kt")
if backup:
    code = code_only(backup)
    need("runtime.memoryMaintenancePrimaryEntryId" in backup,
         "backup remap does not carry the maintenance primary — a restore "
         "would leave a dangling model id")
    need("runtime.memoryMaintenanceFallbackEntryIds" in backup,
         "backup remap does not carry the maintenance fallback list")

builtins = read(f"{APP}/config/ConfigBuiltins.kt")
if builtins:
    code = code_only(builtins)
    need("runtime.memoryMaintenanceAiEnabled" in builtins,
         "the AI consent is not registered as a config field — backup would "
         "not carry it and minis-config could not inspect it")

if failures:
    print("FAIL: memory maintenance wiring")
    for f in failures:
        print("  - " + f)
    sys.exit(1)
print("OK: memory maintenance wiring (write hook → loop → gateway → validate → publish → prompt)")
sys.exit(0)
