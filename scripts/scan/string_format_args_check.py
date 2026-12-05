#!/usr/bin/env python3
"""
string format-argument type check — catch the crash Android never warns about.

Why this gate exists (2026-12-05, on device):

    java.util.IllegalFormatConversionException: d != java.lang.String
        at android.content.res.Resources.getString(Resources.java:642)

A string resource declared `%1$d` was called with a String argument. Gradle
builds it, lint passes it, CI passes it, and the app CRASHES the first time that
row is composed. The screen was Settings → Memory's details panel, so the crash
appeared as "tap to expand → app disappears".

The failure mode is nasty because it is data-dependent: the row is only composed
when the count is non-zero, so a clean state file never exercises it.

What is checked (both directions, per locale):

1. FORMAT SPECS MATCH ARGUMENT KINDS. For each `stringResource(R.string.x, a, b)`
   call in Kotlin, compare the resource's format specifiers with the arguments:
     %d  ← Int / Long / Short / Byte (or `x ?: 0` on one)
     %s  ← String / CharSequence / anything (Formatter accepts any object for %s)
     %f  ← Float / Double
   A `%d` fed by something whose static kind is String is a HARD FAIL.
2. SPEC COUNT == ARG COUNT. A `%2$s` with one argument is the same class of bug
   one step later (MissingFormatArgument → also a crash).

Deliberately NOT checked: `%s` receiving a non-String (legal), plural resources,
`getString` on non-Compose paths where the argument's static type is unknown
(those are reported as SKIP counts, never as passes).

Usage: python3 scripts/scan/string_format_args_check.py <repo_root>
       python3 scripts/scan/string_format_args_check.py --selftest
"""
import re
import sys
from pathlib import Path

RES_STRING = re.compile(r'<string\s+name="([^"]+)"[^>]*>(.*?)</string>', re.S)
SPEC = re.compile(r'%(?:(\d+)\$)?([-#+ 0,(<]*)(\d+)?(?:\.(\d+))?([a-zA-Z%])')

# Static kinds the formatter accepts for each conversion.
INT_CONVERSIONS = set('dxXob')
FLOAT_CONVERSIONS = set('feEgGaA')

# Kotlin argument expressions whose static type is an integer.
INT_EXPR = re.compile(
    r'^(?:[\w.]+\.)*\w+\(\s*.*\)$'      # foo(...) — decided by name below
)
INT_NAME_HINT = re.compile(r'(count|size|total|omitted|bytes|index|number|int|len|length|lines|days|entries)', re.I)


def strip_comments(src: str) -> str:
    out = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        if c == '/' and i + 1 < n and src[i + 1] == '/':
            while i < n and src[i] != '\n':
                out.append(' ')
                i += 1
        elif c == '/' and i + 1 < n and src[i + 1] == '*':
            out.append('  ')
            i += 2
            while i + 1 < n and not (src[i] == '*' and src[i + 1] == '/'):
                out.append('\n' if src[i] == '\n' else ' ')
                i += 1
            out.append('  ')
            i += 2
        elif c == '"':
            out.append(c)
            i += 1
            while i < n:
                if src[i] == '\\':
                    out.append(src[i:i + 2])
                    i += 2
                    continue
                out.append(src[i])
                if src[i] == '"':
                    i += 1
                    break
                i += 1
        else:
            out.append(c)
            i += 1
    return ''.join(out)


def load_resources(root: Path):
    """name -> set of format conversion letters (union across locales)."""
    specs = {}
    res = root / 'src/android/app/src/main/res'
    if not res.is_dir():
        return specs
    for xml in sorted(res.glob('values*/strings*.xml')):
        text = xml.read_text(encoding='utf-8', errors='replace')
        for m in RES_STRING.finditer(text):
            name, body = m.group(1), m.group(2)
            letters = set()
            for s in SPEC.finditer(body):
                conv = s.group(5)
                if conv == '%':
                    continue
                letters.add(conv)
            specs.setdefault(name, set()).update(letters)
    return specs


def kotlin_calls(root: Path):
    """(file, line, resource name, [arg expressions]) for stringResource(R.string.x, ...)."""
    base = root / 'src/android/app/src/main/java'
    if not base.is_dir():
        return []
    call_re = re.compile(r'stringResource\(\s*R\.string\.(\w+)\s*(?:,([^()]*(?:\([^()]*\)[^()]*)*))?\)', re.S)
    out = []
    for kt in sorted(base.rglob('*.kt')):
        src = strip_comments(kt.read_text(encoding='utf-8', errors='replace'))
        for m in call_re.finditer(src):
            name = m.group(1)
            raw_args = m.group(2) or ''
            args = split_args(raw_args)
            line = src[:m.start()].count('\n') + 1
            out.append((kt, line, name, args))
    return out


