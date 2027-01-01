# 子任务可靠性实施记录（2027-01-01）

## 授权范围与验收

用户要求执行 `/root/workspace/RikkaMinis-implementation-plan.md`，并明确授权接力完成。
本轮实施阶段 0–2：复用真实 session 子代理，在已有派发链路增加 admission 与独立 child run ceilings，再增加当前聊天按需任务胶囊。阶段 3 只交 lineage/migration 设计，阶段 4 只做存储审计。
不修改 DB schema、parent/child 删除语义、Storage UI 或清理行为；不添加 drawer、手工派发页或 token hard cap。

完成标准：共同入口覆盖 `spawn_agent` 和 CLI 新 child；同一 parent run 最多一次 admitted dispatch，parent session 最多一个未终结 child；拒绝发生在 child session/文件创建前；wait timeout/恢复 Unknown 不释放 gate；child enforced caps 走既有 budget 消费路径；父等待归槽受剩余 wall deadline 约束；胶囊只显示当前 parent 的活动／需处理任务并打开现有 Task Manager。实际检查结果和设备限制单独记录。

## 阶段 0：现场与现状

- 原 checkout `/root/workspace/RikkaMinis` 位于干净的 `feat/context-controls-20261230`，HEAD `4942a1ae8fc7887e87bbfdaff32340f67a12e36a`，未改动该工作树。
- `git fetch origin main` 核实公开 main 为计划基线 `cf4301d9f9f3a5d595c230120490135c322c7b1b`。
- 新 worktree `/root/workspace/RikkaMinis-reliability`，分支 `feat/subagent-reliability-20270101`，从该 main 创建，初始工作树干净。
- 已读 `CONTRIBUTING.md`、`BUILDING.md`、`docs/DESIGN_PHILOSOPHY.md`、`docs/stability/protocol-invariants.md` 和历史 `runtime-contract.md`。后者明确为历史快照，不作为当前实现证明。
- 仓库中与本轮源码相关的嵌套 AGENTS 未发现；`deps/proot/AGENTS.md` 属于本轮不改动的 native 子模块。

### 可复查基线

| 行为 | 当前决定点／缺口 |
| --- | --- |
| 创建／CLI 共用入口 | `debug/ChatMutationMethods.kt:106` 的 `prompt`；`DispatchTasks.begin` 在新建 session 前调用。 |
| 递归／容量 | `service/DispatchTasks.kt` 的 `DispatchIndex.refusal` 仅按 active child 与全局 receipt 容量拒绝；无 parent session/run 一次 gate。 |
| 等待／终态 | `BackgroundDispatch.attach/finish` 幂等结算；`DispatchTask.settle` 带 generation，Timeout 保持 outstanding，恢复 Running/Timeout 为 Unknown。 |
| 恢复风险 | `DispatchTask.outstanding` 仅 Running/Timeout；Unknown 可被 trim 到历史之外，TaskListRows 将无 pause 的 Unknown 归 Recent，不满足新规格。 |
| child ceiling | `AgentRunBudgetCeilings.Ceiling` 仅 deadline/turns/estimatedTokens；engine 已 min deadline/turns，provider/tool/shell/compaction/concurrent caps 尚未接入该 ceiling。 |
| tool 并发 | `ChatPromptAndTools.executeTool` 忽略 `tryAcquireToolSlot` 拒绝；engine parallel batch 无有界调度。仅添加 ceiling 字段不足以声称强制并发限制。 |
| parent 归槽 | `SessionConcurrencyManager.awaitingChild` 让槽后 finally 重新 FIFO acquire，当前无归槽 deadline。 |
| stop | TaskManager 的确认框读取 live dispatch id+generation 后调用 `cancelDispatchIfOwned`；pause 使用 `TaskPause.canStop` 精确匹配。 |
| UI | ChatHistoryDrawer 持有现有 TaskManagerSheet；ChatScreen 只有原有左历史 drawer，未有当前 parent 子任务胶囊。 |
| 删除 | DispatchTasks.removeSession 保留 surviving child、将其 parentId 置空；本轮不改变该删除行为，长期 lineage 另行审查。 |

## 接口与实现顺序

### A：预算／admission（先实施）

