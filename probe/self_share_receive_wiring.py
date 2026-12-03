#!/usr/bin/env python3
"""L3 wiring probe — SHARE-SELF-RECEIVE-1203.

Static text assertions that the narrow self-share channel is really wired from
the system chooser through the exported receiver into the composer, and that no
auto-send exists on that path. A text probe is the only evidence available in
the sandbox (no Android runtime, no resolver): it cannot prove the device
behaviour, only that the call graph the fix relies on exists.

Exit 0 = every check passed; exit 1 = at least one failed (printed).
"""
import re
import sys
from pathlib import Path

ROOT = Path(sys.argv[1] if len(sys.argv) > 1 else ".").resolve()
APP = ROOT / "src/android/app/src/main"
SHARE = APP / "java/com/rikkaminis/app/share"
CHAT = APP / "java/com/rikkaminis/app/ui/chat"
MAIN = APP / "java/com/rikkaminis/app/MainActivity.kt"
MANIFEST = APP / "AndroidManifest.xml"
XML = APP / "res/xml/file_provider_paths.xml"

problems = []


def read(p):
    try:
        return p.read_text(encoding="utf-8", errors="replace")
    except OSError as e:
        problems.append(f"{p}: unreadable ({e})")
        return ""


def check(name, cond, why):
    if cond:
        print(f"PASS {name}")
    else:
        print(f"FAIL {name}: {why}")
        problems.append(name)


def strip_comments(text):
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


manifest = read(MANIFEST)
xml = read(XML)
receiver = read(SHARE / "ShareReceiverActivity.kt")
policy = read(SHARE / "SelfShareAdmission.kt")
admission = read(SHARE / "SharedUriAdmission.kt")
screen = read(CHAT / "ChatScreen.kt")
vm = read(CHAT / "ChatViewModel.kt")
main = read(MAIN)

# ── A. exported receiver + both SEND filters ───────────────────────────────
m = re.search(r"<activity[^>]*ShareReceiverActivity[^>]*>(.*?)</activity>", manifest, re.S)
check("A1 receiver declared", m is not None, "ShareReceiverActivity not in manifest")
if m:
    block = m.group(1)
    attrs = re.search(r"<activity[^>]*ShareReceiverActivity[\s\S]*?>", manifest)
    check("A2 receiver exported", attrs and 'android:exported="true"' in attrs.group(0),
          "receiver must stay exported to appear in the Sharesheet")
    for action in ("android.intent.action.SEND", "android.intent.action.SEND_MULTIPLE"):
        ok = (f'<action android:name="{action}" />' in block or
              f'<action android:name="{action}"/>' in block)
        has_wild = re.search(
            rf'<action android:name="{re.escape(action)}"[\s\S]*?<data android:mimeType="\*/\*"',
            block) is not None
        check(f"A3 {action} accepts */*", ok and has_wild,
              "the filter that makes Minis selectable for any share type is missing")

# ── B. FileProvider declaration + the roots the policy maps ────────────────
check("B1 fileprovider authority declared",
      'android:authorities="${applicationId}.fileprovider"' in manifest,
      "own FileProvider authority missing")
check("B2 provider grants URI permissions",
      re.search(r'<provider[\s\S]*?fileprovider[\s\S]*?grantUriPermissions="true"', manifest) is not None,
      "grantUriPermissions must stay true — third-party targets rely on it")
for tag, name, path in (
    ("files-path", "global", "minis-global/"),
    ("files-path", "sessions", "minis-sessions/"),
    ("files-path", "media", "media/"),
):
    pat = rf'<{tag}\s+name="{name}"\s+path="{re.escape(path)}"\s*/>'
    check(f"B3 xml root {name}", re.search(pat, xml) is not None,
          f"{name} must map to {tag} {path} in file_provider_paths.xml")

# ── C. policy contents ─────────────────────────────────────────────────────
pol = strip_comments(policy)
check("C1 self-share admission entry point", "internal fun admitSelfShareUri(" in pol,
      "admitSelfShareUri missing")
check("C2 exact own authority required",
      "authority != ownProviderAuthority" in pol, "authority equality check missing")
check("C3 user-id prefixed authority refused",
      "UserIdPrefixedAuthority" in pol and "contains('@')" in pol,
      "0@/10@ forged authority must be refused without prefix stripping")
