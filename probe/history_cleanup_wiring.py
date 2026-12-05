#!/usr/bin/env python3
"""Finite history cleanup wiring only; behavior tests remain the primary evidence."""
from pathlib import Path
import sys
r=Path(__file__).resolve().parents[1]
a=r/'src/android/app/src/main/java/com/rikkaminis/app'
checks={
 'cli formal dispatch': ('sandbox/offload/SessionsOffloadHandler.kt', ['"candidates" ->', '"delete" -> cmdHistoryDelete', 'sessionHistoryArgumentsProblem', 'currentCallContext()']),
 'transaction final recheck': ('data/db/ChatDao.kt', ['@Transaction\n    suspend fun deleteColdHistory', 'SessionHistoryPolicy.protection(row.metadata()', 'deleteCompactMarkers(id)', 'deleteMessages(id)', 'deleteSession(id)']),
 'vm shared monitor': ('ui/chat/ChatViewModelStore.kt', ['SessionHistoryGate(this)', 'historyGate.acquire(', 'historyGate.available(key)']),
 'headless cache admission': ('debug/HeadlessChatRunner.kt', ['historyGate.admit(sessionId, "headless_owner")']),
 'shell admission': ('sandbox/ExecutionCoordinator.kt', ['historyGate.beginUse(sessionId, "shell_owner")']),
 'pty admission': ('sandbox/TerminalSession.kt', ['historyGate.beginUse(sessionId, "pty_owner")']),
 'browser bind admission': ('browser/BrowserTabPool.kt', ['historyGate.beginUse(sessionId, "browser_owner")', 'historyGate.beginUse(input.sessionId ?: sessionId']),
 'recovery admission': ('sandbox/offload/PartialStreamRecovery.kt', ['historyGate.beginUse(sessionId, "recovery_owner")']),
 'shortcut admission': ('data/repository/WebAppShortcutRepository.kt', ['historyGate.beginUse(scopeContext, "shortcut_owner")']),
 'rootfs real conflict key': ('sandbox/offload/SessionHistoryAccess.kt', ['runBootTransaction', 'runtimeProtection', 'probeLiveness', 'HeadlessChatRunner.forget', 'ChatViewModelStore.release', 'invalidateStorageSnapshot()']),
 'live ownership not ledger': ('sandbox/offload/SessionHistoryAccess.kt', ['hasLiveShell', 'hasLiveTerminal', 'hasActiveWorkFor', 'workerSnapshot()']),
 'delegate preflight before db': ('sandbox/offload/SessionHistoryAccess.kt', ['delegate.healthy()', 'file_delegate_unavailable']),
 'preflight shares argv': ('sandbox/SessionHistoryFileDelegate.kt', ['fun healthy()', 'run("/bin/busybox true")', 'private fun run(shellCommand: String)']),
 'unconditional prompt': ('ui/chat/ChatPromptAndTools.kt', ['${SessionHistoryPrompt.BULLET}', 'append(base)']),
 'durable phase': ('data/SessionHistoryCleanup.kt', ['it.fd.sync()', 'ATOMIC_MOVE', '"prepared"', '"committed"', 'finally { ports.invalidate() }']),
 'no caller shell delegate': ('sandbox/SessionHistoryFileDelegate.kt', ['PROOT_L2S_DIR', ':/__minis_history', 'ProcessBuilder(argv)', 'files.gone(current)']),
}
failed=[]
for name,(rel,needles) in checks.items():
 s=(a/rel).read_text()
 for n in needles:
  if n not in s:failed.append(name+': '+n)
# The prompt must be in static base before its closure, not a conditional feature fragment.
p=(a/'ui/chat/ChatPromptAndTools.kt').read_text()
if not p.index('val base = identitySection') < p.index('${SessionHistoryPrompt.BULLET}') < p.index('// Match iOS order exactly:'):
 failed.append('prompt outside unconditional base')
d=(a/'sandbox/SessionHistoryFileDelegate.kt').read_text()
for forbidden in ['ExecutionCoordinator.execute(', 'buildProotCommand(', 'bindMounts.entries', 'customEnvironment']:
 if forbidden in d:failed.append('unsafe delegate dependency '+forbidden)

# The cleanup entry point gained a bounded-batch parameter; a defaulted parameter
# placed before the trailing lambda is exactly how the first CI push failed to
# compile (`run(ids, dryRun, cancelled)` bound the lambda to a Long).
# `runCatching { Unit }` must be read with isSuccess: getOrDefault(false) on a
# Result<Unit> infers Unit and fails the production compile.
_del=(a/'sandbox/SessionHistoryFileDelegate.kt').read_text()
if 'runCatching { prepareProot() }.getOrDefault' in _del:
 failed.append('healthy(): Result<Unit> cannot use getOrDefault(false)')
if 'runCatching { prepareProot() }.isSuccess' not in _del: failed.append('healthy(): preflight must read isSuccess')
cleanup=(a/'data/SessionHistoryCleanup.kt').read_text()
sig=cleanup[cleanup.index('suspend fun run('):]
sig=sig[:sig.index('): List<Result>')]
if not sig.rstrip().endswith('cancelled: () -> Boolean'):
 failed.append('run(): cancelled must be the LAST parameter')
import re as _re
for rel in ['sandbox/offload/SessionHistoryAccess.kt']:
 for line in (a/rel).read_text().splitlines():
  if '.run(ids' not in line: continue
  named = 'cancelled =' in line
  if not (line.rstrip().endswith('cancelled)') or named):
   failed.append(rel+': cleanup call must pass cancelled last/named')
  # A defaulted Long sits BEFORE the trailing lambda; omitting it binds the
  # lambda to the Long position (the second CI compile failure).
  if not named and not _re.search(r'\d[\d_]*L\s*,', line):
   failed.append(rel+': cleanup call must pass the bounded duration before the lambda')

if failed:
 print('\n'.join('FAIL '+f for f in failed));sys.exit(1)
print(f'history_cleanup_wiring: {len(checks)} checks PASS')
