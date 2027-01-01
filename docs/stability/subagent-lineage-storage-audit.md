# RikkaMinis 阶段 3 设计与阶段 4 只读审计

- 基线：`/root/workspace/RikkaMinis-reliability`，`feat/subagent-reliability-20270101`，`cf4301d9f9f3a5d595c230120490135c322c7b1b`。
- 本报告只读源码，不运行构建、迁移或清理，不修改目标仓库。以下源码锚点均相对目标 checkout，行号是该基线的定位信息；阶段 0–2 的后续改动可能移动它们。
- 授权边界：阶段 3 只提交设计，待用户独立批准；阶段 4 只提交审计，不增加 Storage UI、后台清理或任何删除行为。
- 已阅读实施计划、CONTRIBUTING、BUILDING、`docs/stability/protocol-invariants.md` 与 `runtime-contract.md`。证据为静态源码核对；没有运行 Room、backup round-trip、真机 stop/deletion 或磁盘性能测试。

## 1. 已核实的 lineage 与删除现状

| 面 | 基线证据 | 结论与影响 |
|---|---|---|
| 持久 session | `data/db/ChatSessionEntity.kt:21` | 无 parent / originating dispatch / relation state。`source` 是已有来源字段，不适合塞入关系协议。 |
| Room 版本 | `data/db/AppDatabase.kt:22,399,527`；`DatabaseVersionGuard.kt:77,121` | 主 DB 现为 v16，已有 15→16 migration；未来若基线未变，设计迁移为 16→17，同时更新 launch version guard。不得添加 destructive fallback。 |
| dispatch receipt | `service/DispatchTasks.kt:12,87–145,223–228` | parentId 仅在 prefs receipt 中；有 HISTORY=64 裁剪，pause 有额外保留。删除 child 移除其 receipt；删除 parent 将 surviving child 的 parentId 置空。child chat/files 没有因此被级联删除，但长期关系会丢。 |
| Task Manager | `ui/chat/TaskListRows.kt:15–18,61–66`；`TaskManagerSheet.kt:145–165` | group 基于 receipt parentId，且 parent 不在 session 集合时回落 child 自己。不能据此实现长期 children 浏览。 |
| 普通 repository 删除 | `data/repository/ChatRepository.kt:310–354` | 先删 messages/session，之后调用跨库 cleanup hook，再删该 session 独占文件；返回 DeleteResult，并记录 partial。DB 与文件不是同一事务。 |
| 自动空会话整理 | 同文件 `368–440` | row-only 和 empty sweep 均会触发 onSessionDeleted；刻意保留磁盘文件供用户显式 orphan reclaim。未来也必须经过 lineage detach 的数据库事务，不能只修 UI。 |
| history CLI 删除 | `data/db/ChatDao.kt:77–84`；`sandbox/offload/SessionHistoryAccess.kt:117–151` | 使用独立 cold-history DB 事务和文件 delegate；不同于普通 deleteSession。history cleanup 另有 durable intent/phase、运行 lease、rootfs lifecycle lock。 |
| 全局 hooks | `MinisApp.kt:596–609` | UI/普通 repository 与 history cleanup 两套 hooks 均会调用 DispatchTasks.removeSession。必须保留跨库 skill/MCP/grant/badge cleanup，同时避免用 receipt cleanup 取代 DB lineage。 |
| UI 删除 | `ui/chat/SessionDeletePlan.kt:32–52`；`ChatHistoryDrawer.kt:542–589` | 现有 plan 只是 UI 的 release→delete→clear；没有 child 决策或 terminal proof。UI 调用丢弃 repository DeleteResult，只重置 storage cache；不能声称已释放全部空间。 |
| debug RPC | `debug/ChatMutationMethods.kt:496–522` | 要求 confirm=true，取消当前 session 后 repository 删除，forget/release/badge。回包 deleted=true 没有暴露磁盘 partial。不能推广为现有全产品逐项确认。 |
| 其他内部删除 | `scheduled/ScheduledTaskRunner.kt:516`；`data/SessionForkManager.kt:294` | 清理失败 scheduled session、fork rollback 也调用 repository。需纳入路径审查，不能遗漏内部调用。 |
| backup export/import | `backup/ConfigBackup.kt:1090–1109,3560–3617` | export 手工列举 scalar；import 仅新增缺失 session，已有 session metadata 保留，属于幂等 merge。lineage 字段必须显式双向携带，并定义 merge 冲突规则。 |
| fork/copy | `data/SessionForkManager.kt:81–123,148` | 普通 duplicate 是复制会话内容，不等于创建派发 child；不得盲目复制 originating dispatch id 或复活关系。 |