check("C4 canonical containment", "!isPathUnder(canonical, canonicalBase)" in pol,
      "canonical root containment check missing")
check("C5 traversal segments refused", 'it == ".."' in pol and 'it == "."' in pol,
      "dot/dot-dot segment refusal missing")
check("C6 encoded traversal refused", "hasEncodedTraversal" in pol and "%2e" in pol,
      "percent-encoded traversal refusal missing")
check("C7 blocked payload extensions", '"apk"' in pol and "SELF_SHARE_BLOCKED_EXTENSIONS" in pol,
      "installable payload extension list missing")

# ── D. receiver wiring: general gate first, then the narrow channel ────────
recv = strip_comments(receiver)
body_start = recv.find("private fun copyUriToStaging(")
body_end = recv.find("private fun selfShareRoots(", body_start)
body = recv[body_start:body_end] if body_start >= 0 and body_end > body_start else ""
gate_at = body.find("admitSharedUri(")
self_at = body.find("admitSelfShareUri(")
claim_at = body.find("StagedInFlightFiles.begin(name)")
check("D1 receiver calls the general gate", gate_at >= 0, "admitSharedUri no longer called")
check("D2 self-share only after OwnFileProvider refusal",
      self_at > gate_at and "admission.reason == SharedUriRefusal.OwnFileProvider" in recv,
      "the narrow channel must hang off the OwnFileProvider refusal, not replace the gate")
check("D3 self-share check runs before claim/staging",
      0 <= self_at < claim_at, "admission must precede StagedInFlightFiles.begin")
check("D4 self-share reads the host file, not the resolver",
      "selfSharedFile.inputStream()" in recv and "selfSharedFile != null" in recv,
      "the admitted self-share must be read as a host file")
check("D5 refusal is logged", 'refused shared uri (' in recv,
      "a refusal must stay visible in the log")
check("D6 self-share root table",
      all(s in recv for s in ('SelfShareRoot("global"', 'SelfShareRoot("sessions"',
                              'SelfShareRoot("media"', 'listOf("shared")',
                              '"share", "$cache/share"', '"large-messages"')),
      "the allow-list must stay global/shared + sessions + media + share + large-messages")
check("D7 no app-internal root in the table",
      not any(s in recv for s in ('SelfShareRoot("rootfs"', 'SelfShareRoot("logs"',
                                  'SelfShareRoot("updates"', 'SelfShareRoot("databases"',
                                  'SelfShareRoot("shared"', 'SelfShareRoot("camera-photos"')),
      "app-internal / credential roots must never enter the self-share table")
check("D7b export staging is content-type restricted",
      'allowedExtensions = setOf("png", "jpg", "jpeg", "webp", "gif")' in recv and
      'allowedExtensions = setOf("txt", "md")' in recv,
      "export staging roots must stay narrowed by extension")
check("D8 receiver never sends automatically",
      not re.search(r"\b(sendMessage|sendToModel|requestSend)\s*\(", recv),
      "the receiver must only stage + hand off")

# ── E. composer path: consumed, appended, attached — never sent ────────────
check("E1 chat drains the buffer", "ShareCoordinator.consumeBuffer(" in screen,
      "ChatScreen must consume the buffered share")
check("E2 text appended to the composer",
      "ComposerCommand.AppendText(item.value" in screen,
      "text share must append to the live composer")
check("E3 attachments attached", "addAttachmentFromStagedShare(" in screen and
      "addAttachmentFromStagedShare(" in vm, "staged file must become an attachment")
start = screen.find("LaunchedEffect(shareBufferVersion)")
end = screen.find("// T311:", start)
drain = screen[start:end] if start >= 0 and end > start else ""
check("E4 drain block does not send", drain != "" and
      not re.search(r"\b(sendMessage|sendToModel)\s*\(", drain),
      "the share drain must not submit the message")

# ── F. MainActivity hand-off ───────────────────────────────────────────────
check("F1 shared_content processed", "shared_content" in main and
      "processPendingShare(" in main,
      "MainActivity must turn the receiver hand-off into a buffered share")

print()
if problems:
    print(f"WIRING PROBE FAILED ({len(problems)} problem(s))")
    sys.exit(1)
print("WIRING PROBE OK")
sys.exit(0)
