# 子任务可靠性实施记录（2027-01-01）

## 范围与版本

用户授权执行 `/root/workspace/RikkaMinis-implementation-plan.md`，并明确工程接力完成。
本轮实施阶段 0–2：沿用真实 session 子代理，补共用派发准入、独立 child 运行上限与当前聊天任务入口。
阶段 3 只交 lineage/migration 设计，阶段 4 只做存储审计，见 [审计报告](subagent-lineage-storage-audit.md)。
未修改 DB schema、parent/child 删除语义、Storage UI、用户资料清理策略或 native 源码；未添加 drawer、手工派发页或第二 runtime。
Stop 的 durable context clear / working-history discard 顺序与失败处理属于本轮运行生命周期修复。
不实现 token hard cap，不声称共享父子累计 token/call 总账；child 仍有普通完整工具权限。

- 基线：`cf4301d9f9f3a5d595c230120490135c322c7b1b`。
- 分支：`feat/subagent-reliability-20270101`。
- 实测代码：`6752939a983bfe1add1adf8e040d2dcf7a12abc3`；最终提交见本文件所属提交及交付 `manifest.json` 的 `finalCommit`。
- 此代码之后仅更新本实施记录与审计文档末尾空行；交付脚本核对差异仅在 `docs/`，APK 对应上述实测代码。

## 阶段 0：现场、基线与复现

原 checkout `/root/workspace/RikkaMinis` 为干净的 `feat/context-controls-20261230` / `4942a1a`，本轮未改动。
执行前 fetch 核实公开 main 为计划基线，从该基线创建 `/root/workspace/RikkaMinis-reliability` 独立 worktree。
已读 `CONTRIBUTING.md`、`BUILDING.md`、设计哲学、protocol invariants；历史 runtime-contract 仅作背景。
相关源码无额外嵌套 AGENTS；`deps/proot/AGENTS.md` 所属 native 子模块未改。

| 基线行为 | 复核出的缺口 |
| --- | --- |
| `ChatMutationMethods.prompt` / `DispatchTasks.begin` | 创建前已有入口，但缺同 parent run 一次及 parent session 未解决 child gate。 |
| Timeout / restart / Paused | Timeout 保持 outstanding；恢复 Unknown 与 Paused 却可绕过新 child 拒绝并丢失保留证据。 |
| Child ceiling | 原 ceiling 只接 deadline/turns；provider/tool/shell/compaction/concurrent caps 未完整进入 enforcement。 |
| Tool 并发 | 实际执行忽略 tool-slot 拒绝，parallel batch 没有按 budget 有界调度。 |
| Parent 归槽 | 等待 child 让槽后 FIFO reacquire 没有剩余 wall deadline。 |
| UI | 仅现有 TaskManager 入口，无当前 parent 按需摘要；Unknown 可能落入 Recent。 |
| 删除 / lineage | parent 删除只脱钩 surviving child receipt；无持久 lineage，本轮保持删除合同。 |

基线相关 JVM 9 类 **108 tests、0 failures/errors/skipped**，exit0，779.71 秒；不是最终全量验收。
同一旧行为 fixture 在基线生产代码上 **4 tests、3 failures、0 errors/skipped**：same-parent、Unknown、Paused 红，Completed 正控绿。
证据为外部 `baseline-1798809934.log`、`baseline-results/`、`red-1798810777.log`、`red-results/` 与 `red-summary.json`。
旧 fixture 保持原字节；最终全量中同 4 例均执行并通过，无跳过。

## 已实现：准入、预算与等待

`spawn_agent` 与 CLI 新 child 进入共同的 `ChatMutationMethods.prompt` / `DispatchTasks.begin`，先准入再创建 session/文件。
`ParentRunDispatches` 核实真实 parent run；预算锁内原子消费一次 child quota 与原有 provider dispatch charge。
同 parent run 最多一次 admitted child，同 parent session 最多一个未解决 child；拒绝不创建空 session、不消耗 child quota。
Timeout、Paused、Unknown 保持 gate；parent finally 不终结 child；late callback 必须匹配 dispatch/generation。
递归 child 拒绝同时覆盖 live parent-run 注册和 receipt child profile，parent 脱钩后仍保留未解决 child 的护栏。
Protected metadata 与执行槽分开计量：保留中的恢复证据计容量，不能因为不占 execution 槽就无界积累。

`ChildDispatchPolicy` 集中定义独立 child 上限，各项与用户全局配置取较小值：

| 限制 | Child profile |
| --- | --- |
| Wall operation deadline | 10 分钟 |
| Turns / provider attempts | 各 32 |
| Tool calls / shell commands | 48 / 24 |
| Compactions / concurrent tools | 4 / 2 |

