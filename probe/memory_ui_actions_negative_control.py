#!/usr/bin/env python3
"""[gpt62-memory-1204 / ADD-memory-ui] Negative controls for the UI wiring probe.

A probe that cannot fail proves nothing. Each arm here breaks ONE decision the
probe claims to pin, expects the probe to exit 1 with a message naming that
decision, and restores the file byte-exactly (sha256 double check — never
`git checkout`).

Usage: python3 negative_control.py [--repo <path>]
"""
import hashlib
import subprocess
import sys
from pathlib import Path

REPO = Path(sys.argv[sys.argv.index("--repo") + 1]) if "--repo" in sys.argv else Path(
    "/var/minis/shared/work/gpt62-remediation-1204/repo-memory"
)
SCREEN = "src/android/app/src/main/java/com/rikkaminis/app/ui/settings/MemoryManagementScreen.kt"
COMP = "src/android/app/src/main/java/com/rikkaminis/app/ui/settings/SettingsComponents.kt"

ARMS = [
    {
        "id": "N1-delete-bypasses-confirmation",
        "file": SCREEN,
        "old": """                        onClick = {
                            // Close FIRST, then hand off to the existing
                            // confirmation flow: the dialog must not open on
                            // top of a still-expanded menu, and cancelling the
                            // dialog must leave nothing behind.
                            showMenu = false
                            onDelete()
                        },""",
        "new": """                        onClick = {
                            // MUTANT: skips the confirmation entirely.
                            showMenu = false
                            onDelete()
                            deleteFileNow(file.name)
                        },""",
        "expect": "must only close the menu and hand off to the existing delete callback",
    },
    {
        "id": "N2-protection-removed",
        "file": SCREEN,
        "old": "        if (onDelete != null) {\n            var showMenu by remember(file.name)",
        "new": "        if (true) {\n            var showMenu by remember(file.name)",
        "expect": "gated on onDelete != null",
    },
    {
        "id": "N3-menu-stays-open-over-dialog",
        "file": SCREEN,
        "old": """                            showMenu = false
                            onDelete()""",
        "new": """                            onDelete()
                            showMenu = false""",
        "expect": "must close BEFORE the delete flow starts",
    },
    {
        "id": "N4-chevron-back-on-file-row",
        "file": SCREEN,
        "old": "        if (onDelete != null) {\n            var showMenu by remember(file.name)",
        "new": """        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
        )
        if (onDelete != null) {
            var showMenu by remember(file.name)""",
        "expect": "still renders a chevron",
    },
    {
        "id": "N5-shared-default-broken",
        "file": COMP,
        "old": "        showChevron = showChevron ?: (onClick != null),",
        "new": "        showChevron = showChevron == true,",
        "expect": "default no longer falls back to onClick != null",
    },
    {
        "id": "N6-maint-row-chevron-back",
        "file": SCREEN,
        "old": """            showDivider = status != null,
            // [gpt62-memory-1204 / ADD-memory-ui] This row opens a DIALOG; it
            // does not navigate to a child screen. The chevron said otherwise
            // and promised a page that does not exist. Row tap and the shown
            // value are untouched.
            showChevron = false,
        )""",
        "new": """            showDivider = status != null,
        )""",
        "expect": "still shows a chevron although it opens a dialog",
    },
]


def sha(p: Path) -> str:
    return hashlib.sha256(p.read_bytes()).hexdigest()


def run_probe() -> tuple[int, str]:
    proc = subprocess.run(
        ["python3", str(REPO / "probe/memory_ui_actions_wiring.py"), str(REPO)],
        capture_output=True, text=True,
    )
    return proc.returncode, proc.stdout + proc.stderr


def main() -> int:
    rc, out = run_probe()
    if rc != 0:
        print("BASELINE NOT GREEN — refusing to mutate:\n" + out)
        return 2
    print("baseline green")

    snap = {rel: (REPO / rel).read_bytes() for rel in {a["file"] for a in ARMS}}
    digests = {rel: sha(REPO / rel) for rel in snap}
    ok = True
    try:
        for arm in ARMS:
            path = REPO / arm["file"]
            original = snap[arm["file"]].decode()
            if arm["old"] not in original:
                print(f"!! {arm['id']}: anchor not found — probe ROT")
                ok = False
                continue
            path.write_text(original.replace(arm["old"], arm["new"], 1))
            try:
                rc, out = run_probe()
            finally:
                path.write_bytes(snap[arm["file"]])
            assert sha(path) == digests[arm["file"]], f"{arm['file']} not restored"

            hit = arm["expect"] in out
            if rc == 1 and hit:
                print(f"{arm['id']}: CAUGHT ({arm['expect']})")
            else:
                print(f"{arm['id']}: MISSED rc={rc}\n{out}")
                ok = False
    finally:
        for rel, data in snap.items():
            (REPO / rel).write_bytes(data)
            assert sha(REPO / rel) == digests[rel], f"{rel} RESTORE FAILED"
        print("restored all files byte-exact")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
