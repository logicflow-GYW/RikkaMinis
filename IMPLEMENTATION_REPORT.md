# 上下文管理与模型交互统计实现报告

日期：2026-12-30。第五棒接续前四棒成果，继续独立审查并修复空 EOF 轮次、暂停保存期间队列输入和共享调用方暂停状态。第六棒完成交付脚本独立审查，核对冻结源码并接续最终验证与交付核验。第七棒核实 Lint 阶段环境再次中断，保留证据并仅恢复缺失验证，整理最终交付。最终验证结果见文末；实际 Android 设备验收未执行，不沿用先前未完成或失败的成绩。

## 源码与范围

- 仓库：`https://github.com/logicflow-GYW/RikkaMinis`。
- 调查、接手与远端 main 基线均为 `74fe5c36049e57f60dd9803273390956147ad1d7`；本轮重新执行 `git ls-remote` 核对。
- 工作目录：`/root/workspace/RikkaMinis`；隔离分支：`feat/context-controls-20261230`。保留并接续前四棒全部未提交实现，没有 reset、覆盖用户改动或改动 main。
- 范围包含三个全局开关、最终容量预检、可恢复暂停与冻结队列、真实 Resume、冷启和后台结算、持久化客户端轮次统计、v15→16 迁移、配置/聊天备份和七套语言。
- 未改 NativeOffload/提供方 API 协议、原生源码或签名配置。没有提交、推送、合并、发布、安装或替换用户应用，没有真实模型请求或工具副作用。

## 最终行为

设置 → 运行时限制 → 上下文管理新增 `runtime.autoContextOffloadEnabled`、`runtime.autoCompactEnabled`、`runtime.autoContextTrimEnabled`，默认均为 true，允许全部八种组合。设置、Registry、配置备份和执行侧同源；单键保存与主动写入通知保留 false，不覆盖其他键。恢复默认使用数据层常量。记忆参数独立成组，自动摘要关闭只禁用自动间隔控件，尾部参数仍可用。Token 用量面板显示三个状态和设置入口，全部新增文案覆盖英文、简中、繁中、德、日、韩、俄。

每个新启动的整理操作重新检查自身开关。force 卸载、RESCUE 摘要和服务商错误恢复均不能绕过策略；已经启动的摘要链可以完成。关闭不还原已有文件引用、摘要或工作历史裁剪。三个手动压缩入口继续可用，不隐式授权关闭的卸载或裁剪。

`ContextRequestPreparer` 统一重建最终投影，计入系统提示、工具 schema、续写提示、图片字节、最低输出和既有预检余量。只需缩输出时保留历史；否则只按允许的卸载→摘要→裁剪做有界恢复。每步后重捕投影；无收益、I/O 失败或仍不够时暂停。图片卸载关闭时仍允许摘要/裁剪移除承载图片的旧轮次，不能暗中替换旧图，也不能跳过图片预算。预检返回的消息、输出上限和思考参数直接用于分派，避免检查后再次改写。

上下文暂停先保存完整工具调用/结果配对、已输出文本/思考、工作投影、原运行和逻辑轮次身份；首次发送在等待摘要前耐久保存用户行及可读取附件。保存失败走真实错误，不能显示已安全保存。暂停结束流式占用、释放会话槽位并冻结所有队列入口；新输入耐久排队。Stop、清空、删除仍可清理。晚摘要可按合法锚点提交，但不能复活运行或排空队列。冷启依据 Room 暂停记录恢复处理入口。

“处理后继续”走专用路径：先只读检查当前历史/模型/策略/容量，条件不变时零分派、零额外提醒或占位。改变条件后再执行允许的整理，通过才从保存位置继续；同一挂起逻辑轮次沿用身份。缺失或损坏工作快照时从当前持久转录重建投影及续写意图。Tracker 使用独立 `CONTEXT_PAUSED`；定时任务保存 paused/requiresUserAction、释放 marker、保留失败 streak 和计划实例身份，不发成功通知或 heartbeat 重跑；Headless/RPC 及时返回暂停及原因。

面板改为“Agent 执行统计（会话累计）/模型交互轮次”。计数来自主聊天冷 Flow 开始收集时保存的客户端分派观察，按 stable logicalRoundId 去重；并行工具、思考块和气泡不参与计算。同轮内部网络重试/fallback 增加 attempt，轮次不增；工具下一轮、length 续写和明确重新生成产生新轮次。失败/取消保留已经发生的记录；预检阻断不计。摘要、标题等内部调用和子会话不重复混入父会话。