这些限制进入既有 engine budget consume/refuse 路径；工具实际执行点处理 slot 拒绝，parallel batch 有界。
同步 wait 保留 900 秒 cap，并受 parent 剩余 deadline 限制；parent FIFO 归槽包含 queue / memory admission 等待。
归槽超时暂停 parent，不误停独立 child；不增加默认全局并发，不降低 MemoryPressureGate 阈值。
Operation deadline 触发取消并保存可恢复进度；清理/持久化可追加时间，不是精确物理杀进程时限。

CLI 从 socket kernel peer 经 PersistentShell owner 关联原 run，共同入口再次核验 owner 未替换；不信任 guest 自报 parent 身份。
经核实的 active parent run 发起 `send --session` 也属于 child dispatch：复用 session 只影响是否创建会话，不豁免 parent run 一次准入、parent session outstanding gate 或 child hard ceiling。
没有 parent run 的普通 existing-session continuation 保持普通预算，仍需来源核实，且不写入 parent-linked receipt。
无法核实来源时拒绝，纯交互 TerminalSession 无映射时不保证支持 send；未添加宽松回退。

## 已实现：Stop、恢复与精确身份

Stop 在同一 claim monitor 内捕获 preparing/pause、准确 receipt 与 stream/send/compact writers，再撤销 claim。
等待 captured writers cancel+join 后才最终 clear/discard；durable ACK 与 attached job 完成均成立才发布 Cancelled。
clear/discard/receipt 持久化失败保留恢复数据并结算 Unknown，不以 cancellation requested 冒充停止证明。
Preparing intent 发布后，同锁绑定 exact dispatch/session/user/preparing key，早于任何 history/Room durable 写。

独立复审还发现 actual engine pause 的跨存储窗口：Room 已提交新实际 run pause，receipt 却仍只记旧 preparing/resume key。
`6c35c24` 在 engine entry 同步绑定实际 key，保留旧仍可能 durable 的 key，先完成绑定再允许新 pause 提交。
Unknown 仅接受同 receipt 该代两个精确恢复 key；正常 Paused 只接受实际 key，下一代不累计历史 key。
绑定回调失败先结算 Unknown 保 gate；失配的 protected child pause 在 claim monitor 内拒绝退回普通无 cap resume。
Resume、UI pause 识别与 Stop 共用 exact 匹配；恢复 child profile 与 ceiling，parentless 证据仍计 metadata 容量。
回归新增同进程/两次重启、两种 crash 顺序、wrong session/key/generation、parentless metadata 与 production wiring 场景。

## 已实现：当前聊天任务入口

ChatScreen 按需显示当前 parent 的 child 胶囊，无关联活动/需处理任务时不占空间；终态不常驻。
摘要区分 Queued、Running、Paused、Timeout、Unknown；Timeout 明示可能仍运行，不提供默认重派或强制解锁。
点击打开已有 TaskManager 并定位 parent group；进入子会话仍走已有 open 路径，Stop 沿用 exact generation ownership。
入口只读既有 receipt / queue / pause flows，不创建第二任务状态源、不添加 dispatch API；七语言 strings 同步。
已添加 JVM 摘要/任务行测试，Compose entry 3 场景与真实 TaskManager parent focus 1 场景；执行状态见下表。

## 关键失败与修复记录

首轮 runtime 编译报 JVM Method too large，已将 engine 终态持久化收尾拆成成员 helper；失败不算 tests 执行。
第三棒全 tests 因 client disconnect 被 Gradle 取消，无最终退出/XML；7008 PASSED markers 不计完整通过。
旧 metadata-cap 断言先实测 8 tests / 1 failure，再改为 cap1 拒绝、cap2 允许，不放宽生产容量。
`3448239` recovery 实测 **27 tests、0 failures/errors/skipped**，exit0；其后全 tests 因发现上述 P1 主动终止。
该结果只证明旧代码定向回归；下表使用 `6c35c24` 新增 model/callback/wiring 回归及全量验收的新结果。
旧全 fixtures 417/0 exit0，但运行末尾 Kotlin 已变化，只作 scanner fixture 历史证据，不作最终冻结源码验收。

首次 lint 与后续首轮 release build 分别在会话中断后无退出结果。每次均确认进程已退出及输入未变，仅恢复未完成步骤，保留已有完整成功记录。两次中断记录为 GRADLE6-INTERRUPTION.json 与 GRADLE7-BUILD-INTERRUPTION.json。

第六棒首轮全量实测 11915 tests、5 failures、0 errors、1 skipped。5红来自旧容量与源码接线合同断言；核对真实决定点后只修订4个JVM测试文件，未改生产逻辑。唯一skip为FastioCopyTest的不可读目录测试，既有assume在root宿主跳过；该文件未改。修订理由和负控见外部TEST6-METADATA.md / TEST6-WIRING.md，最终复验如下。