1. 在共用入口、新 child 创建之前作原子 admission。区分 receipt 的执行 outstanding、阻止新 child 的 unresolved 状态与 presentation 状态，避免直接扩大 `outstanding` 破坏原 settle/stop 合同。
2. per-run 一次 gate 必须通过真实调用方关联到 parent run，不能只依赖 `CoroutineContext`：CLI bridge 的 `runBlocking` 会丢失该上下文。不能信任外部 JSON 自报的可变 budget 或伪造 run id。
3. admission 拒绝不创建空 session 或新 receipt；同步回调、late callback 绑定 dispatch/generation。Timeout、Paused 与未核验 Unknown 保留 parent gate；parent finally 不释放 child gate；不得自动重放。
4. child profile 集中定义：10 分钟、32 turns/provider attempts、48 tools、24 shell、4 compactions、2 concurrent tools；各项与用户全局实际配置取 min。immutable envelope 只约束最初 dispatched run，沿用 scheduled ceiling 捕获机制；不共享父 mutable budget，不实现 token hard cap。
5. 并发工具必须在实际执行点有界，而非只增加字段；provider/tool/shell/compaction 沿用已有累计 budget consume/refuse 路径。
6. wait 保持 900s cap + parent remaining deadline。归槽 deadline 单独约束 reacquire，不以外层取消整个 headless prompt 冒充普通 wait timeout，避免意外取消 child。

验证清单：同 parent run 双派发 race、session gate、拒绝无空资源、terminal 后下一 run、timeout 后完成、Unknown 恢复核验、generation mismatch、caps/min 值与真实消费、tool max concurrency、归槽 deadline、CLI 共用路径与递归 hard gate。

### B：presentation（A 接口稳定后实施）

- 源码范围：ChatScreen、TaskManagerSheet、TaskListRows、适当的独立 chat component/policy、七语言 strings、JVM/Compose tests。
- 复用 DispatchTasks.tasks、SessionActivityTracker、SessionConcurrencyManager 与 durable pause 流；只读关联 receipt，不建立第二任务状态源。
- pill 无任务不占空间，终态 Completed/Error/Cancelled 不常驻；Timeout 明示任务仍可能运行，Paused/Unknown 保持待处理语义。
- 点击打开已有 TaskManagerSheet，增加可选初始 parent focus 参数，保持 drawer 原入口行为；任务行仍走 `open(sessionId, assistantMessageId?)`。
- stop 复用现有精确 ownership 校验，不新增重跑、强制解锁或派发按钮。
- 测试：零活动／无关 parent／计数／Timeout／Paused／Unknown／live refresh；Compose 点击 parent group、重复 tap、陈旧 stop generation、TalkBack；保持短屏 composer 和原 drawer 手势。

## 检查与证据位置

外部检查目录 `/root/workspace/rikka-reliability-checks/`；`checks.py` 记录 HEAD、工作树、精确命令、日志、退出码。baseline 是修改源码前启动的相关 JVM 用例，不代表最终全量验收。

最终按 BUILDING/CI 执行 `testReleaseUnitTest`、`compileDebugAndroidTestKotlin`、scan、lint、`assembleRelease`；instrumentation 编译与设备执行分别报告。主集成者串行统筹 Gradle，不并发重型构建。

当前宿主为 aarch64、Java 17；本机 SDK 的 adb 为不兼容架构，直接执行返回 Exec format error，因此尚无设备运行证据。外部 ARM64 aapt2 和运行参数只用于本机验证，不改工程构建配置。native 构建／APK 内容需另按 BUILDING 验证，不能把缺少正确 native 组件的 APK 称为完整交付。

阶段 3/4 审计报告、最终检查结果和未验证项将在后续阶段补入；本文件中未列出实际结果的检查均不得视为已通过。

### 阶段 0 实测结果

- 在基线 cf4301d、生产源码未改变时，相关 JVM baseline **9 类、108 tests、0 failures、0 errors、0 skipped**，Gradle 退出 0，耗时 779.71 秒。精确命令及输出：外部检查目录 `baseline-1798809934.log`；XML 副本 `baseline-results/`；机器记录 `results.jsonl`。
- 用例覆盖既有 DispatchIndex/DispatchResume、SessionConcurrencyManager/Lock、BackgroundDispatch、TaskListRows、SubagentBudgetGate、SubagentSkill 和 AgentExecutionBudget。此结果不是完整全量 tests、UI 设备验收或新规格已满足的证明。
- 已用 `verify-native-reuse.py` 核对缓存 source-built native 的 30 个 native/script 输入与 399 个 proot 跟踪输入、proot pin 以及 9 个库哈希。输入与当前基线一致，可供后续本地 release build 复用；本轮未重新构建 native，尚无 APK 输出。

- 旧行为复现已实测：同一份 `ChildDispatchBaselineReproductionTest` 在基线生产代码上 **4 tests、3 failures、0 errors、0 skipped**，恰为 same-parent、restored Unknown、Paused 三项未拒绝；Completed 正控通过。外部证据 `red-1798810777.log`、`red-results/`、`red-summary.json`，退出 1。测试 fixture 保持原字节以供集成后同例复测。