新空会话显示完整 0；旧历史无新记录显示 `—`，有记录显示已记录值及旧版未记录提示。编辑/删除单条消息、失败回滚或消息移动不搬移/撤销执行账本；清空/删除整会话才重置/删除。原有 token/费用账职责保持。

## 数据与恢复边界

AppDatabase 一次升级 15→16，新增暂停、耐久队列、分派事件和覆盖状态侧表，完整注册迁移与版本 guard；ProviderDatabase 保持 v12。迁移显式标记旧会话 `legacy_history`，没有 destructive fallback 或未经验证的16→15降级。

配置备份通过真实 Registry 往返三个 false，旧备份缺键保留当前值。聊天导出携带有界事件与覆盖状态；截断、缺字段、损坏或身份冲突明确降级。重复导入幂等，历史与覆盖更新共用同一 Room 挂起事务；写覆盖失败要回滚历史，取消继续传播。导入不恢复执行租约、不自动运行工具或模型。

SQLite 和外部请求不能原子提交。分派账本记录客户端观察，`delivery_state=unknown` 不证明网络送达，不作为计费凭证；进程崩溃窗口不能承诺供应商 exactly-once。工作快照保存公开投影，私有 native replay 只从匹配的原 DB 载体恢复，图片使用文件引用而非重复 base64 内联。

## 第三棒复审与修复

1. 损坏/缺失快照曾丢失 continuation intent，可能在不支持 prefill 的模型上发送裸 assistant 尾；恢复时改为按当前持久转录重建，保留 thinking-only 空串意图。
2. 预检和发送曾分别读取动态思考参数；`Ready` 现在携带最终 capture 的思考快照，实际 prefill 判定与发送共用。
3. 导入复用已有 attempt 身份但内容冲突时曾静默 IGNORE 并保留完整覆盖；现在保留本地事件、比对冲突并降级覆盖。新增回归先红后绿。
4. 恢复队列 receipt 的直接大行 DAO 读取绕过容错读取入口；改经短列归属检查及容错分页，已知但不可读取的 receipt 诚实失败，禁止重复插入/重排。
5. 提取聊天事务包装，恢复原有负控锚点；没有修改扫描器、豁免或删除负控。
6. 更正两项无效测试夹具：数字17低于既有最低轮次50；容量4096小于既有4000余量+1024最低输出，不能用于输出缩减成功重试。分别改为合法数字及8192窗口，保留原语义断言。队列 receipt 测试随生产归口更新，并保留丢弃回执/关闭复用负控。

独立报告在验证包的 `THIRD_ENGINE_REVIEW.md`、`THIRD_LIFECYCLE_REVIEW.md`、`THIRD_DATA_REVIEW.md`。架构合同已记录到 `docs/ARCHITECTURE.md` §5.4。

## 第四棒复审与修复

1. streaming 状态恰好在首次检查与 enqueue 二次准入之间结束时，拒绝接收的正文可能已经被输入框清空。现在拒绝前执行 `restoreComposerAfterRefusal(text)`；回归覆盖真实拒绝站点，并删除该调用验证守卫会失败。
2. 服务商的 context-window 终态同时携带 tool_use 时，旧路径拒绝执行工具并保存配对，却自动进入下一模型请求。现在在完整 assistant/tool_result receipt 都成功后、队列取出前进入独立上下文暂停。先用已编译旧 Engine 加新测试复现精确两项失败，再用修复后真实 Engine 验证；不改变工具执行和提供方协议。独立生命周期复审确认保存失败、Stop 与队列边界仍正确。
3. 第三棒全量单测实际为 11,655 项、17 失败、2 跳过，未被当作通过。旧断言涉及已移除的 EXHAUSTED 提前拒绝、错误横幅改为明确暂停、稳定 receipt 参数、三个 outcome flag 与新终态。按新合同重新钉住相应站点，保留删除、重复、伪造及越界负控。旧失败 XML 保留在验证包 `third-failed-full-results/`。
4. Baseline 场景改用真实 oversized→offload→compact/trim 历史投影，精确验证每步重估和实际发送内容。Prefill wrapper 显式转发新增 `trimContextHistoryResult`，避免 Kotlin 委托绕过测试自己的裁剪回调。旧 continuation 源码断言限定到其原本保护的两处空答复保存通路，不再误伤新增上下文暂停的安全回退；原有真实引擎内容保留测试继续运行。
5. 数据复审确认两套生成的 Room DAO 都使用 `RoomDatabaseKt.withTransaction` 包装整体导入。宿主 SQLite 对照确认四张迁移新表与 KSP 的字段、默认值、外键和索引一致；这不等于 Android Room 迁移已实际执行。