初次汇总错误地将9个staging库当成APK全部JNI库。实际还有既有terminal-emulator:0.118.0依赖的libtermux.so。已核基线依赖及APK/AAR逐字节相同，修正外部验收脚本并重新通过完整10库集合校验，APK字节未变。详见外部NATIVE7-COMPLETE-SET.md。

## 最终验证与交付

检查目录 `/root/workspace/rikka-reliability-checks/`；`results.jsonl` 与 `SCAN6-RESULTS.jsonl` 保存版本、精确命令、UTC、退出码。
全部实测目标为 `6752939a983bfe1add1adf8e040d2dcf7a12abc3`；最终 `GRADLE6-EXIT.json` 为 exit0。
全量 JVM 使用无 filter 的 `:app:testReleaseUnitTest`，已核对新 XML 时间戳、实际 testcase 与完整退出，过滤 recovery 未替代全量。

| 检查 | 冻结代码最终结果 / 证据 |
| --- | --- |
| `旧合同断言 / 决定点负控` | exit 0；5 类、44 tests、0 failures、0 errors、0 skipped；XML `contracts-results-1798816860/`；305.52 秒；`contracts-1798816860.log` |
| `Recovery / 新身份回归` | exit 0；4 类、33 tests、0 failures、0 errors、0 skipped；XML `recovery-results-1798817166/`；13.34 秒；`recovery-1798817166.log` |
| `全量 release JVM / 原4例复测` | exit 0；1181 类、11918 tests、0 failures、0 errors、1 skipped；XML `tests-results-1798817179/`；279.77 秒；`tests-1798817179.log` |
| `全 scan` | exit 0；122 门、含 host C++ 实际 ALL PASS，无 C++ skip；207.6 秒；`scan6-scan-1798816860.log` |
| `完整 scanner fixtures` | exit 0；417 pass / 0 fail；起止 HEAD/工作树冻结；685.76 秒；`scan6-fixtures-1798817068.log` |
| `:app:compileDebugAndroidTestKotlin` | exit 0；仅编译，未在设备执行；495.23 秒；`instrumentation-1798817459.log` |
| `:app:lintDebug` | exit 0；Lint 8.9.0，与 CI 一致；报告项 {'Information': 2, 'Warning': 63}，无 Error/Fatal；报告 `lint6-lint-results-debug.*`；1141.21 秒；`lint-1798818360.log` |
| `:app:assembleRelease` | exit 0；下述 APK verifier 另行核验通过；1285.68 秒；`build-1798819797.log` |

最终 APK 大小 **14720703 bytes**，SHA256 `18adc0747f76b8d4c9a3ad8cff688efb14398448214749411f0cad911a458f7d`。
`apk-verification.json` / `.log` 核验全部 10 个 JNI 库的完整集合与 ELF：9 个 staging 库与缓存 hash 相同，另一个既有 Termux 依赖库与 resolved AAR 字节相同，rootfs、退休重复 asset 缺席、debug leak guard、证书、apksigner 与 aapt2 badging；四项外部校验均 exit0。
实际签名为本地 Android Debug 证书，不能更新公开 release。

`FINAL6-VERIFICATION.json` 汇总新结果。基线 fixture 4 例（旧版 3 个失败与 1 个正控）、DispatchResume 13 例、ChildStopCommitRace 4 例、ChildEngineIdentity 3 例均在最终全量执行、通过且无 skip。
新增 Compose entry 3 场景与真实 TaskManager parent focus 1 场景只完成仪器测试源码编译，未声称设备执行。

交付目录命名为 `/root/workspace/rikka-reliability-delivery-<finalCommit前7位>/`，具体最终 SHA 与绝对路径见外部 `FINAL-REPORT.md` / 交付 `manifest.json`。
交付包含本地签名 APK、基线到最终提交的完整 binary patch、报告、无 keystore 证据包和 `SHA256SUMS`。
打包器在独立临时 Git index 应用 patch 并比较 final tree，复算 APK 副本与全部交付文件 hash；核验结果记录在交付 manifest 与最终报告。

## 环境与未验证边界

