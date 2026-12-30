# RikkaMinis — Android

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%20arm64-brightgreen.svg)](#install)
[![Build](https://github.com/logicflow-GYW/RikkaMinis/actions/workflows/build-apk.yml/badge.svg)](https://github.com/logicflow-GYW/RikkaMinis/actions/workflows/build-apk.yml)

[简体中文](README.md) · **English**

**Your private, on-device AI agent.**

RikkaMinis is a personal **Android-only** build that hybridizes two projects:
the engine and codebase come from [OpenMinis](https://github.com/OpenMinis/OpenMinis),
while the UI and interaction logic are inspired by
[RikkaHub](https://github.com/rikkahub/rikkahub) — including the chat history
drawer, minimal top bar, message-list layout, and interaction behaviors such as
message-list follow and input-bar focus.

It builds a working APK on GitHub Actions and publishes it automatically.

The OpenMinis core brings leading models — Claude, GPT, Gemini and more — into
a native mobile experience, and gives them a real computer to work with: a full
Linux shell running on your device, browser automation, extensible skills,
persistent memory, and deep system integration.

> **This is a personal fork primarily for self-use.** I fix what I need and
> welcome others to use it, but don't expect active support or feature requests.
> Feel free to fork your own.

---

## Install

**→ [Download the latest APK](https://github.com/logicflow-GYW/RikkaMinis/releases/tag/android-latest)**

An APK is built and published automatically when a push to `main` touches
`src/android/**`, `src/shared/**`, `deps/**`, or
[`build-apk.yml`](.github/workflows/build-apk.yml). Documentation-only changes
publish no new APK. Scanner or diagnostics changes alone use a separate
static-check workflow and do not publish an APK.

`android-latest` is a **rolling release** with a stable download URL and asset
filename. The publish job moves the tag to the commit it built, then replaces
the APK. **Install the `.apk` asset**. For the exact source behind the APK, use
the `Commit` in the release notes; `main` can have newer documentation commits.

Requirements:

- **arm64-v8a** device (any modern phone), **Android 8.0+**
- Enable "install from unknown sources" when your device prompts

An APK signed with the same private release key can update an existing install
in place, keeping data and settings. For a build from before the 2026-10-27
signing-key rotation, back up your data before uninstalling it and installing
the new APK.

```
SHA-256  AD:DF:D7:C6:56:06:EB:E7:05:07:5B:2E:B1:9C:A7:B8
         21:16:72:48:D7:D8:BE:F0:B1:75:0B:8F:12:D4:85:14
```

Verify a download with `python3 scripts/apk_cert_sha256.py <apk>`.

---

## What this fork changes

This started as a build-only fork and now maintains Android features and
reliability. The [Nov 20–22, 2026 protocol pass](docs/stability/2026-11-22-surgery-final.md)
(in Chinese) records what changed, what was verified, and what still needs
on-device confirmation; the entry, bypass symptom and guarding test for each
cross-boundary rule are in [protocol invariants](docs/stability/protocol-invariants.md).

### App changes

- **Local backup and restore.** Settings → Storage → Backup & Restore
  exports a portable JSON file and imports it on another installation. It
  covers provider/model configuration and groups, optional API keys,
  environment variables, app/agent/chat defaults, Soul, complete skills
  (SKILL.md plus bundled scripts, references and assets), persistent memory,
  MCP server configuration, and chat history (text-only, last 90 days by
  default, window adjustable in Backup settings).
- **WebDAV remote backup.** Settings → Storage → Backup & Restore can push to
  WebDAV servers such as Nextcloud, 坚果云, and Synology, with upload, list,
  restore, and delete for remote copies. Public servers require HTTPS; plain
  HTTP is limited to loopback and supported private IPv4 literals. Transfers
  can continue after leaving the settings screen, but not after the app process
  is killed. Long tasks notify on completion and are guarded against duplicate runs.
- **Manual backup report.** When a configuration backup includes chats, it
  saves at most the latest 200 messages per session and 4,000 characters
  per plain text segment. Model request logs have separate limits of 256
  events per session and 4,096 per backup.
  After a local export or WebDAV upload with omissions, check Backup & Restore
  for missing messages, shortened text, read errors and incomplete round
  records by session.
- **Daily automatic backup.** Off by default. When enabled, the app checks
  on its first foreground visit each day and backs up configuration, skills,
  `shared/` artifacts, persistent memory and other assets. The app keeps the
  latest **3 copies** locally and another **3** in the WebDAV `auto/` folder
  if configured. Automatic backups exclude chat history and omit API keys,
  OAuth tokens and environment variable values by default. Re-enter missing
  credentials after restoring on another device.
- **External mirror.** On by default. With storage access, the app maintains
  a mirror under `Download/RikkaMinis/backup/` and keeps the latest **7**
  automatic snapshots in its `auto/` folder. Turning the mirror off stops
  future external writes and rotation. Existing files stay in place, and
  local and WebDAV backups keep their own settings.
- **Environment-variable groups.** Settings → Environment Variables lets you
  file variables under custom group labels: the list renders as sections
  (ungrouped last) instead of one long flat list, and groups travel through
  backup export/import.
- **Honest exclusions.** Chat history is carried as text only: media
  (images/videos) and attached files are dropped, and only the last N days of
  activity are included (0–365, default 90; 0 disables chat history). 
  Mounted-folder permissions cannot be transferred between Android devices,
  and MCP OAuth client secrets/tokens are never exported — OAuth-backed MCP
  servers must be re-authorized after restore.
- **Chat UI refinements.** Message links can focus and highlight a specific
  message; navigation titles are left-aligned; the active model selector lives
  in the composer; attachment and command actions are arranged more compactly.
- **Left-swipe chat history drawer.** The chat screen opens a slide-out
  conversation list from the left edge (or via the hamburger button), so you
  can switch between past conversations — or start a new one — without leaving
  the current chat. The drawer mirrors the session list: same grouping,
  category icons and relative timestamps, current chat highlighted, and
  long-press to delete a conversation.
- **UX polish.** Entering the app no longer pops the keyboard — the composer
  only focuses when you tap it. Tool-result thumbnail previews in the
  composer are off by default (toggle in Settings → Appearance). The chat
  "…" menu exports the current conversation (JSON or plain text, listed
  between Slash Commands and Token Usage) and no longer lists Clear Chat,
  which duplicated New Chat and could strand an empty ghost conversation.
  Settings and its top-level sub-pages (Appearance, Backup, Env Vars, Logs,
  MCP, Memory, Providers, Skills, Soul, Storage, Usage) drop the redundant
  top-bar back arrow — system back gesture / bottom nav handle returning;
  edit, wizard and permission-flow screens keep theirs.
- **Simpler composer.** The dedicated voice-chat shortcut and its inline UI
  have been removed. Android's agent-facing speech tools are unaffected.
- **Termux-powered terminal.** The in-app terminal swapped its hand-rolled
  ANSI emulator (~2,200 lines) for Termux's `terminal-view` 0.118.0 engine
  (JitPack dependency): PTY lifecycle, ANSI/CSI/OSC parsing, TUI
  compatibility, keyboard and text-selection handling all come from the
  upstream engine. Output is truncated at two layers (128 KB at the
  PersistentShell level + 50 KB at the terminal sanitizer) so bulk output
  cannot flood the UI.
- **Pin favorite providers.** Frequently used providers can be pinned into a
  "Favorites" section at the top of the provider list, toggled from the row's
  trailing menu.
- **Memory page management improvements.** The memory page file list supports
  "show more" expand/collapse.
- **Settings consistency fixes.** Restored preferences refresh the live
  settings UI, and previously disconnected/missing settings keys are now
  registered and included in backups.
- **Sub-agent dispatch is on by default.** A previous choice to turn it off
  is preserved. To disable it, go to Settings → Agent Runtime → Runtime Limits
  → Sub-agent dispatch. This removes `spawn_agent` from the tool list and
  makes `minis-sessions-cli send` return `SUBAGENT_DISABLED`. Dispatch can
  create sessions, use tokens and run tools. Sessions cannot dispatch to
  themselves. An active child task linked to a parent session cannot
  dispatch another task.
- **Long-conversation auto-summary compaction.** When a conversation is
  nearing its context cap mid-answer, the agent loop first tries to fold the
  oldest turns into a `<context-summary>` via the context compactor (instead
  of the old behaviour of hard-dropping the oldest turns and inserting a
  jarring "trimmed N messages" line mid-stream); hard trimming stays only as
  the last-resort hard cap. The system prompt also clarifies per-session vs
  cross-session storage semantics: `workspace/attachments/offloads/browser`
  are private per session (physically under `minis-sessions/<sid>/`), while
  only `shared/memory/skills/mcp-servers/mounts` are shared across sessions.
- **Bundled GitHub integration.** Full detail in
  [Built-in platform integration](#built-in-platform-integration-github).
  The app injects a capability tier derived from `GITHUB_TOKEN`.

**Collaboration pattern.** This fork is itself developed through a
human–AI closed loop: you (decide/verify) + AI agent (execute/iterate) +
external platforms (compile/release/persist), cycling until convergence.
See [docs/DEVELOPMENT_LIFECYCLE.md](docs/DEVELOPMENT_LIFECYCLE.md).

### Find messages and resume tasks

Open the chat history drawer. The top right has two shortcuts.

- **Search messages** filters saved user and assistant text by chat, sender
  and local date. Separate keywords with spaces. Each match contains all of
  them, with `%` and `_` treated literally. Tap a result to jump to the
  highlighted message. `minis-sessions-cli search` uses the same text
  matching rules.
- **Tasks** groups subtasks by parent chat. Filter by Running, Queued,
  Paused or History. Tap a completed task to find its reply. The stop
  button only cancels a run still owned by that dispatch.

Under Tasks → **Templates and artifacts**, choose a saved chat. Record
inputs, expected outputs and stop conditions for each step from investigation
through delivery. Save a template to reuse the goal, required executor and
step instructions across chats. Results stay on this device, separate for
each chat. Enter the repository, target commit and evidence to mark a step
verified. Changing the repository or commit flags it for review. Add artifact
locations, next steps and actions to avoid repeating. Tap **Copy handoff**,
review the notes and pass them on. The recipient checks the required
executor. Templates do not invoke models or transfer files. Use `shared/`
for files another chat needs. Configuration backups exclude notes and templates.
Deleting a chat removes its notes and keeps the reusable templates.

Open **Token Usage** in the chat menu to see total rounds for this session,
remaining turns, model attempts, tool calls and time for this run, and the
number of active and queued sessions. Retries and fallbacks within a round
use additional attempts but count as a single round. Each child chat has
its own totals. Remaining provider quota is unknown.

- **Budget limit.** The task pauses and later inputs stay queued. Check
  progress and resume in the original chat with a fresh budget. For a
  context pause, first adjust the model, window or context.
- **Temporary rate limit.** Chats using the same model entry share a cooldown.
  The app can schedule one resume attempt if the server specifies a wait of
  up to 24 hours, the request has produced no output or tool activity and
  no fallback is available. It rechecks the model and context before resuming.
  Stopping the task cancels the wakeup. Scheduled runs, uncertain tool
  outcomes, exhausted quota and another rate limit on resume require
  manual attention. After a process restart,
  reopen the chat to check the saved pause.

Run these read-only queries in the app shell with the relevant session ID
and dispatch ID.

```sh
minis-sessions-cli rounds --id "$SESSION_ID" -q --compact
minis-sessions-cli status --id "$DISPATCH_ID" -q --compact
```

- In a chat, `rounds` defaults to the calling session. If
  `coverage_complete=false`, `recorded_rounds` counts only known rounds
  and is `null` if none are recorded.
- `spawn_agent` yields the parent session slot while waiting. When the
  parent holds a slot and all slots are busy, `send --wait` can return
  asynchronously with `wait_deferred=true`. A busy target chat or one with
  an edit, draft or staged attachments rejects background sends.
- `Running` means the request was accepted. After a timeout the task may
  still finish. Check `status` using the original `dispatch_id` (in
  `data.detail.dispatch_id` on timeout), then use `assistant_message_id`
  to identify the reply on completion. For `Paused`, open the original chat
  to check progress. Use the same ID after resuming. In a chat you can
  check its own receipts and those of direct subtasks. The app keeps up
  to 64 recent records plus a resumable pause receipt per chat. Running
  and timed-out dispatches become `Unknown` on process restart. Check
  the chat and any external changes before dispatching again.

### Build and release changes

- **proot is built from source.** The sandbox engine comes from the
  `deps/proot` submodule + `deps/build_proot.sh` + vendored `deps/talloc`,
  compiled with NDK r28 in CI. The Alpine rootfs (`alpine-minirootfs.tar`,
  8.5 MB) is committed as a prebuilt asset and unpacked at runtime by
  `RootfsManager` — the proot binary itself is not committed, fully
  reproducible.
- **The other native libs are vendored as needed.** `libpty_bridge.so`
  (legacy — no Kotlin caller remains), `libandroidx.graphics.path.so`,
  `libc++_shared.so` and `libdatastore_shared_counter.so` are committed as-is;
  `libjieba_jni.so` and `libminis_crash_handler.so` are rebuilt from
  `src/main/cpp/` by CI, because their JNI symbol names embed the Kotlin
  package and upstream's binaries still export the old one.
- **Continuous integration.** Static scans, JVM unit tests, Android Lint, and the APK build run in parallel; publication requires all four jobs. Android instrumented tests are compiled in CI but not executed on a device. Scanner fixtures run when the scanner changes or that cannot be ruled out; `scan-gate-push.yml` also runs them directly. Documentation-only changes do not publish an APK. See the [build guide](BUILDING.md#continuous-integration).
- **Static scan gates.** `scripts/scan/scan.sh` reads `scan_blocks.sh` and
  runs checks in parallel via `scan_parallel.py`, reporting in registration
  order (`MINIS_SCAN_JOBS=1` forces serial execution). The
  [stability review](docs/stability/2026-11-19-review.md#验证证据) gives dated
  counts and links to actual runs. Four families:
  - **Data and resource contracts** — four-way field sync (data-class fields must
    be synced across Model → Entity → toSnapshot → toProviderConfig, or fields
    silently evaporate), missing default strings, translation coverage
    warnings, backup streaming export and Room migrations.
  - **Structural guards** — enum-parse safety (no bare `valueOf`), provider
    process boundary (the app process must never call provider network entry
    points directly — only `:modelservice` owns them), wiring gates (log
    redaction / return values must be consumed / permits must be released);
  - **Behavioural witnesses** — agent-trace replay (`AgentTraceRecorder`'s schema
    2.0 JSONL against goldens asserting tool sequence, terminal state and
    forbidden tools — see
    [docs/stability/trace-schema-v2.md](docs/stability/trace-schema-v2.md)),
    compaction decisions, UI state-machine pins (tab lifecycle / browser destroy
    wakeup / drawer state);
  - **Static primitive self-tests** — shared Kotlin parsing primitives such as
    `_kotlin_lexer`, `_kotlin_ast`, and `_kotlin_valueflow`.

  Any hard failure aborts the build.
- **iOS sources removed.** `src/ios/` is gone; this tree is Android only.
- **Automatic releases.** Successful builds publish the APK to the
  `android-latest` release.
- **Alt line (co-installing builds).** `rikkaflow/RikkaMinis` mirrors this tree
  with exactly one delta: its build injects
  `MINIS_APP_ID_OVERRIDE=com.rikkaminis.app.lab`, so its APK **co-exists with the
  stable app on the same device** (own data dir and process names) — and it stays
  a buildable copy of the tree while this one is mid-surgery. It follows upstream
  main automatically (nightly, or on dispatch). See
  [docs/ALT_ACCOUNT.md](docs/ALT_ACCOUNT.md).
- **Selected skills shipped in assets.** Only `skill-creator` and
  `github-ops` (including its scripts) are bundled under
  `app/src/main/assets/skills/`; other skills are user-imported. Memory governance
  is part of every session's default system prompt, not an optional skill.
- **GitHub integration status is injected into the system prompt.**
  The bundled GitHub skill carries `requirements.json`; the app derives its
  capability tier from configured env vars, emits `[IntegrationStatus]` logs, and
  injects an "Integrations" table. Other skills remain available through the
  regular skill repository.


**Why build proot from source?** The sandbox engine `libproot.so` needs to be
built with upstream's Android 10+ W^X bypass patches. Building it through
AGP's CMake block produces a binary that compiles fine and then fails at
runtime with `execve("/bin/sh"): Permission denied` — the terminal never
opens. This fork therefore builds it with `deps/build_proot.sh` (the
upstream-supported path — same source, same NDK toolchain the official
binary is built with) instead of CMake. `externalNativeBuild` stays disabled
so AGP never overwrites vendored libraries such as pty_bridge; jieba and
crash_handler are rebuilt from `src/main/cpp/` by their own CI scripts
(`deps/build_jieba.sh` / `deps/build_crash_handler.sh`).

**Trade-off:** edits under `src/android/app/src/main/cpp/` do not go through
Gradle — proot / jieba / crash_handler are built by their own scripts, and any
other native change means restoring the CMake block and installing the NDK in
CI. Kotlin, UI, prompts and model integrations are unaffected — build
normally.

---

## Built-in platform integration (GitHub)

The app automatically injects current capability status for the bundled
GitHub integration below.

| Platform | Skill | Capabilities | Token needed | Min / full tier |
|---|---|---|---|---|
| **GitHub** | `github-ops` | Push code, trigger CI, manage issues / labels / releases / PRs, query status | `GITHUB_TOKEN` | Tier 1 read-only · Tier 2 full |

Configured token values are stored locally, never written to logs, and excluded
from backups unless secrets are explicitly included. Capability tiers are
reported through `[IntegrationStatus]` logs and injected into the system prompt.
Existing installed skills are not deleted when the bundled skill list
changes.

## What it does

| | |
|---|---|
| **Bring your own model** | Configure Claude, GPT, Gemini, and other compatible services with your own API keys and provider endpoints. |
| **A real Linux shell** | A sandboxed Alpine Linux environment runs on-device — the agent can install packages, run scripts, and work with real files. |
| **Device integration** | Calendar, Contacts, Clipboard, Location, Media, Alarms, Notifications and more, exposed to the agent as tools. The **accessibility service** adds screen-reading / tap / swipe level UI automation; **Shizuku** (when installed and authorised by you) adds `pm` / `am` / `cmd` / `settings` privileged commands — the same surface as `adb shell`. |
| **Scheduled tasks** | Wake the agent on a schedule — once, daily or on weekdays — running a preset prompt and writing the result back to the session with a notification. Firing does not require the app to stay in the foreground. |
| **Fast primitives for big trees** | Sandbox `rm` / `cp` / `tar` / `du` fall back to a native implementation (`minis-fastio`) that skips PRoot's 100–200 µs per-syscall translation tax: deleting a 22k-entry tree measured 6.0 s → 0.84 s, copying 23.0 s → 3.2 s. Content search stays on ripgrep. |
| **Browser automation** | The agent can browse and interact with the web on your behalf. |
| **Skills & memory** | Extensible skills plus persistent memory across sessions. Complete skill bundles and memory files are included in local backups. |
| **Platform integration** | Built-in GitHub integration with token-derived capability status. |
| **Local backup & restore** | Export configuration, credentials (optional), skills, memory, MCP servers and chat history (text, last N days) to one portable JSON file. |
| **Workspaces** | Organise work into separate contexts, addressable via `minis://workspace/`. Workspace, attachment, offload and browser directories are **per-session private** (`minis-sessions/<sid>/`); only `shared/`, `memory/`, `skills/`, `mcp-servers/` and mounted folders are shared across sessions. |
| **Native offloads** | Heavy or platform-specific work is handed to native code instead of the sandbox. |

**→ [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)** — System overview and complexity boundaries (what is inherited and what this fork owns).

**→ [Stability review](docs/stability/2026-11-22-surgery-final.md)** — Latest cross-cutting pass, release status, and verification boundaries; read [protocol invariants](docs/stability/protocol-invariants.md) before touching the boundaries.

**→ [OpenMinis/MinisSkills](https://github.com/OpenMinis/MinisSkills)** — ready-made
skills. Skills built for Claude, Codex, OpenClaw or Hermes Agent generally run
in Minis as-is.

**→ [OpenMinis/AwesomeMinis](https://github.com/OpenMinis/AwesomeMinis)** — a
curated collection of use cases and workflows.

---

## Building locally

```sh
git clone --recurse-submodules https://github.com/logicflow-GYW/RikkaMinis.git
cd RikkaMinis
# Complete local release APK build (NDK r28 required)
./deps/build_proot.sh
./deps/build_crash_handler.sh
./deps/build_jieba.sh
cd src/android
./gradlew assembleRelease
```

Requires JDK 17, Android SDK (compileSdk 36), and NDK r28. See [BUILDING.md](BUILDING.md)
for toolchain details. Without release signing variables, local builds use a debug
key and cannot update the public release. Back up local data before uninstalling
an app that was signed with a different key.

---

## Keeping up with upstream

Upstream is a one-way mirror that does not accept pull requests. **This fork no
longer rebases onto upstream.** After the package rename (`com.openminis.app` →
`com.rikkaminis.app`, 741 files) the two trees have diverged far enough that a
whole-tree replay is no longer practical.

Upstream changes are now **absorbed on demand**: when a specific upstream fix is
needed, its commit is ported by hand instead of replaying the whole tree.

One constraint still holds: native libraries must stay **paired** with the
Kotlin source. The vendored libs (pty_bridge, …) and the CI-rebuilt jieba /
crash_handler are all bound to Kotlin class and method signatures — when a
ported upstream change touches a JNI boundary, update the matching C++ source
or vendored library in the same change (`./scripts/sync_official_binaries.sh`;
jieba / crash_handler via `deps/build_jieba.sh` / `deps/build_crash_handler.sh`),
or the app breaks at runtime. proot is the exception: it is built from source in
CI via `deps/build_proot.sh`, so only the `deps/proot` submodule needs bumping
when upstream changes it.

**→ See [docs/SYNCING_UPSTREAM.md](docs/SYNCING_UPSTREAM.md)** for the
historical rebase procedure, the list of files that conflicted, and how to
recover from a bad sync (kept as reference, no longer the routine).

---

## Privacy

This fork adds no tracking, and upstream ships none. Specifically:

- **No analytics or telemetry SDK.** No Firebase, Crashlytics, Sentry, or
  similar.
- **Crash reports stay on the device.** ACRA is included but with `acra-core`
  only — no network sender is configured. Reports are written to local files and
  surfaced in the app's log screen.
- **No device identifiers are collected.** No IMEI, no advertising ID.
- **The debug server is not in release builds.** A local JSON-RPC server on
  `127.0.0.1:5321` exists for development, gated behind `BuildConfig.DEBUG` and
  compiled out of the release APK published here.

Model requests go to the providers you configure. The agent can also reach
endpoints you specify. When you configure WebDAV, manual uploads and enabled
automatic backups send files to that server. The external mirror lives in
shared storage where other apps with access can read it. If you choose
"include secrets", the exported JSON contains recoverable API keys and
environment variable values. Protect that file like a password. Even these
backups exclude MCP OAuth tokens and client secrets.

The app requests broad permissions (storage, contacts, calendar, microphone,
location, accessibility) because they back agent tools. They are requested at
the point of use — the agent can only use what you grant.

[Shizuku](https://shizuku.rikka.app/) is optional: you install Shizuku separately
and grant this app access at the system level. Only then can the agent run
`pm` / `am` / `cmd` / `settings` commands — the `adb shell` surface. The app
never asks for root and never touches Shizuku in the background; without the
grant the related tools simply are not available.

---

## Repository layout

```
src/android/      Android app (Kotlin / Compose)
  app/src/main/jniLibs/arm64-v8a/   Native libs (vendored pty bridge, C++ runtime;
                                    jieba / crash handler are rebuilt from source
                                    in CI, as is libproot.so)
  app/src/main/assets/              Alpine minirootfs + selected bundled skills (skills/)
src/shared/       Shared rule assets (bashism rules)
deps/             proot source (submodule) + build_proot.sh (NDK r28 build)
scripts/          Binary sync and developer tooling
scripts/scan/     Static check registry, parallel runner, and fixtures (test_scan.py)
tests/            Standalone test assets (trace goldens)
docs/             Architecture / lifecycle / sync procedure / stability specs / dev archive (dev-history/)
fix-reports/      One report per batch (evidence, mutation negative controls, leftovers)
```

---

## Acknowledgements

RikkaMinis stands on a great deal of open-source work — full inventory in
[THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md). This fork is derived from
**[OpenMinis/OpenMinis](https://github.com/OpenMinis/OpenMinis)** and builds its
sandbox binaries from source: the `deps/proot` submodule (OpenMinis' PRoot
fork, including its native-offload and W^X extensions) is compiled on every CI
run via `deps/build_proot.sh` with NDK r28. No prebuilt sandbox binaries are
committed to this repository.

**The sandbox** — [PRoot](https://github.com/termux/proot) (GPLv2), user-space
chroot for the Android sandbox, via [OpenMinis' fork](https://github.com/OpenMinis/proot);
**[talloc](https://talloc.samba.org)** (LGPLv3+) underpins it;
**[Alpine Linux](https://alpinelinux.org)** — the minirootfs the sandbox boots.

**Text & rendering** — [cppjieba](https://github.com/yanyiwu/cppjieba) (MIT),
[KaTeX](https://katex.org) (MIT).

**Terminal** — [Termux](https://github.com/termux/termux-app)'s `terminal-view`
0.118.0 (JitPack, `com.termux.termux-app:terminal-view`) provides the
in-app terminal's ANSI/CSI/OSC parsing and TUI rendering engine.

**Interaction reference** — [RikkaHub](https://github.com/rikkahub/rikkahub)
(AGPL-3.0), an Android multi-LLM client whose design informed RikkaMinis' chat
UI and interaction logic (conceptual inspiration, not code reuse).

**Android on-device AI agent references** — the following projects informed
RikkaMinis' agent runtime, automation, and system-integration capabilities
(conceptual inspiration, not code reuse):

- **[Hermes Agent](https://github.com/NousResearch/hermes-agent)** — harness-discipline
  agent reference: repetition_guard (repetition abort), empty_response_guard
  (deterministic empty fast-exit), continuation ceiling, session-level system-prompt
  freezing, verification_stop gate, visible budget guardrails. Landing list:
  [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §12
- **[Operit](https://github.com/AAswordman/Operit)** (LGPL-3.0) — browser tool gaps
  (console messages / network request waterfall / file upload), CI script self-test
  pattern, hybrid memory scoring formula. Landing list:
  [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §12
- **[OmniBot](https://github.com/omnimind-ai/OmniBot)** — tool concurrency,
  run folding, auto-compaction, memory rollup, sub-agent system
- **[OpenClaw](https://github.com/riley0122/OpenClaw)** — skill cataloging,
  trigger-based skills (referenced via the upstream skill system; landed as the
  extensible skill system)
- **[肉包 Roubao](https://github.com/Turbo1123/roubao)** — macro scripts,
  execution tracing
- **[AppAgent](https://github.com/TencentQQGYLab/AppAgent)**
- **[MobileAgent-Android](https://github.com/GiggleWang/MobileAgent-Android)**
- **[mobAgent](https://github.com/sudharsanacernitro/mobAgent)**
- **[anthroid](https://github.com/k-l-lambda/anthroid)**
- **[OpenPhone](https://github.com/HKUDS/OpenPhone)**
- **[MobileAgent](https://github.com/X-PLUG/MobileAgent)**
- **[Open-AutoGLM](https://github.com/zai-org/Open-AutoGLM)**
- **[OpenGUI](https://github.com/Core-Mate/OpenGUI)**
- **[mobilerun](https://github.com/droidrun/mobilerun)**
- **[locanara](https://github.com/hyodotdev/locanara)**
- **[deliteAI](https://github.com/NimbleEdge/deliteAI)**

**Android** — [AndroidX & Jetpack Compose](https://developer.android.com/jetpack),
[OkHttp](https://square.github.io/okhttp/), [Coil](https://coil-kt.github.io/coil/),
[kotlinx](https://github.com/Kotlin) serialization & coroutines,
[Reorderable](https://github.com/Calvin-LL/Reorderable), [ACRA](https://github.com/ACRA/acra)
(all Apache-2.0), and [Shizuku](https://github.com/RikkaApps/Shizuku-API) (MIT).

**Platform services** — [GitHub Actions](https://github.com/features/actions) (APK build & release CI).

---

## License

RikkaMinis is licensed under the **[GNU General Public License v3.0](LICENSE)**.

The app links GPL-licensed components — [PRoot](https://github.com/OpenMinis/proot)
(GPLv2) — so the combined work is distributed under GPLv3. Bundled third-party
licenses are listed in [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).

---

## Upstream

For the original project, the iOS app, issues and community:

**→ [OpenMinis/OpenMinis](https://github.com/OpenMinis/OpenMinis)** ·
[openminis.app](https://openminis.app) ·
[Telegram](https://t.me/+2NzhOJuzRyI1YmM1)

For general app bugs, check whether they also occur in the official upstream
build. Upstream issues belong at OpenMinis/OpenMinis; problems with this fork's
build, APK, backup/restore flow, or Android UI changes belong in this repository.