第四棒审查见验证包 `fourth-engine-review.md`、`fourth-pause-review.md`、`fourth-data-review.md`。源码冻结清单 `fourth-source-manifest.json` 覆盖 2,186 个 Android/shared 输入文件，聚合 SHA256 为 `daf886df4e4b0361a641b2d73058bba044104bc568b08f68aa06ca625b7d2213`；交付前再次核对。原生 source/build/产物由独立 manifest 记录。

## 第五棒复审与修复

1. 空 EOF 自动网络重试删除空答复后曾直接启动新逻辑轮次，违反同轮内部自动重试只增加 attempt 的口径。现在复用 logicalRoundId 与 requestPreparer；有可见文本的 length/EOF 续写仍新增轮次。新增四项真实 Engine 回归，旧 Engine 恰好两项身份断言失败，修复后四项全部通过。
2. 后续轮次进入容量暂停时，第一次队列快照与发布暂停之间的新输入曾可能只留在内存。现在在快照前按 streaming claim/epoch 安装临时 pendingContextSend，令该窗口新输入也走耐久保存；保存失败/取消只清理自己安装的标志，不提前展示安全保存，也不清掉其他运行。新增真实 VM/gateway/Room 的正文加附件冷启竞争回归和失败清理回归；本机无设备，只有编译证据，未执行这两项设备测试。
3. 异步 chat.status 原先只报告 isRunning=false，CLI 错误 detail 未保留暂停原因和处理标记，Subagent 还把已保存的暂停说成未投递。现在查询本机会话持久暂停并返回 Paused/pauseReason/requiresUserAction；CLI 兼容原错误码、退出码和协议，增加暂停诊断；Subagent 明确需要用户处理后继续，不建议重投递任务。状态查询以仍在运行优先，正常 preparing_request 不误报需用户处理；冷启后未完成的 preparing_request 显式待处理。
4. 第五棒首次统一单测在编译期间因上述新缺陷被主动停止，exit 143，原日志保留为 preliminary 记录，不算测试失败或通过。首次最终扫描随后检出 pendingContextSend 的 sibling ownership 不一致。发布/完成/重写清理现按引用身份限定，显式用户 clearChat 使用守卫既有的 release-ok 注释说明其作废全会话的语义；没有修改扫描器。目标守卫已通过。旧编译进程已停止，最终从 clean 重新构建，避免中止编译留下缓存影响。前置/扫描失败日志保留为 fifth-before-ownership-*；最终证据为新的 fifth-final-*。

独立审查报告：`fifth-data-review.md`、`fifth-pause-review.md`、`fifth-background-review.md`。外部 Kotlin/JUnit 装置使用实际生产类，替身和运行边界在各报告中明确；不能替代全量 Gradle 或 Android 设备证据。

## 验收映射

“JVM”代表真实生产类配显式 transport/存储叶子替身；不冒充实际 Android/Room/模型服务执行。“仪器”代表已提供设备测试源码，其编译和执行状态分别见下表及最终命令结果。