## 2. 待单独批准的迁移方案

此为建议，无 SQL/Entity 变更已落地。

1. 在 child session 行增加 `parent_session_id: String?`、`originating_dispatch_id: String?`、`relation_state: String`。状态至少区分 `unassociated`、`linked`、`parent_deleted`；为备份仅包含 child、父未包含的情况定义 `parent_unavailable`，避免伪装为 parent_deleted。普通历史会话默认 unassociated。parent 和 child 不建立 ON DELETE CASCADE；如采用 self FK，必须可空且删除前由同一事务显式 detach+标记状态，不能依赖 FK 自动 SET NULL 而丢失删除原因。
2. 为 parent ref 建索引并与 Entity 精确一致。`originating_dispatch_id` 是 lineage 身份，不是运行指令、prompt 或恢复 token；恢复备份不重放任务。future schema 应保留未知 relation state 的保守读取，不裸 valueOf。
3. Room migration 只做无损 schema 增补。旧 receipt 数据在 SharedPreferences，不能在 SQLite migration 中假装可原子回填。可另设一次性、幂等、受事务保护的 metadata reconciliation：仅对仍存在的 child + parent、无冲突且 identity 明确的 receipt 回填；缺失/裁剪/parent 已消失的 receipt 均保留 unassociated，不能根据标题/消息猜关联。多个 dispatch 指向同一 session 时须先决定 originating dispatch 的定义；新 child 才写 originating dispatch，普通 `send --session` 的继续执行不重写起源。
4. 检查 `AppDatabase` migration 注册、`DatabaseVersionGuard.CODE_DB_VERSION`、Room schema 导出/验证以及迁移测试。当前 guard 对未知更高 schema 显示指导而不破坏 DB；不能假称旧 v16 已会无损打开 v17。未来是否提供降级应独立验证，不为了消除提示添加虚假的 handled downgrade。
5. 子会话创建时，origin envelope 与 session/lineage 保存要有明确 commit 点和失败回滚。`spawn_agent` 与 `minis-sessions-cli send` 都进入共同创建路径；只有 parentSessionId != null 的新 child 建 lineage，普通 continuation 不意外降级为 child。

## 3. 删除语义的统一合同

建议扩展已有 SessionDeletePlan 的能力，并由共享 application/repository coordinator 执行，而不是让 Composable、RPC、CLI各自复制一套。UI 的 release→delete→clear 顺序仍是资源所有权约束，不能删前仍留 producer；CLI 的 cold-history protection/lease 和 durable phase 也不能被简化掉。

1. **Prepare（只读）**：解析目标 session 与 durable children、确切 dispatch id/generation/run，返回 active/paused/unknown/finished 数量；快照仅用于呈现，不是之后删除的充分条件。
2. **选择**：有活跃 child 时，用户明确选择 `停止子任务并删除父会话` 或 `保留子任务并删除父会话`；无活跃 child 也告知 surviving child 数量。阶段 0–2 不改变现有删除 UI/CLI，也不新增此选择。未来 CLI 使用同一显式模式参数及授权语义，不能把 dry-run 当批准；agent history cleanup 的用户清理请求仍是授权来源，不虚构逐项确认。
3. **Stop-and-delete**：每个 child 使用 exact ownership 的 stop，并等待 child run/queue/pause/exact acknowledgement 证明 terminal。Timeout/Unknown、无法证明停止、generation 变化均终止这条删除流程，parent 和 child 保留；不得把打开 child 或 cancellation requested 当成功。用户可重新选择 keep-running。
4. **Keep-running-and-delete**：不取消 child；仅停止将被删除的 parent 自己的 producer。数据库单事务内把 surviving children 的 parent ref 置 null 并标 `parent_deleted`，之后删除 parent 的 records。不要保留隐藏完整父消息作为 tombstone，也不要级联删 child 的 messages/files。
5. **Commit 后**：跨库 cleanup 与目标 session 独占文件回收继续按已有阶段报告。结果至少分 DB deleted、files fully/partial/blocked、cleanup partial。DB 成功磁盘失败不回滚成“未删除”，也不能回包“空间已释放”；留给 Storage reclaim 重试。
6. **删除 child**：只删除该 child 的独占 session 数据与文件，不删除 parent/sibling。若未来允许该 child 也有 children，按相同 parent 规则处理，而不是 cascade。
7. **竞态**：准备到提交之间须阻止新 child admission 或在事务/锁内重读并拒绝变更的计划；parent 删除与 child terminal、resume、late callbacks、同时 fork/restore 互不重建幽灵 parent。parent run 结束本身不是 child terminal。

