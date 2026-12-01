#!/usr/bin/env python3
"""A-only static wiring gate. Candidate tree source is authoritative."""
import argparse
import re
from pathlib import Path
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from _kotlin_lexer import mask_code

REL = Path('src/android/app/src/main/java/com/rikkaminis/app/sandbox/NativeOffload.kt')
TEST = Path('src/android/app/src/test/java/com/rikkaminis/app/sandbox/OffloadSocketMonitorSnapshotTest.kt')
MARKER = 'OFFLOAD_MONITOR_SNAPSHOT_SELFTEST=PASS'


def check(root):
    src = (root / REL).read_text()
    masked = mask_code(src)
    a = masked.index('internal class OffloadSocketMonitor')
    b = masked.index('internal fun socketPeerAlive', a)
    body = masked[a:b]
    start = body[body.index('fun start()'):body.index('fun stop()')]
    stop = body[body.index('fun stop()'):body.index('fun watch(')]
    test = (root / TEST).read_text()
    checks = {
        'COW collection': 'CopyOnWriteArrayList<Entry>()' in body,
        'native iterator': 'for (entry in entries)' in start,
        'no optimized start snapshot': not re.search(r'entries\s*\.\s*toList\s*\(\)', start),
        'locked stop snapshot preserved': bool(re.search(r'val copy\s*=\s*entries\s*\.\s*toList\s*\(\)', stop)),
        'no catch-all': 'catch (Throwable' not in body,
        'writer lock retained': 'synchronized(lock)' in body and 'entries.removeAll' in body,
        'actual monitor test': 'monitor.start()' in test and 'singleConnectionCompletionBetweenSnapshotAndVisitDoesNotCrashActualMonitor' in test,
        'reverse cancellation tests': 'shutdownDuringProbeCancelsOnceAndStopIsIdempotent' in test and 'slowLiveProbeDoesNotBlockForgetOrWatchAndDoesNotCancel' in test,
        'source-bound test': 'SnapshotGate' in test and 'CopyOnWriteArrayList' in test,
    }
    bad = [k for k, ok in checks.items() if not ok]
    print(MARKER)
    for k, ok in checks.items(): print(('PASS ' if ok else 'FAIL ') + k)
    if bad: print('violations:', ', '.join(bad)); return 1
    return 0


def selftest():
    with tempfile.TemporaryDirectory() as d:
        root = Path(d)
        (root / REL.parent).mkdir(parents=True)
        (root / TEST.parent).mkdir(parents=True)
        good = '''internal class OffloadSocketMonitor {
 private val entries = java.util.concurrent.CopyOnWriteArrayList<Entry>()
 fun start() { for (entry in entries) {} }
 fun stop() { val copy = entries.toList() }
 fun watch() { synchronized(lock) {} }
 fun forget() { synchronized(lock) { entries.removeAll { true } } }
}
internal fun socketPeerAlive(fd: java.io.FileDescriptor): Boolean = true
'''
        test = '''class X { fun singleConnectionCompletionBetweenSnapshotAndVisitDoesNotCrashActualMonitor() { monitor.start() }
 fun shutdownDuringProbeCancelsOnceAndStopIsIdempotent() {}
 fun slowLiveProbeDoesNotBlockForgetOrWatchAndDoesNotCancel() {}
 class SnapshotGate: CopyOnWriteArrayList<Any>() }
'''
        (root / REL).write_text(good); (root / TEST).write_text(test)
        if check(root): return 1
        for name, bad, should_fail in [
            ('restore defective snapshot', 'for (entry in entries.toList())', 'no optimized start snapshot'),
            ('skip all monitor entries', 'for (entry in emptyList<Entry>())', 'native iterator'),
            ('remove locked stop snapshot', 'fun stop() { val copy = emptyList<Entry>() }', 'locked stop snapshot preserved'),
        ]:
            (root / REL).write_text(good.replace('for (entry in entries) {}', bad if name != 'remove locked stop snapshot' else 'for (entry in entries) {}').replace('fun stop() { val copy = entries.toList() }', bad if name == 'remove locked stop snapshot' else 'fun stop() { val copy = entries.toList() }'))
            if check(root) == 0:
                print('FAIL mutation not caught:', name); return 1
            print('PASS mutation caught:', name, 'via', should_fail)
        return 0


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('root', nargs='?', type=Path)
    ap.add_argument('--selftest', action='store_true')
    args = ap.parse_args()
    raise SystemExit(selftest() if args.selftest else check(args.root or Path.cwd()))