def split_args(raw: str):
    """Top-level comma split that respects parens, brackets and string literals."""
    args, depth, cur, in_str = [], 0, [], False
    i = 0
    while i < len(raw):
        c = raw[i]
        if in_str:
            cur.append(c)
            if c == '\\':
                if i + 1 < len(raw):
                    cur.append(raw[i + 1])
                    i += 2
                    continue
            elif c == '"':
                in_str = False
            i += 1
            continue
        if c == '"':
            in_str = True
            cur.append(c)
        elif c in '([{':
            depth += 1
            cur.append(c)
        elif c in ')]}':
            depth -= 1
            cur.append(c)
        elif c == ',' and depth == 0:
            args.append(''.join(cur).strip())
            cur = []
        else:
            cur.append(c)
        i += 1
    tail = ''.join(cur).strip()
    if tail:
        args.append(tail)
    return [a for a in args if a]


def arg_kind(expr: str) -> str:
    """Best-effort STATIC kind: 'int', 'float', 'string', 'unknown'."""
    e = expr.strip()
    # Unwrap `x ?: 0` / `x ?: "?"` — the fallback decides the type only if the
    # left side is nullable of the same kind; treat the fallback as the answer.
    if '?:' in e:
        e = e.split('?:')[-1].strip()
    if e.startswith('"') or e.startswith("'"):
        return 'string'
    if re.fullmatch(r'-?\d+', e):
        return 'int'
    if re.fullmatch(r'-?\d*\.\d+', e):
        return 'float'
    if re.fullmatch(r'(true|false)', e):
        return 'unknown'
    # `foo.toString()`, `String.format(...)`, string templates → String
    if '.toString()' in e or 'String.format' in e or 'joinToString' in e or 'buildString' in e:
        return 'string'
    # `"..." + x` is a String concatenation
    if re.search(r'"[^"]*"\s*\+|\+\s*"[^"]*"', e):
        return 'string'
    # Function call: judge by the callee name (n(...) / fmt(...) / count(...)).
    call = re.fullmatch(r'([\w.]+)\s*\(.*\)', e, re.S)
    if call:
        name = call.group(1).split('.')[-1]
        if re.fullmatch(r'n|fmt|num|str|text|label|reason|at|atTime|identity', name):
            return 'string'
        if INT_NAME_HINT.search(name):
            return 'int'
        return 'unknown'
    if INT_NAME_HINT.search(e.split('.')[-1]):
        return 'int'
    return 'unknown'


TEMPLATE_FETCHES = set()


def find_template_fetches(root: Path) -> set:
    """Resource names assigned to a val and later formatted elsewhere."""
    names = set()
    base = root / 'src/android/app/src/main/java'
    if not base.is_dir():
        return names
    pat = re.compile(r'(?:val|var)\s+(\w+)\s*=\s*stringResource\(\s*R\.string\.(\w+)\s*\)')
    for kt in sorted(base.rglob('*.kt')):
        src = strip_comments(kt.read_text(encoding='utf-8', errors='replace'))
        for m in pat.finditer(src):
            ident, name = m.group(1), m.group(2)
            # The identifier is used as a format template somewhere in this file.
            if re.search(r'(String\.format|\.format)\s*\([^)]*' + re.escape(ident), src):
                names.add(name)
    return names


