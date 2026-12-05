#!/usr/bin/env python3
"""Real PRoot unlink via the history delegate's exact argv and owned path shape.

Run only on the untraced CI host, using the source-built fork from its native
regression step. Synthetic files only; never a device database or user tree.
This witnesses the native process/path contract, not Android ProcessBuilder.
"""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

repo = Path(__file__).resolve().parents[2]
source = (repo / 'src/android/app/src/main/java/com/rikkaminis/app/sandbox/SessionHistoryFileDelegate.kt').read_text()
argv_source = source.split('val argv = listOf(', 1)[1].split('\n        )', 1)[0]
# Refuse to let a production argument change silently stale this replay.
expected = '''
            manager.prootBinary.absolutePath, "-0", "--link2symlink", "--kill-on-exit",
            "-r", manager.rootfsDir.canonicalPath,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "${filesRoot.absolutePath}:/__minis_history",
            "-w", "/", "/bin/sh", "-c", shellCommand,'''
assert argv_source == expected, 'production delegate argv changed; update behavior replay explicitly'
log = Path(sys.argv[1]).read_text()
paths = re.findall(r'^   (/\S+/proot)$', log, re.M)
assert len(paths) == 1 and Path(paths[0]).is_file(), 'source-built proot path missing/ambiguous'
proot = paths[0]
with tempfile.TemporaryDirectory(prefix='history-delegate-') as scratch:
    root = Path(scratch)
    files = root / 'files'
    backing = root / 'backing'
    tmp = root / 'tmp'
    for path in [files, backing, tmp]:
        path.mkdir()
    sid = '11111111-1111-4111-8111-111111111111'
    other = '22222222-2222-4222-8222-222222222222'
    def run(command):
        argv = [proot, '-0', '--link2symlink', '--kill-on-exit', '-r', '/',
                '-b', '/dev', '-b', '/proc', '-b', '/sys',
                '-b', str(files) + ':/__minis_history', '-w', '/', '/bin/sh', '-c', command]
        env = {'PATH': '/bin:/usr/bin', 'HOME': '/', 'PROOT_TMP_DIR': str(tmp), 'PROOT_L2S_DIR': str(backing)}
        p = subprocess.run(argv, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=60)
        assert p.returncode == 0, 'delegate process failed: ' + p.stdout.decode(errors='replace')[-2000:]
    run('/bin/busybox true')
    # One faked hard-link chain spans two sessions; plain symlink must not
    # traverse into shared. Removing one name must not destroy the survivor.
    run(f'''set -e
mkdir -p /__minis_history/minis-sessions/{sid}/workspace /__minis_history/minis-sessions/{other}/workspace /__minis_history/shared /__minis_history/media/2026/01/02/{sid} /__minis_history/browser_tabs
printf survivor > /__minis_history/minis-sessions/{sid}/workspace/original
ln /__minis_history/minis-sessions/{sid}/workspace/original /__minis_history/minis-sessions/{other}/workspace/keep
printf shared > /__minis_history/shared/keep
ln -s /__minis_history/shared /__minis_history/minis-sessions/{sid}/workspace/shared-link
printf media > /__minis_history/media/2026/01/02/{sid}/image
printf tabs > /__minis_history/browser_tabs/{sid}.json''')
    assert list(backing.iterdir()), 'fixture did not create a counted L2S chain'
    run(f"/bin/busybox rm -rf -- '/__minis_history/minis-sessions/{sid}' '/__minis_history/media/2026/01/02/{sid}' '/__minis_history/browser_tabs/{sid}.json'")
    assert not (files/'minis-sessions'/sid).exists()
    assert not (files/'media/2026/01/02'/sid).exists()
    assert not (files/'browser_tabs'/f'{sid}.json').exists()
    assert (files/'shared/keep').read_text() == 'shared'
    run(f"test \"$(cat /__minis_history/minis-sessions/{other}/workspace/keep)\" = survivor")
    assert list(backing.iterdir()), 'first unlink incorrectly destroyed the survivor backing'
    run(f"/bin/busybox rm -rf -- '/__minis_history/minis-sessions/{other}'")
    assert not list(backing.iterdir()), 'last unlink left orphaned backing files'
print('history_delegate_e2e: preflight, exact argv/env, 3 owned roots, cross-session survivor, shared sentinel, final backing cleanup PASS')
