#!/usr/bin/env python3
"""B-specific source wiring checks; intentionally unregistered during parallel work."""
import argparse
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[2]
LIFECYCLE = 'src/android/app/src/main/java/com/rikkaminis/app/ui/chat/ChatSessionLifecycle.kt'
SANITIZE = 'src/android/app/src/main/java/com/rikkaminis/app/ui/chat/SanitizeAgentHistory.kt'
TEST = 'src/android/app/src/test/java/com/rikkaminis/app/ui/chat/CompactSliceRepairDeepChainTest.kt'


def check(root):
    required = [LIFECYCLE, SANITIZE, TEST]
    missing = [p for p in required if not (root / p).is_file()]
    if missing:
        return ['missing required source: ' + p for p in missing]
    life = (root / LIFECYCLE).read_text()
    san = (root / SANITIZE).read_text()
    test = (root / TEST).read_text()
    problems = []
    def body(text, marker, next_marker):
        start = text.find(marker)
        if start < 0:
            problems.append('missing function ' + marker)
            return ''
        end = text.find(next_marker, start + len(marker))
        if end < 0:
            problems.append('missing next function ' + next_marker)
            return ''
        return text[start:end]
    repair = body(life, 'internal fun repairSliceShape(', 'private fun slicePartsOf(')
    repair_code = repair[repair.find('{') + 1:repair.rfind('}')]
    if 'MAX_SLICE_REPAIR_PASSES' in repair_code or re.search(r'while\s*\(\s*true\s*\)', repair_code):
        problems.append('fixed/unbounded retry loop still present')
    for token in ['originalMessages', 'originalParts', 'originalToolUses', 'maxPasses',
                  'messages.toList()', 'sanitizeAgentHistoryMessages(messages)',
                  'normalizeSliceRoleAlternation(messages)', 'messages == before',
                  'throw IllegalStateException']:
        if token not in repair_code:
            problems.append('repair missing progress/termination token: ' + token)
    if 'sanitizeAgentHistoryMessages(messages)' not in life:
        problems.append('production slice path does not wire repair')
    san_body = body(san, 'internal fun sanitizeAgentHistoryMessagesImpl(', '/**\n * [T-consecutive-user-bridge]')
    if 'allToolUseIds' in san_body:
        problems.append('global tool-use membership is still used')
    for token in ['iter.previousIndex() - 1', 'ownerIds', 'validResults + parts',
                  'ToolResult', 'imageParts.isEmpty()', 'audioParts.isEmpty()',
                  'hasRealResultLaterInRound(messages, i + 1, id)', 'unresolvedIds']:
        if token not in san_body:
            problems.append('sanitizer missing adjacency/order/payload guard: ' + token)
    if 'while (pass < maxPasses)' not in repair_code:
        problems.append('input-derived finite loop missing')
    for token in ['fiveLevelChain()', 'tenLevelChain()', 'hundredLevelChain()',
                  'everyDepthThroughOneHundred()', 'legalTextAndToolHistoryIsObjectIdentical',
                  'globallyMatchingButNonAdjacentResultIsRemoved',
                  'attachmentOnlyUserIsNotAnEmptyOrphan', 'placeholderPreservesUserTextAndIsIdempotent',
                  'aRealResultSeparatedByAUserRowNeverCoexistsWithAPlaceholder',
                  'anUnrelatedEarlierAssistantDoesNotOwnTheResult',
                  'aResultSeparatedByAUserRowFromItsOwnerIsKept']:
        if token not in test:
            problems.append('missing behavioural test ' + token)
    return problems


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('repo', nargs='?', type=Path, default=ROOT)
    ap.add_argument('--selftest', action='store_true')
    args = ap.parse_args()
    if args.selftest:
        good = check(args.repo)
        badroot = Path('/tmp/no-such-b-repo')
        if good or not check(badroot):
            print('SELFTEST_FAIL: expected clean tree pass and empty tree fail')
            return 1
        print('SELFTEST_PASS: clean production wiring caught in deleted-source negative control')
        return 0
    problems = check(args.repo)
    if problems:
        print('COMPACT_SLICE_TERMINATION_FAIL')
        for p in problems: print(' -', p)
        return 1
    print('COMPACT_SLICE_TERMINATION_OK')
    return 0

if __name__ == '__main__':
    sys.exit(main())