| ID | 对应验证与覆盖 | 设备/剩余边界 |
| --- | --- | --- |
| C01 | RuntimeContextManagementFieldsTest、RuntimeContextManagementBackupTest：默认、八组合、单键、主动通知、真实备份false和旧备份 | 设置触控与外部写入界面同步需真机 |
| C02 | ContextControlsEngineTest 八组合/实时策略；自动入口自身守卫审查 | 真 VM RESCUE 额度与在途关闭操作未设备执行 |
| C03 | Engine 最终投影/系统schema/续写测试；首次发送仪器测试 | 真实 VM 首发/旧usage接线仪器未执行 |
| C04 | provider correction、output-only retry、content-filter fallback 测试 | 服务商 transport 为本地脚本替身 |
| C05 | 八组合 no-op阻断/all-off fitting JVM | 真卸载文件零新增/UI卡未设备执行 |
| C06 | offload关闭、允许trim/summary移除旧图的真实Engine JVM；ImageElisionPlanTest | 实际文件系统故障/界面未设备执行 |
| C07 | 无收益恢复有界、trim后重捕投影；图片/卸载失败保留原内容审查 | 真实卸载I/O失败及保留轮次边界未设备执行 |
| C08 | toolBatchPersistsBothSidesBeforeNextRequestPauses、ContextCapacityPartialSaveTest | 保存receipt叶子为替身；真实Room持久性未设备执行 |
| C09 | 保存失败Engine测试、工作快照写盘故障/Stop commit竞争仪器测试 | Stop/clear/delete生产入口已审查；仪器未执行 |
| C10 | QueuedMessageStableReceiptTest；真实VM冻结/withdraw/cold reload、暂停保存窗口新输入及附件仪器 | 生产queue取出前守卫审查；设备竞争未执行 |
| C11 | 条件不变Resume不写行/不分派仪器源码 | 未设备执行 |
| C12 | 大窗口后成功Resume并单次消费队列仪器源码；Engine pending-round测试 | 未设备执行 |
| C13 | 冷启纯文本、附件、首次摘要等待、快照缺失/损坏仪器源码；ContextWorkingHistoryCodecTest | 未设备执行 |
| C14 | 在途超时禁止第二摘要/trim、原投影可容纳Engine测试；暂停后手动摘要晚完成仪器 | 先在途再超时暂停、跨epoch晚回调竞争未设备执行 |
| C15 | 三手动入口与能力路由审查；晚手动摘要仪器 | 手动菜单、slash、长按实际交互未设备执行 |
| C16 | SessionRunOutcomeTest/ContextPauseReducerTest；claim守卫、暂停出口和租约释放审查；成功Resume仪器 | 设备取消/并发租约竞争未执行 |
| C17 | SessionRunOutcomeTest、ScheduledTaskLateSettlementTest、ContextPauseStatusTest、SubagentSkillTest、CLI detail行为测试和Headless生产路径审查 | Tracker→通知/调度/Headless全闭环未设备执行 |
| S01 | 新会话完整零/普通一轮：Repository、Engine测试 | 实际UI未设备执行 |
| S02 | parallelToolsAndThinkingBlocksDoNotBecomeExtraModelRounds（5工具=2轮） | transport/工具叶子为替身 |
| S03 | 同测试：两思考块不增加轮次 | 同上 |
| S04 | continuationRoundsAreDistinctAndResumeRetainsPendingRoundIdentity | 同一气泡续写3轮；实际worker未设备执行 |
| S05 | 网络retry、空EOF普通/续写内重试、output-only、content-filter fallback复用round测试 | DAO去重另有Repository测试 |
| S06 | 预检零分派、写账失败不retry、已分派取消保留测试 | Flow冷收集边界已审查；实际worker未设备执行 |
| S07 | Repository去重、owner-check、pending round测试；冷启Resume仪器 | 真进程终止恢复未设备执行 |
| S08 | 显式legacy coverage、未知显示函数、Repository测试 | 旧库实际Room升级/打开未设备执行 |
| S09 | purpose排除、单一持久来源；Engine/Repository测试和UI审查 | UI轮换/流式结束未设备执行 |
| S10 | Repository reset、迁移仪器FK/whole-clear/rollback；无单消息FK设计 | Room真实执行未设备验收；原费用账独立 |
| S11 | ChatExecutionBackupTest、ChatExecutionImportIntegrationTest、冲突旧红新绿；真实Room触发器导入回滚仪器 | SQLite回滚仪器未执行 |

仪器装置仅替代 `Context.startService` 平台叶子，写入生产格式的 JSONL/result/terminal。真实 VM→Engine→gateway/reader→Room 和账本路径保留；没有真实模型费用或工具调用。它跳过真实 worker Binder/PID/进程接收竞争，不能用来证明该协议本体。

## 最终命令与交付物