## 4. 备份、导入和浏览的合同

- export 显式携带 lineage scalar。窗口/字节预算可能只包含 child、不包含 parent，不能把导出缺少 parent 当作它已删除；import 先插完选中 sessions，再第二阶段解析 lineage，顺序不应影响结果。
- 保留 `parent_deleted` 的删除状态：导入不自动创建 parent，更不复制隐藏 prompt；备份含旧 parent 时不能偷偷把明确 parent_deleted 重新 linked。
- 现有 import 是 merge，已有本地 row 的 lineage 默认保持；补缺/冲突应返回报告，不用旧备份覆盖较新的关系。重复导入必须幂等。
- 一个 missing parent 的 UUID 不足以证明同一来源身份；如跨源 import 有同 UUID 冲突，使用来源身份/冲突规则，不能盲连本地无关 parent。此项需在阶段 3 设计评审决定备份的 source identity 粒度。
- duplicate/fork 默认创建普通新会话，清除 originating dispatch/lineage；如需要“派发任务的副本”另行定义，不把复制当恢复执行。
- Task Manager / children 浏览从 DB lineage 读长期关系，receipt 继续承担有界 live 状态和 result jump，避免把执行状态复制成另一份真值。parent_deleted/unassociated/parent_unavailable 显示诚实标签。

## 5. 阶段 3 验收清单（均尚未执行）

- Room v16→下一版实测，旧 sessions/messages/compact marker 可读；新 field/indices/defaults 与 schema 一致；higher-version guard 无破坏行为。参考现有 `src/android/app/src/androidTest/.../data/db/ChatExecutionMigrationInstrumentedTest.kt` 和 `RetiredCostMigrationInstrumentedTest.kt`，编译不等于设备执行。
- export→import、child-only backup、缺失 parent、parent_deleted、重复导入、已有 row metadata merge、乱序/畸形 state、UUID 冲突；参考 `ChatImportIdempotencyInstrumentedTest`、`ChatRestoreFieldsTest`、`ChatExecutionBackupTest`。
- 对 parent 的 active/finished/paused/unknown/multiple-child 两种选择；stop timeout 保留全部；generation 在对话框打开后变化不得误停；无 cascade；删除 child 不影响 parent/sibling/files。
- UI/RPC/history CLI/internal rollback/empty sweep 的同一 DB detach contract；原有 history pin/recent/current/worker unknown protections 不放松。参考 `SessionDeletePlanTest`、`SessionHistoryCleanup` 对应测试、`DispatchIndexTest`/`DispatchResumeTest`。
- DB 提交后文件 partial/cleanup partial、进程在 intent/commit/file-delete 任一阶段退出、Storage retry；诚实区分 DB deleted 与 reclaimed bytes。
- 阶段 2 gate 不能被阶段 3 的 parent detach、restore、history cleanup 绕过：恢复 Unknown 不自动重派；新 ordinary session 不凭旧缺损 receipt 继承运行资格。

## 6. 阶段 4 审计

以下并入只读 storage 子报告。已独立复核 SessionFileStore 的 orphan reclaim 返回值、sizeOf 错误处理与 Storage UI 的结果处理；其余扫盘/rotation 锚点为子审计静态结论。源码基线一致；整改建议均未实施。

# Stage 4 — Storage ownership and cleanup audit (read-only)

Audit baseline: `/root/workspace/RikkaMinis-reliability`, `cf4301d9f9f3a5d595c230120490135c322c7b1b`; new branch `feat/subagent-reliability-20270101`. Date: 2027-01-01 UTC. All source paths below are relative to this checkout. Prefix `main/` means `src/android/app/src/main/java/com/rikkaminis/app/`.

