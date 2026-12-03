#!/usr/bin/env python3
"""[gpt62-memory-1204 / ADD-memory-ui] L3 wiring probe for the memory UI change.

Reads SOURCE TEXT (never runs Compose — the sandbox has no runtime) and asserts
the specific wiring this task added is actually present, and that the
protections it must NOT break are still there. Exit 0 = wired, 1 = broken.

What it pins:
  1. the memory file row's trailing handle is MoreVert + MinisMenu + one
     destructive DropdownMenuItem, anchored on the EXISTING MinisMenu (no new
     capsule component);
  2. the menu item CLOSES the menu before invoking the existing delete
     callback — a menu that stays open over the confirmation dialog is the
     shape that makes "cancel" ambiguous;
  3. no menu at all when onDelete is null (GLOBAL.md / SOUL.md stay
     undeletable, and no empty menu is rendered);
  4. the row no longer renders a chevron;
  5. the maintenance primary-model row passes showChevron = false and keeps
     its value + row click;
  6. SettingsValueRow's new parameter defaults to null so every other caller
     keeps the historical onClick != null behaviour.

Usage: python3 probe/memory_ui_actions_wiring.py <repo_root>
"""
import re
import sys
from pathlib import Path

ROOT = Path(sys.argv[1] if len(sys.argv) > 1 else ".")
APP = "src/android/app/src/main/java/com/rikkaminis/app"

failures = []


def need(cond, msg):
    if not cond:
        failures.append(msg)


def read(rel):
    p = ROOT / rel
    return p.read_text(encoding="utf-8") if p.is_file() else None


def code_only(text):
    """Blank comments and string bodies, keeping offsets and braces."""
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
            while i < n:
                if text.startswith('*/', i):
                    out[i] = out[i + 1] = ' '
                    i += 2
                    break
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


# ── 1–4. the memory file row ────────────────────────────────────────────
screen = read(f"{APP}/ui/settings/MemoryManagementScreen.kt")
need(screen is not None, "MemoryManagementScreen.kt missing")
if screen:
    code = code_only(screen)
    m = re.search(r"private fun MemoryFileRow\(", code)
    need(m is not None, "MemoryFileRow( not found — probe ROT")
    if m:
        # The row body ends at the next top-level `private fun` / `@Composable`.
        tail = code[m.end():]
        end = re.search(r"\n(?:@Composable\n)?(?:private |internal |public )?fun ", tail)
        body = tail[: end.start()] if end else tail
        if len(body) > 8000:  # guard against swallowing the file
            body = body[:8000]

        need("Icons.Default.MoreVert" in body,
             "the memory file row does not render MoreVert — the ⋮ handle is gone")
        need("MinisMenu(" in body,
             "the row builds its own popup instead of using the existing MinisMenu")
        need("DropdownMenuItem(" in body,
             "the actions menu has no DropdownMenuItem")
        need("material3.DropdownMenuItem" in code or "import androidx.compose.material3.DropdownMenuItem" in screen,
             "DropdownMenuItem is not imported — the menu would not compile")
        need("Icons.Filled.Delete" not in body and "Icons.Default.Delete" not in body,
             "a bare trash icon is still rendered next to the row — the whole point "
             "was to move the destructive action behind the menu")
        need("KeyboardArrowRight" not in body,
             "the row still renders a chevron — the '> ⋮' double trailing mark is back")
        need("onDelete != null" in body,
             "the menu is no longer gated on onDelete != null — a protected file "
             "(GLOBAL.md / SOUL.md) would get a menu it must not have")

        # close-then-delete ordering: `showMenu = false` must precede onDelete()
        close_at = body.find("showMenu = false", body.find("DropdownMenuItem("))
        delete_at = body.find("onDelete()", body.find("DropdownMenuItem("))
        need(close_at >= 0,
             "the menu item does not close the menu — it would sit over the confirm dialog")
        need(delete_at >= 0,
             "the menu item never reaches the existing delete callback")
        need(0 <= close_at < delete_at,
             "the menu must close BEFORE the delete flow starts, not after")

        # The menu item must do EXACTLY those two things. A third statement here
        # is how a "delete" ends up bypassing the confirmation dialog the rest of
        # the screen relies on.
        item = body[body.find("DropdownMenuItem("):]
        click = item[item.find("onClick = {"):]
        click = click[: click.find("},")]
        statements = [
            ln.strip().rstrip(',').rstrip(';')
            for ln in click.splitlines()
            if ln.strip() and not ln.strip().startswith("//")
        ]
        # First line is `onClick = {` itself.
        statements = [s for s in statements if s not in ("onClick = {",)]
        need(
            statements == ["showMenu = false", "onDelete()"],
            "the menu item must only close the menu and hand off to the existing "
            "delete callback — got " + repr(statements),
        )

    # the delete confirmation itself must still be the existing one
    need("deleteFileName" in code or "showDeleteConfirm" in code,
         "the row bypasses the existing delete confirmation state")

# ── 5. the maintenance primary row ──────────────────────────────────────
if screen:
    code = code_only(screen)
    m = re.search(r"SettingsValueRow\(\s*\n\s*title = stringResource\(R\.string\.memory_maint_primary_title\)", code)
    need(m is not None, "maintenance primary row not found — probe ROT")
    if m:
        body = code[m.start(): m.start() + 1200]
        need("showChevron = false" in body,
             "the maintenance primary row still shows a chevron although it opens a dialog")
        need("onClick = { showPicker = true }" in body,
             "the row click was removed — the picker would be unreachable")
        need("value =" in body, "the row no longer shows the selected model")

# ── 6. the shared component keeps its default ──────────────────────────
comp = read(f"{APP}/ui/settings/SettingsComponents.kt")
need(comp is not None, "SettingsComponents.kt missing")
if comp:
    code = code_only(comp)
    m = re.search(r"fun SettingsValueRow\(", code)
    need(m is not None, "SettingsValueRow( not found — probe ROT")
    if m:
        body = code[m.end(): m.end() + 900]
        need("showChevron: Boolean? = null" in body,
             "the new parameter must default to null so every existing caller keeps "
             "the historical onClick != null rule")
        need("showChevron = showChevron ?: (onClick != null)" in body,
             "the default no longer falls back to onClick != null — existing rows "
             "would silently lose their chevron")
    # SettingsRow's own default must be untouched
    m2 = re.search(r"fun SettingsRow\(", code)
    need(m2 is not None, "SettingsRow( not found — probe ROT")
    if m2:
        head = code[m2.end(): m2.end() + 900]
        need("showChevron: Boolean = onClick != null" in head,
             "SettingsRow's default chevron rule was changed — this task must not "
             "alter the global row behaviour")

# ── strings: the new key exists in every shipped locale ────────────────
locales = ["values", "values-de", "values-ja", "values-ko", "values-ru",
           "values-zh", "values-zh-rTW"]
for loc in locales:
    p = ROOT / f"src/android/app/src/main/res/{loc}/strings_memory_actions.xml"
    need(p.is_file(), f"{loc}/strings_memory_actions.xml missing")
    if p.is_file():
        need('name="memory_file_more_options"' in p.read_text(encoding="utf-8"),
             f"{loc}/strings_memory_actions.xml has no memory_file_more_options")

if failures:
    print("FAIL: memory UI actions wiring")
    for f in failures:
        print("  - " + f)
    sys.exit(1)
print("OK: memory UI actions wiring (MoreVert → MinisMenu → confirm, chevrons off, defaults intact)")
sys.exit(0)