第六棒复核了最终 clean、全量扫描、全量单测和仪器测试编译的成功退出记录。环境于约 09:33 UTC 在 `minifyReleaseWithR8` 阶段中断，原构建无完成退出记录；确认原 runner、Gradle 和收尾进程均已退出后，保留该日志为 `fifth-final-build-interrupted-environment.log`，仅重新顺序执行构建和 Lint。文件集合及内容仍与 2,188 个输入的冻结清单完全一致，已完成的四项成绩保留。中断事件见 `fifth-final-interruption.json`，不记为构建通过。

第七棒接手时，约 09:59 UTC 后 Lint 分析和收尾进程已全部退出，Lint 没有完成退出码。保留中断日志 `fifth-final-lint-interrupted-environment.log` 与事件 `fifth-final-lint-interruption.json`，复核冻结输入集合和内容完全不变后只恢复 Lint，其余五项通过记录保留。

最终统一验证已经完成。全量扫描 **122/122** 通过；Release 单测 **11674 项，0 失败、0 错误、2 跳过**。仪器测试源码编译、指定版本 Lint、R8 Release 构建均退出 0。设备测试没有执行。

| 最终验证 | 退出码 | 耗时（秒） | 日志 |
| --- | --- | --- | --- |
| clean | 0 | 32.67 | `fifth-final-clean.log` |
| scan | 0 | 290.78 | `fifth-final-scan.log` |
| tests | 0 | 1039.98 | `fifth-final-tests.log` |
| instrumentation | 0 | 388.94 | `fifth-final-instrumentation.log` |
| build | 0 | 826.06 | `fifth-final-build.log` |
| lint | 0 | 1093.5 | `fifth-final-lint.log` |

最终源码清单 `fifth-final-source-manifest.json`：2188 个输入，SHA256 `2259545a67e09ba9a4c49615a59ecb5f9d9b2537bb9bf151f835cd364f008693`；交付前逐文件核对无变化。

APK：`RikkaMinis-context-controls-local-release.apk`，14742255 bytes，SHA256 `15b7851c5df7136a2a5929de7514766dc575d0d60207091465fb4ecb33422633`。9 个打包原生库逐文件与 staging hash 一致（含5个本次 source build），rootfs、无 retired asset、debug leak gate、APK 证书与签名检查均通过。实际签名证书见 `APK_VERIFICATION.json`，本地构建未发布、未安装。

全部命令、日志和结果均对应本轮最终源码；历史被中止/失败的验证单独保留，不冒充本轮通过。跳过的测试：`com.rikkaminis.app.sandbox.offload.FastioCopyTest.copyDeleteFallback cleans up a half-copied target it created`、`com.rikkaminis.app.ui.chat.ComposerLiveSourceTest.negative control - a missing burst cancel fails the flush probe`。

交付目录：`/root/workspace/RikkaMinis-context-controls-delivery-20261230`，包含完整可应用补丁、报告、APK、校验证明、接手说明及验证证据包。补丁通过独立临时 Git index 正向应用并比对整树，真实 index 不变。设备迁移、暂停冷启、13项生命周期仪器执行和七语言小屏仍未验；这些边界未被宣布为全部验收完成。完整命令、环境、退出码、耗时记录在验证包 `fifth-final-command-results.json`；本地目录为 `/root/workspace/context-controls-validation/`。本地 ARM64/JDK17/SDK36 环境使用外部 aapt2 覆盖，未改工程构建配置。

前一棒和首轮 targeted run 的 MockWebServer shutdown 失败不能作为产品回归结论。本轮独立 `LoopbackProbe` 在默认 JDK17套接字实现复现，传统套接字实现正常退出；本轮正式 Gradle 验证统一用 `JAVA_TOOL_OPTIONS=-Djdk.net.usePlainSocketImpl=true`，只调整本地运行环境，未改生产网络代码或弱化测试。

本地 APK 使用 Release 构建变体和 Android Debug 证书，采用 APK Signature Scheme v2。证书 SHA256 为 `6b695c9de9162056ec04ca093ea35f51159e10c657b44c4b291e451dda60a5f5`，签名校验完整输出见 `APK_VERIFICATION.json`。

当前 `adb devices -l` 没有可用设备。真实Room v15→16/新建库打开、触发器回滚、13项暂停生命周期仪器执行以及七语言小屏实际界面仍未验，不称全部设备验收完成。没有自动推送、合并、发布或替换应用。