Scope: source inspection only. No repository file was changed, no build/test/device action was executed, and no files were deleted. These findings are inputs to a later approved Stage 4 implementation; they do not authorize a deletion or claim current test passes.

## Existing ownership model

| Data | Current owner and evidence | Deletion/retention meaning |
|---|---|---|
| Session workspace, attachments, offloads, browser files | `main/data/storage/SessionFileStore.kt:35–52,73–112,293–300` owns `minis-sessions/<sid>`, `media/<date>/<sid>`, and `browser_tabs/<sid>.json` | Exclusive session artifacts belong to whole-session deletion. They are user work, not disposable solely because old. |
| Chat DB | `main/data/repository/ChatRepository.kt:298–354` deletes messages/session rows, runs cleanup hook, then deletes files | DB deletion can succeed while disk cleanup is partial; `DeleteResult` is an outcome for files, not proof of released device bytes. |
| Global memory/shared/skills | `main/MinisApp.kt:641,697`; `main/data/storage/StorageInventory.kt:191–199,266` | `minis-global` is one SHARED inventory domain today. Memory is `minis-global/memory`; no source-data TTL is inferred from domain name. |
| Daily memory logs | `main/data/repository/MemoryRepository.kt:305–337,615–659,768–779` | Writes append dated `.md` logs. Lookback/injection limits select prompt content only. Explicit file management exists; recent-memory prompt says not to delete/rewrite without user instruction. |
| Rootfs and L2S backing | `main/data/storage/StorageInventory.kt:142–159,239–258` | Container domain includes L2S once. 1 GiB backing is a read-only review signal, not a deletion verdict; installed packages/user trees are not temp by default. |
| Logs/cache/other app data | `main/data/storage/StorageInventory.kt:39–45,266–274` | Separate domains, not uniform disposability. `OTHER` includes unclassified filesDir data such as local backup folders/browser tab state. |
| External SAF mounts | `main/data/storage/StorageInventoryAndroid.kt:136–151`; `StorageInventory.kt:89–101` | Listed, never scanned or summed: external user data is outside app-owned inventory. Downloads/SAF manual export copies are not app rotation targets. |

## Measurement and preview currently available

- Shared inventory deliberately uses allocated blocks, hard-link deduplication, no followed symlinks, and explicit MEASURED/PARTIAL/UNKNOWN/ABSENT states (`main/data/storage/StorageInventory.kt:20–37,53–86,128–140`). All named domains and residual OTHER share one scanner budget and inode dedupe set (`:207–274`).
- `StorageInventorySampler.sample` runs on IO and applies a 400,000-entry inventory ceiling (`main/data/storage/StorageInventoryAndroid.kt:25–33,54–67`). Refresh is single-flight, generation guarded, with a 3-minute freshness window (`:80–123`). Storage-page mutation invalidation avoids late pre-cleanup results replacing a fresh state.
- The Storage page scans orphan session dirs/media/tab state without deletion, then offers an explicit reclaim confirmation (`main/ui/settings/StorageManagementScreen.kt:334–368,640–680`). `SessionFileStore.scanOrphans` is scan-only (`main/data/storage/SessionFileStore.kt:507–528`).
- `StorageBudget` is a daily sample and soft warning, never hard quota or session GC (`main/data/storage/StorageBudget.kt:20–37,54–71,153–173,215`). Its 6 GiB/5% threshold says report identified growth; it does not authorize user-work deletion.

## Existing deletion boundaries