宿主 aarch64 / Java17；外部 ARM64 aapt2、内存参数与 native staging 为本机适配，工程构建配置未因此修改。
Lint 使用 `android.experimental.lint.version=8.9.0`，与 `.github/workflows/build-apk.yml` 相同。
Native 复用本机此前 source-built/staged 缓存，本轮未重建；build前核对30 native/script输入、399 proot输入、pin与9库hash。
APK内另验完整10库（9个staging库与1个既有Termux AAR库）/rootfs/debug leak/证书；单有 Gradle build exit0 不足，须核 verifier 与最终 wrapper 退出。
本地 release 使用 Android Debug 证书，不能更新公开 release。基线 feature tip `a55dd30355e64dc49a3fe78c9a648ce8e3509f58` 已推送，并通过云端 [run #3808](https://github.com/logicflow-GYW/RikkaMinis/actions/runs/53168622451) 编译与正式签名校验；该结果仅覆盖基线。未 merge main、公开发布或安装。
本次复审修复先在独立分支 `test/reliability-ui-acceptance-20270102` 完成本地验证，随后推送至 `feat/subagent-reliability-20270101` 进行云端打包验证；云端结果以对应 GitHub Actions run 为准。新增验证证据与设备限制见后续复审记录。
原本地交付时 SDK adb 架构不兼容；本次复审可运行宿主 adb，但 `adb devices -l` 无已连接设备。无设备 instrumentation、TalkBack、旋转、短屏截图/录屏、live stale-stop 或 kernel owner 映射实测。
无1/2 session槽 Normal/Elevated真实 queue latency、terminal rate、RSS/OOM或系统强杀试点；JVM不替代设备压力验证。
阶段3未实施DB迁移/round-trip，阶段4未实施Storage整改/性能验收；审计建议保留为未来独立批准事项。

## 复审修复：既有会话派发、旧 receipt 恢复与 UI 连通

在 `a55dd30` 基线上补齐两个运行路径：是否创建 ChatSession 与是否为 parent-originated child dispatch 分开决定；已核实 parent run 向既有会话派发也经过同一原子 admission，保留 child profile 和运行上限。普通无 parent run 的续聊不写 parent lineage，无法验证来源或试图降级 child profile 时结构化拒绝。

恢复时统一以 `parentId != null || childProfile` 决定 child 身份和 ceiling；因此旧格式未存 `child_profile` 但仍有 parent 的 Paused / Unknown receipt，在精确 pause resume 后仍有 child limits 和 deadline。新格式中 parent 脱钩但 profile 保留的 receipt 也继续受限；没有修改序列化迁移或删除语义。

新增真实 `ChildTaskEntry` → `TaskManagerSheet` 聚焦测试，以及 Stop 确认期间 receipt generation 更换 / 原 receipt 终结后 replacement 运行的测试；确认 identity 未变确实会 cancel 的正控同时保留。设备执行状态和实际 JVM / instrumentation 编译结果以外部 `/root/workspace/rikka-ui-acceptance-checks/REPORT.md` 为准，不以源码存在冒充设备验证。


### 复审冻结验证结果

实测修复代码：`be1df48e5102a231b1bdfec4a449b29e7c74609d`；后续最终提交仅补本文档，代码与已测输入一致。
独立分支 `test/reliability-ui-acceptance-20270102`，相对基线 `a55dd30355e64dc49a3fe78c9a648ce8e3509f58` 交付目标范围 binary patch。

| 检查 | 本次结果 / 证据 |
| --- | --- |
| 定向 release JVM | exit 0；40 类、244 tests、0 failures/errors/skipped；1091.69 秒；`focused-1798824947.log` |
| 11 个精确回归 | 既有会话 child 准入 7 例、旧 receipt / 显式 profile 恢复工厂 2 例、真实 engine caps / deadline 2 例均执行且通过，无 skip；`verification.json` 逐名核对 |
| `:app:compileDebugAndroidTestKotlin` | exit 0；402.06 秒；`instrumentation-1798826039.log`；仅编译，未在设备执行 |

沿用已启动的外部 runner，未重复 build；`results.jsonl` 留存完整命令、UTC、耗时、退出码、起止 HEAD / tracked patch hash / worktree status，均已核输入冻结。
完整命令与新 XML 位于 `/root/workspace/rikka-ui-acceptance-checks/REPORT.md` 及 `verification.json`；最终交付包的 `manifest.json` 记录 final SHA、目标文件清单、patch 应用树和 SHA256。
本轮未重跑全量 JVM、scan / scanner fixtures、Lint、native、R8 或 APK；旧 CI #3808 仅覆盖基线，不能作为本修复通过云端验收的证据。
`adb devices -l` 无设备；新增 pill→真实 manager 聚焦及 Stop dialog generation / terminal race 仅完成编译，设备 UI、Toast 和真实 shell owner 路径仍待实测。本地复核阶段未安装、push、dispatch、merge 或发布；后续云端打包、合并与发布状态以对应 GitHub Actions run 和 `main` 记录为准。
目标已跟踪文件范围保持干净；依 DSH a7 保留无关未跟踪配置原样，不纳入提交、patch 或证据包。