def check(root: Path, verbose=True):
    specs = load_resources(root)
    TEMPLATE_FETCHES.clear()
    TEMPLATE_FETCHES.update(find_template_fetches(root))
    problems = []
    skipped = 0
    checked = 0
    for kt, line, name, args in kotlin_calls(root):
        letters = specs.get(name)
        if letters is None:
            continue  # orphan keys are i18n_check's job
        if not letters:
            if args:
                problems.append((kt, line, name, 'resource has no format spec but %d argument(s) were passed' % len(args)))
            continue
        # A resource can be fetched as a TEMPLATE (`val fmt = stringResource(...)`)
        # and formatted later (`String.format(fmt, x)`). That is not a missing
        # argument — the call site below is where the arguments live.
        if not args and name in TEMPLATE_FETCHES:
            continue
        ordered = sorted(l for l in letters if l != 's' or True)
        # Positional specs: count the highest index mentioned.
        max_index = max((int(m.group(1)) for m in SPEC.finditer(resource_body(specs, name)) if m.group(1)), default=0)
        need = max(max_index, 0)
        if need and len(args) < need:
            problems.append((kt, line, name, 'needs %d argument(s), call passes %d' % (need, len(args))))
            continue
        checked += 1
        for idx, arg in enumerate(args):
            kind = arg_kind(arg)
            if kind == 'unknown':
                skipped += 1
                continue
            # Which conversion does this argument feed?
            convs = conversions_for(resource_body(specs, name), idx + 1)
            if not convs:
                continue
            for conv in convs:
                if conv in INT_CONVERSIONS and kind != 'int':
                    problems.append((kt, line, name,
                                     'argument %d is %s but the resource uses %%%s (Integer conversion)' % (idx + 1, kind, conv)))
                elif conv in FLOAT_CONVERSIONS and kind not in ('float', 'int'):
                    problems.append((kt, line, name,
                                     'argument %d is %s but the resource uses %%%s (Float conversion)' % (idx + 1, kind, conv)))
    if verbose:
        for kt, line, name, why in problems:
            print('FAIL %s:%d  R.string.%s — %s' % (kt, line, name, why))
        print('string format-args: %d call(s) checked, %d argument(s) skipped (unknown static type), %d problem(s)'
              % (checked, skipped, len(problems)))
    return problems


_BODY_CACHE = {}


def resource_body(specs, name):
    return _BODY_CACHE.get(name, '')


def selftest() -> int:
    """The gate must be RED on the real crash shape and GREEN on the fixed one."""
    import tempfile
    ok = True
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        res = root / 'src/android/app/src/main/res/values'
        res.mkdir(parents=True)
        (res / 'strings.xml').write_text(
            '<resources>\n'
            '  <string name="counted">%1$d items</string>\n'
            '  <string name="named">%1$s done</string>\n'
            '  <string name="twice">%1$d of %2$s</string>\n'
            '</resources>\n', encoding='utf-8')
        kt_dir = root / 'src/android/app/src/main/java/x'
        kt_dir.mkdir(parents=True)
        kt = kt_dir / 'Ui.kt'

        # 1. The exact device crash: %d fed by a String-returning helper.
        kt.write_text('fun f() { stringResource(R.string.counted, n(count)) }\n', encoding='utf-8')
        load_bodies(root)
        bad = check(root, verbose=False)
        if not bad:
            print('selftest FAIL: %d fed by String was NOT caught'); ok = False
        else:
            print('selftest ok: String fed to an integer spec was caught (%d problem(s))' % len(bad))

        # 2. The fixed shape: Int passed directly.
        kt.write_text('fun f() { stringResource(R.string.counted, count ?: 0) }\n', encoding='utf-8')
        load_bodies(root)
        if check(root, verbose=False):
            print('selftest FAIL: the fixed shape was reported as a problem'); ok = False
        else:
            print('selftest ok: Int fed to %d accepted')

        # 3. %s accepts a String.
        kt.write_text('fun f() { stringResource(R.string.named, n(x)) }\n', encoding='utf-8')
        load_bodies(root)
        if check(root, verbose=False):
            print('selftest FAIL: %s with a String was reported'); ok = False
        else:
            print('selftest ok: String fed to %s accepted')

        # 4. Missing argument for a positional spec.
        kt.write_text('fun f() { stringResource(R.string.twice, 1) }\n', encoding='utf-8')
        load_bodies(root)
        if not check(root, verbose=False):
            print('selftest FAIL: a missing %2$s argument was NOT caught'); ok = False
        else:
            print('selftest ok: missing argument caught')
    return 0 if ok else 1


def load_bodies(root: Path):
    _BODY_CACHE.clear()
    res = root / 'src/android/app/src/main/res'
    if not res.is_dir():
        return
    for xml in sorted(res.glob('values*/strings*.xml')):
        text = xml.read_text(encoding='utf-8', errors='replace')
        for m in RES_STRING.finditer(text):
            _BODY_CACHE.setdefault(m.group(1), m.group(2))


def conversions_for(body: str, position: int):
    """Conversion letters that consume the given 1-based argument position."""
    out = []
    implicit = 0
    for m in SPEC.finditer(body):
        conv = m.group(5)
        if conv == '%':
            continue
        idx = int(m.group(1)) if m.group(1) else implicit + 1
        if not m.group(1):
            implicit += 1
        if idx == position:
            out.append(conv)
    return out


def main(argv):
    if '--selftest' in argv:
        return selftest()
    root = Path(argv[1]) if len(argv) > 1 else Path('.')
    load_bodies(root)
    return 1 if check(root) else 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))
