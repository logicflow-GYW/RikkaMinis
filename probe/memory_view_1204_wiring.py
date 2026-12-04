#!/usr/bin/env python3
"""C wiring probe; read-only. Each predicate has a distinct negative arm."""
import re, sys
from pathlib import Path
R = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[1]
sys.path.insert(0, str(R/'scripts/scan'))
from _kotlin_valueflow import code_view
from _kotlin_ast import match_bracket
P = R/'src/android/app/src/main/java/com/rikkaminis/app'
raw = {k:(P/v).read_text() for k,v in {
    'repo':'data/repository/MemoryRepository.kt','prompt':'ui/chat/ChatPromptAndTools.kt',
    'projection':'workspace/MemoryRuleProjection.kt','search':'workspace/MemoryRuleSearch.kt',
    'tools':'tools/AgentTools.kt'}.items()}
c = {k:code_view(v) for k,v in raw.items()}
checks = {}
checks['projection-shared-read'] = 'MemoryRuleProjection.project(content, maxBytes)' in c['repo'] and 'loadRollupView()?.fragment' in c['repo']
checks['frozen-body-api'] = 'MemoryRollupDocument.injectableBody(masked)' in c['projection']
identity_at = c['projection'].find('MemoryRuleIdentity.canonicalText(')
identity_open = c['projection'].find('(', identity_at)
identity_close = match_bracket(c['projection'], identity_open)
identity_args = c['projection'][identity_open+1:identity_close]
checks['identity-shared'] = 'MemoryRuleIdentity.idFor(text)' in c['projection'] and re.fullmatch(r'\s*block\.joinToString\(\s*"\s*"\s*\)\s*', identity_args) is not None
checks['whole-entry-budget'] = 'used.toLong() + cost <= cap' in c['projection'] and 'bytes(render(emptyList()))' in c['projection']
checks['round-robin'] = 'for (entry in roundRobin(entries))' in c['projection'] and not re.search(r'return\s+groups\.', c['projection'])
checks['no-tail-slicing'] = not re.search(r'rollupTailAtBoundary|headDropped|\.takeLast\(', c['projection']) and 'rollupTailAtBoundary' not in c['repo']
# F-C1: the writer's one-level continuation indent must be undone exactly once,
# inside the bullet path, and never applied to legacy blocks.
checks['continuation-indent-undone'] = ('if (bulletBlock && line.startsWith("  ")) line.substring(2) else line' in c['projection']
    and c['projection'].count('continuation(line, isBullet)') == 3)
checks['legacy-block-untouched'] = 'if (line.startsWith("  ")) line.substring(2) else line' not in c['projection']
checks['rollup-keywords-only'] = re.search(r'if \(scope == "all" && keywordList.isNotEmpty\(\)\)', raw['repo']) is not None and 'MemoryRuleSearch.searchEntries(' in c['repo']
checks['search-shared-parse'] = 'MemoryRuleProjection.parse(raw)' in c['search'] and 'MemoryRuleProjection.parse(content)' in c['repo']
checks['memory-off-read-gate'] = all(f'if (memoryOn) memoryRepository?.{name}() else null' in c['prompt'] for name in ('loadRollupFragment','loadGlobalMemoryFragment','loadRecentDailyMemoryFragment','dailyLogRollupMetrics'))
append = raw['prompt'].split('if (rollupFragment != null) {',1)[-1].split('}',1)[0]
checks['no-unbudgeted-wrapper'] = append.strip() == 'append(rollupFragment)'
checks['memory-off-tool-schema'] = re.search(r'if\s*\(memoryEnabled\)', c['tools']) is not None
for name, ok in checks.items(): print(('PASS' if ok else 'FAIL')+' '+name)
print(f'Summary: {sum(checks.values())} passed, {len(checks)-sum(checks.values())} failed')
sys.exit(0 if all(checks.values()) else 1)