1. Whole-session delete differs from Clear Chat. `main/ui/chat/ChatViewModel.kt:3439–3452` preserves session workspace/attachments/offloads, while clearing messages and limited pending artifacts. A later Storage description must not suggest Clear Chat frees the whole session footprint.
2. Explicit orphan reclaim refreshes DB IDs at confirmation (`StorageManagementScreen.kt:661–664`). `SessionFileStore` protects current composer draft IDs (`:501–505`), limits candidates to session-shaped IDs (`:472–490`), and refuses nonempty orphan candidate sets if the raw live DB set is empty (`:390–429,462–470`). This empty-set guard is essential after a reset/partial restore.
3. File deletion canonicalizes the target beneath its intended root, fails closed on canonicalization/escape, then uses a no-follow delete walk (`SessionFileStore.kt:303–369`). This is stronger than plain recursive File deletion; new preview/cleanup must preserve both root containment and no-follow semantics.
4. Agent history cleanup is already a distinct explicit cleanup path: `main/sandbox/offload/SessionHistoryAccess.kt:26–35` states no additional consent switch/token/per-delete confirmation hop. `main/ui/chat/SessionHistoryPrompt.kt:5` instructs candidates → explicit IDs → direct execution for the user's cleanup goal, with outcomes. Do not describe dry-run as approval or claim UI confirmation applies to this CLI.
5. The rolling 168-hour rule protects recent activity; it is not expiry (`main/data/SessionHistoryPolicy.kt:23–45`). Pinned, invalid/future time and shortcut references are protected too. Runtime protection checks caller/current/resident operations, running/queued, drafts, live shell/PTY, browser work and pending/unknown worker ownership (`main/sandbox/offload/SessionHistoryAccess.kt:43–83`). An unattributable active/unknown worker blocks broadly instead of guessing it belongs to another session.
6. `main/data/SessionHistoryCleanup.kt:84–149` rechecks clock/cancellation/runtime protection, bounds batches, persists prepared/committed/partial/done receipts, and separates DB/files/session-cleanup outcomes. Dry-run returns before writing an intent (`:91,123–129`). The current dry-run also avoids receipt pruning and prior-receipt reads; preserve those distinctions when adding shared preview helpers, since the receipt read helper itself can create its directory (:17–24). Completed receipts have a 30-day policy; incomplete intents do not expire (`:48–59`).

## Low-risk hygiene already implemented (reuse, do not duplicate)

| Surface | Existing mechanism | Boundary |
|---|---|---|
| App logs | `main/logging/AppLogger.kt:31–39,90–102,999–1050`: 15-day and 200 MiB pruning, debug segment rotation | Current-day/current-process exclusions can defer size pruning; this is a local cap, not a whole-app quota. |
| Per-session agent traces | `main/ui/chat/ChatAgentTraceObserver.kt:451–489`: retain at most 20 trace files | Only traces; neither transcript nor workspace has the same cap. |
| PRoot cache/guest temp | `main/MinisApp.kt:1248–1270` schedules existing coordinator hygiene. `main/sandbox/ExecutionCoordinator.kt:1357–1455,1479–1574` applies busy-shell, age/activity, pin/no-follow/L2S routing safeguards | Actual code checks busy shells, not merely any alive shell (some startup comment wording is stale). Guest L2S-backed removal goes through guest bookkeeping; do not use host delete on arbitrary carrier trees. Unknown activity stays. |
| Model execution staging | `main/sandbox/offload/ModelExecutionOrphanReaper.kt:8–39,93–117,143–183` requires death/terminal/commit/ownership evidence | Active or unknown liveness is not garbage; cancelled no-terminal shape has its own conservative proof path. |
| Browser visit history | `main/browser/BrowserHistory.kt:15,151–152` applies seven-day visit-history pruning | Visit records only; this does not expire session workspace/media or saved artifacts. |
| Automatic backups | `main/backup/AutoBackupManager.kt:62–88,105–125,168–191`; `main/backup/WebDavSync.kt:161–199,237–243` | Separate auto-copy folder, keep count 3, malformed/unknown timestamp retained, just-written name protected. Remote manual copies are excluded. Rotation does not delete source sessions/memory or arbitrary external exports. |

## Confirmed gaps / future design work

**No released-byte/per-item guarantee for orphan reclaim.** `SessionFileStore.reclaimOrphans(:414–444)` returns its pre-delete candidate report and ignores the Boolean result of individual session deletes; media/tab helpers also do not produce per-item outcomes in that public result. UI `StorageManagementScreen(:661–679)` distinguishes blocked from nonblocked and rescans. A rescan may show residue, but the API cannot support honest per-item reclaimed/partial reports or precise freed-byte claims yet. Whole-session DeleteResult and the history cleanup receipts are stronger existing models to reuse.

**Do not conflate two size semantics.** Inventory uses allocated bytes and explicit unknown/partial; per-session `SessionFileStore.sizeOf(:129–158)` uses BasicFileAttributes.size (logical bytes), suppresses unreadable dirs/stat failures, and returns a bare Long. The page uses those values (`StorageManagementScreen:377–394`) for rankings. A future workspace/media/memory breakdown must either carry matching status/allocated semantics or visibly label approximate/logical lower-bound estimates. Avoid rendering unreadable as 0.

**IO dispatcher alone is not cancellation.** `SessionFileStore.sizeOf(:129–158)`, media walk (`:182` onward), and `RootfsUsageScanner.ScanSession.scan(:145–202)` are synchronous loops with no coroutine cancellation hook. Rootfs inventory is entry/byte bounded, but default rootfs page scans and per-session walks lack that same inventory entry budget. Page limits concurrency to 8 (`StorageManagementScreen:370–393`) but does not bound total session count/depth or guarantee prompt cancellation during a huge individual walk. No disk-time/main-thread/memory measurements were run for this audit.

**Orphan policy is weaker than history policy.** Orphan reclaim reasons from current DB membership plus draft ownership; its public API does not inspect live shell/PTY/worker ownership or share the history gate/rootfs lifecycle lease. Normal DB-backed active sessions remain in the live set, but DB reset/partial restore, deleted rows with still-owned resources, or creation/deletion races need explicit fixtures before claiming all active/unknown resources are protected here. The empty-live-set floor does not prove a nonempty-but-incomplete DB is authoritative.

**Presentation does not yet expose all requested categories.** Inventory SESSIONS combines session trees/media/DB (`StorageInventory:260–264`), SHARED combines memory/shared/skills; page subdir rankings help but are not a uniform ownership-aware breakdown. This is a display/data policy gap, not evidence those categories are absent or free to purge.

## Recommended next approved Stage 4 increment

- Extend the existing inventory snapshot with ownership-labelled detail readings for workspace, attachments/media, offloads/browser, memory logs, shared outputs, auto backups and diagnostics. Preserve non-overlap and PARTIAL/UNKNOWN; SAF is listed without walking it.
- Keep preview side-effect free and selection bounded. Show source-of-truth reason, sample time/generation, candidate count, estimate/status and protected reason. Add file identity/root containment checks and revalidate at mutation. Preview must not become deletion authorization.
- Add result objects to existing reclaim/deletion operations: requested IDs, per-item blocked/partial/deleted, DB deletion status, file survivors, cleanup hook status, remeasurement status. Distinguish candidate bytes from verified reclaimed bytes/device free-space change.
- Before any destructive expansion, unify deletion planning/ownership checks across Storage, repository, history RPC/CLI, with lineage-aware non-cascade handling. Reuse existing sweeper/runtime gates; add no second general scan/delete engine.
- Keep workspace, attachments, memory and shared artifacts opt-in/manual. Memory first gets size ranking/export/user-selected files or dates; the source has no automatic log retention promise. No background age-based purge or parent→child cascade.

## Suggested verification inventory (not executed)

Existing tests to reuse/extend: `data/storage/StorageInventoryTest`, `StorageObservationTest`, `StorageInventoryMountReadingTest`, `StorageBudgetTest`, `SessionFileStoreTest`, `SessionFileStoreSymlinkTest`, `SessionHistoryFilesTest`; `data/SessionHistoryPolicyTest`, `SessionHistoryUseLeaseTest`; `sandbox/RootfsUsageScannerTest`, `GuestTmpSweepUnknownTest`, `GuestTmpSweepPlanTest`, `GuestTmpDelegationTest`; `ui/settings/StorageScanPolicyTest`, `StorageInventoryWarmReentryTest`; `backup/AutoBackupLocalStoreTest`, `AutoBackupFetchHardeningTest`, `WebDavMultistatusFailClosedTest`, `WebDavBackupReliabilityTest`.

Add fixtures for preview byte-for-byte no mutation; permission/stat failure remains unknown/partial; cancelled scan stops promptly; path traversal/symlink boundaries; active worker/unknown owner/DB incompleteness/restore races; partial disk removal after committed DB delete; malformed backup timestamp and external-export exclusion. Run medium/large filesystem fixtures for wall time and peak memory, plus actual device storage/UI checks. Source inspection confirms controls exist; it does not establish runtime performance or device behavior.

