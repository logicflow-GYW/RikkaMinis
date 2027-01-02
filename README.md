# RikkaMinis — Android

[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Android%20arm64-brightgreen.svg)](#安装)
[![Build](https://github.com/logicflow-GYW/RikkaMinis/actions/workflows/build-apk.yml/badge.svg)](https://github.com/logicflow-GYW/RikkaMinis/actions/workflows/build-apk.yml)

**简体中文** · [English](README_EN.md)

**你的私有、端侧 AI 智能体。**

RikkaMinis 是一个个人专用的 **Android-only** 构建，杂交了两个项目：
引擎与代码库来自 [OpenMinis](https://github.com/OpenMinis/OpenMinis)，
UI 与交互逻辑则受 [RikkaHub](https://github.com/rikkahub/rikkahub) 启发——
包括聊天历史抽屉、极简顶栏、消息流布局，以及消息流跟随、输入栏聚焦这类交互行为。

它在 GitHub Actions 上构建可用的 APK 并自动发布。

OpenMinis 核心把领先的模型——Claude、GPT、Gemini 等——带进原生移动体验，
并给它们一台真正的计算机：设备上运行的完整 Linux Shell、浏览器自动化、
可扩展技能、持久记忆，以及深度的系统集成。

> **个人 fork，主要为自用。** 我修的是自己需要的东西，欢迎大家拿来用，
> 但请别期待活跃的支持或功能请求。要改自己的版本，欢迎随时 fork 一个。

---

## 安装

**→ [下载最新 APK](https://github.com/logicflow-GYW/RikkaMinis/releases/tag/android-latest)**

只在 `main` 的推送触及 `src/android/**`、`src/shared/**`、`deps/**` 或
[`build-apk.yml`](.github/workflows/build-apk.yml) 时，才会自动构建并发布 APK。
纯文档更新不会发新包；只改扫描或诊断脚本时会走独立的静态检查工作流，不会发包。

`android-latest` 是**滚动发布**：下载链接及资产文件名固定。发布流程把标签移到
本次构建提交，再替换 APK。**安装请下载页面里的 `.apk` 资产**；要找到该 APK
的准确源码，认准 Release 说明里的 `Commit`。`main` 可能还有发包后的文档提交。

安装要求：

- **arm64-v8a** 设备（任意现代手机），**Android 8.0+**
- 设备提示时允许安装未知来源应用
- **签名与升级**：同一私有发布密钥签名的新版可以覆盖安装，保留数据和设置。
  若从 2026-10-27 签名轮换前的旧包升级，先备份，再卸载旧包。

```
SHA-256  AD:DF:D7:C6:56:06:EB:E7:05:07:5B:2E:B1:9C:A7:B8
         21:16:72:48:D7:D8:BE:F0:B1:75:0B:8F:12:D4:85:14
```

用 `python3 scripts/apk_cert_sha256.py <apk>` 校验下载。

---

## 这个 fork 改了什么

起初这是一个纯构建 fork，现在也维护 Android 端的功能和可靠性。
[2026-11-20～22 协议整理](docs/stability/2026-11-22-surgery-final.md)记录了最近一轮
跨域改动：回合提交、取消、恢复、调度与 Provider 终态各自变成了显式协议，
每条的入口、绕过症状和守卫测试见[跨边界协议不变量](docs/stability/protocol-invariants.md)。
[2026-11-18～19 稳定性复盘](docs/stability/2026-11-19-review.md)是上一轮。

### 应用改动

- **本地备份与恢复。** 设置 → 存储 → 备份与恢复 导出一个可移植的 JSON
  文件，可在另一台安装上导入。涵盖提供方/模型配置与分组、可选 API 密钥、
  环境变量、应用/智能体/聊天默认值、Soul、完整技能（SKILL.md 连同捆绑脚本、
  引用与资源）、持久记忆、MCP 服务器配置，以及聊天历史（纯文本，默认最近
  90 天，窗口可在备份设置中调整）。
- **WebDAV 远程备份。** 设置 → 存储 → 备份与恢复 可将备份推送到
  WebDAV（Nextcloud、坚果云、Synology 等），并上传、列出、恢复或删除远端备份。
  公网服务地址须用 HTTPS；明文 HTTP 只允许回环地址和受支持的私网 IPv4 字面量。
  备份/恢复使用应用级任务，离开设置页后仍可继续，不代表进程被系统回收后也会继续。
  长任务结束时给出系统通知，并避免重复触发。
- **手动备份的缺失明细。** 配置备份中，每个会话最多保存最近 200 条消息，
  每段普通文本最多 4000 个字符。模型请求事件另有上限，每个会话 256 条、
  整包 4096 条。若本地导出或 WebDAV 上传有缺失，可在备份页按会话核对
  消息遗漏、文本缩短、读取失败和轮次记录不完整的情况。
- **每日自动备份。** 默认关闭。开启后，应用在每天首次进入前台时检查，
  打包配置、技能、`shared/` 产出和持久记忆等。应用内和已配置的 WebDAV
  `auto/` 目录各保留最近 **3 份**。自动备份不包含聊天历史，默认排除 API
  密钥、OAuth 令牌与环境变量值。换机恢复后按需补填凭据。
- **外部冗余副本。** 此开关默认开启。存储权限允许时，应用在
  `Download/RikkaMinis/backup/` 持续更新镜像，并在生成自动备份时将最近
  **7 份** 快照保存在该目录的 `auto/` 下。关闭开关会停止后续外部写入和轮换，
  保留已有文件，应用内与 WebDAV 自动备份仍按原设置运行。
- **环境变量分组。** 设置 → 环境变量 支持把变量归入自定义分组：列表按组
  分节显示，未分组的排在最后，变量多了也不再是一长条平铺列表；分组随备份
  导出/导入一起走。
- **诚实的排除项。** 聊天历史仅以纯文本携带：媒体（图片/视频）和附件文件会被
  丢弃，只包含最近 N 天的活动（0–365，默认 90；0 表示禁用聊天历史）。
  挂载文件夹的授权无法在 Android 设备间迁移，MCP OAuth 客户端密钥/令牌
  从不导出——OAuth 认证的 MCP 服务器在恢复后必须重新授权。
- **聊天 UI 打磨。** 消息链接可以聚焦并高亮某条消息；导航标题左对齐；
  当前模型选择器位于输入栏内；附件与命令操作排布更紧凑。
- **左滑聊天历史抽屉。** 聊天界面从左侧边缘（或通过汉堡按钮）滑出会话列表，
  无需离开当前聊天即可切换历史会话——或开启新对话。抽屉与会话列表保持一致：
  相同的分组、分类图标与相对时间戳，当前会话高亮，长按可删除会话。
- **UX 打磨。** 进入应用不再自动弹出键盘——输入栏只在你点击时才聚焦。
  输入栏中的工具结果缩略预览默认关闭（在 设置 → 外观 中切换）。聊天的
  "…" 菜单可导出当前会话（JSON 或纯文本，位于 Slash Commands 与 Token Usage
  之间），且不再列出 Clear Chat——它与 New Chat 重复，还可能留下一个空的
  幽灵会话。设置及其顶层子页（外观、备份、环境变量、日志、MCP、记忆、
  提供方、技能、Soul、存储、用量）去掉了冗余的顶栏返回箭头——改用系统返回
  手势 / 底部导航处理；编辑、向导与权限流程页面保留返回箭头。
- **更简洁的输入栏。** 专用的语音聊天快捷入口及其内嵌 UI 已被移除。
  Android 面向智能体的语音工具不受影响。
- **Termux 驱动的终端。** 应用内终端从自研 ANSI 仿真器（约 2200 行）换成
  [Termux](https://github.com/termux/termux-app) 的 `terminal-view` 0.118.0
  引擎（JitPack 依赖）：PTY 生命周期、ANSI/CSI/OSC 解析、TUI 兼容性、
  键盘与文本选择全部交给上游引擎处理。输出经两层截断（PersistentShell
  层 128KB + 终端消毒层 50KB），防止海量输出刷爆界面。
- **提供商置顶。** 提供商列表支持将常用提供商固定到顶部的「常用」专区，行尾菜单一键设/取消常用。
- **记忆页管理改进。** 记忆页文件列表支持「查看更多」展开/收起。
- **设置一致性修复。** 恢复的偏好会刷新实时设置界面，此前缺失/断连的设置键
  现已注册并纳入备份。
- **子代理派发默认开启。** 已手动关闭的设置会保留。可在「设置 → Agent 运行时
  → 运行时限制 → 子代理派发」关闭，届时工具列表会移除 `spawn_agent`，
  `minis-sessions-cli send` 会返回 `SUBAGENT_DISABLED`。派发会消耗模型用量，
  并可能创建会话、运行工具。会话不能给自己派发任务。有父会话的子任务在
  执行期间不能继续派发。每个父 run 最多创建一个 child，同一父会话同时只允许
  一个未终结 child；等待超时、暂停、恢复后状态未知都不自动解锁或重派，应先核对原任务。
  父子是独立的运行额度：child 上限与全局设置取较小值，试点上限为 32 回合、
  32 次 provider 尝试、48 次工具、24 条 shell、4 次压缩、2 个并发工具、10 分钟。
  child deadline 中断后保存进度并暂停；取消/持久化收尾仍需完成。token hard cap
  尚未接通，不声称共享父子 token 或调用总账。关闭派发开关只禁止新派发，运行任务仍需明确停止。
  CLI 新建 child 同样走统一准入，需核实 socket 对端所属 agent shell 及原 run；
  无法确认来源时返回拒绝，纯交互终端不保证支持 `send`。`send --session` 继续普通
  会话不套新 child profile。子代理仍有普通完整工具权限，任务需写明允许修改的目录和验证要求。
- **长对话自动摘要压缩。** AI 回答过程中上下文接近上限时，先用上下文压缩器
  把最老的回合折叠成 `<context-summary>`（替代原先直接硬裁剪丢最老消息、
  并在回答中插入生硬的 "trimmed N messages" 压缩线的行为）；硬裁剪只作为
  最后的兜底硬上限。系统提示词也澄清了工作目录的会话隔离语义：
  `workspace/attachments/offloads/browser` 是每会话私有（物理位于
  `minis-sessions/<sid>/`），只有 `shared/memory/skills/mcp-servers/mounts`
  跨会话共享。
- **GitHub 内置集成。** 完整能力见下文
  [内置平台集成](#内置平台集成github)。GitHub 运维技能直接打进 APK，
  构建系统提示词时根据是否配置 `GITHUB_TOKEN` 动态计算可用能力等级，并把
  「内置集成」表格注入系统提示词。

**协作模式。** 这个 fork 本身是在人机协作闭环中用它自己开发的——你（决策/验证）
+ AI agent（执行/迭代）+ 外挂平台（编译/发布/存储），循环迭代。详见
[docs/DEVELOPMENT_LIFECYCLE.md](docs/DEVELOPMENT_LIFECYCLE.md)。

### 查找消息与接续任务

打开聊天历史抽屉，右上角有两个入口。

- **搜索消息** 可以按会话、角色和本地日期筛选已保存的用户与助手正文。用空格
  分隔关键词，每条结果须包含全部关键词。`%` 和 `_` 按字面匹配。点结果可跳到
  原消息并高亮。命令行的 `minis-sessions-cli search` 也按相同规则匹配正文。
- **任务管理** 按父会话归组子任务，可筛选运行中、排队中、已暂停和最近记录。
  点已完成的回执可定位回答。停止按钮只取消该派发编号对应的运行。

在「任务管理 → **模板与产物清单**」中选择已保存的会话，为调查、改动、验证和交付
各步填写输入、预期输出和停止条件。保存为模板后，其他会话可复用目标、执行器要求
和步骤。核验结果按会话保存在本机。填好仓库、目标提交和完成证据后，手动标记
已核验。更换仓库或提交会提示重新核验。交接时填写产物位置、下一步和禁止重复的
操作，点「复制交接记录」后核对并转交。执行器要求由接手方核对，模板不会自动调用
模型或传输文件。跨会话共享文件请用 `shared/`。模板与清单不随配置备份导出。
删除会话会移除对应清单，独立保存的模板仍可复用。

聊天菜单 → **Token 用量** 分别显示会话累计轮次与本次运行剩余的轮次、模型请求
尝试、工具调用和时间，以及运行中和排队的会话数。同轮重试或切换备用模型会增加
尝试次数，累计轮次只算一次。子会话单独统计。服务商剩余额度未知。

- **预算用尽** 时任务暂停，后续输入留在队列。在原会话手动继续会获得新的运行预算。
  如果因上下文不足暂停，先调整模型、窗口或上下文，再继续。
- **临时限流** 时，同一模型条目的会话共享等待期限。只有服务端明确给出
  24 小时内的重试时间、没有可用备选且该次请求尚无返回内容或工具活动，
  应用才会安排一次到期恢复。恢复前会复核模型与上下文。停止任务会取消自动恢复。
  定时任务、工具结果不明、额度耗尽或恢复后再次限流时，需要手动处理。
  应用进程被回收后，重新打开
  原会话可检查已保存的暂停。

在应用内 Shell 查询时，将 `$SESSION_ID` 和 `$DISPATCH_ID` 换成相应的会话和派发编号。

```sh
minis-sessions-cli rounds --id "$SESSION_ID" -q --compact
minis-sessions-cli status --id "$DISPATCH_ID" -q --compact
```

- 聊天内调用 `rounds` 可以省略 `--id`。若 `coverage_complete=false`，
  `recorded_rounds` 只表示已知轮次，没有可用记录时为 `null`。
- `spawn_agent` 同步等待时让出父会话的并发名额。`send --wait` 遇到父会话
  占用名额且并发已满时可转为异步，返回 `wait_deferred=true`。目标会话忙、
  正在编辑、留有草稿或暂存了附件时，后台发送会被拒绝。
- `Running` 表示已受理。等待超时后任务仍可能完成，请用原 `dispatch_id`
  查 `status`，完成后按 `assistant_message_id` 核对回答。若显示 `Paused`，
  请打开原会话检查进度。恢复后可用原编号查结果。超时回执的编号在
  `data.detail.dispatch_id`。在会话内只能查询本会话或直接子任务的回执。
  本机保留最近 64 条历史回执。每个会话可续跑的暂停回执单独保留。
  进程重启后，原来仍在运行或等待超时的派发标为 `Unknown`。
  结果不明时，先核对会话和外部操作，避免重复派发。

### 构建与发布改动

- **proot 从源码构建。** 沙箱引擎来自 `deps/proot` 子模块 + `deps/build_proot.sh`
  + vendored 的 `deps/talloc`，在 CI 中用 NDK r28 编译。Alpine rootfs
  （`alpine-minirootfs.tar`，8.5 MB）作为预置资产随仓库提交，运行时由
  `RootfsManager` 解包——proot 二进制本身不提交，完全可复现。
- **其余原生库按需 vendored。** `libpty_bridge.so`（遗留，已无 Kotlin 调用者）、
  `libandroidx.graphics.path.so`、`libc++_shared.so`、
  `libdatastore_shared_counter.so` 按原样提交；`libjieba_jni.so` 与
  `libminis_crash_handler.so` 由 CI 从 `src/main/cpp/` 重新编译——它们的 JNI
  符号内嵌 Kotlin 包名，上游二进制导出的仍是旧包名。

- **持续集成**：静态扫描、JVM 单测、Android Lint 与 APK 构建并行；四项通过后才可发布。
  Android 仪器测试在 CI 只编译，不在设备上执行。若 `scripts/scan/` 有改动，或无法
  证明扫描器未改，才运行对应夹具；也可用独立的 `scan-gate-push.yml` 运行。不改代码
  的文档更新不发新 APK。详见[构建指南](BUILDING.md#continuous-integration)。
- **静态扫描门禁**：`scripts/scan/scan.sh` 读取 `scan_blocks.sh`，由 `scan_parallel.py`
  并行运行、按注册顺序汇总（设 `MINIS_SCAN_JOBS=1` 可串行）。实际数量及运行证据见
  [稳定性复盘](docs/stability/2026-11-19-review.md#验证证据)。覆盖四类：
  - **数据与资源契约**——四处同步（数据类字段在 Model→Entity→toSnapshot→toProviderConfig
    四层必须同步，缺一层字段会静默蒸发）、i18n 孤儿键（检查代码引用和默认字符串资源，
    提示缺失翻译）、备份流式导出、Room 迁移形状；
  - **结构守卫**——枚举解析安全（禁裸 `valueOf`）、provider 进程边界（app 进程不得
    直接调 provider 网络入口，只能由 `:modelservice` 持有）、接线门（日志脱敏 /
    返回值必须被消费 / permit 必须归还）；
  - **行为见证**——agent trace 回放（`AgentTraceRecorder` 的 schema 2.0 JSONL 按
    golden 断言工具序列 / 终态 / 禁用工具，schema 见
    [docs/stability/trace-schema-v2.md](docs/stability/trace-schema-v2.md)）、
    压缩决策、UI 状态机 pin（标签页生命周期 / 浏览器销毁唤醒 / 抽屉状态）；
  - **静态原语自测**——验证扫描门共用的 `_kotlin_lexer` / `_kotlin_ast` /
    `_kotlin_valueflow` 等 Kotlin 解析原语。
  任何一条硬失败都会中止构建。
- **iOS 源码已移除。** `src/ios/` 已删除；本树仅限 Android。
- **自动发布。** 成功构建会把 APK 发布到 `android-latest` release。
- **小号线（alt 构建）。** `rikkaflow/RikkaMinis` 是同一棵树的一条镜像线，
  只差一处：构建时注入 `MINIS_APP_ID_OVERRIDE=com.rikkaminis.app.lab`，产物与
  稳定版**同设备共存**（各自数据目录与进程名），同时也是主号那棵树处于手术中时的
  可用构建。它跟随上游 main 自动同步（每晚或手动派发）。详见
  [docs/ALT_ACCOUNT.md](docs/ALT_ACCOUNT.md)。
- **精选技能打进资产包。** 仅 `skill-creator` 与 `github-ops`（含脚本）随 APK
  一起打包在 `assets/skills/`，安装即自带；其他技能由用户自行导入。记忆治理规则
  已下沉到每个会话默认系统提示词，不再作为可选技能。
- **GitHub 集成状态动态注入 system prompt.** 内置 `github-ops` 带一份
  `requirements.json` 声明它需要的环境变量，运行时按「哪些配置了」推导能力等级，
  把结论作为 `[IntegrationStatus]` 日志输出 + 「内置集成」表格注入系统提示词。


**为什么 proot 从源码构建？** 沙箱引擎 `libproot.so` 需要用上游的 Android 10+
W^X 绕过补丁构建。通过 AGP 的 CMake 块产出的二进制能编译通过，却在运行时以
`execve("/bin/sh"): Permission denied` 失败——终端永远打不开。因此本 fork 用
`deps/build_proot.sh`（上游支持的路径——与官方二进制相同的源码、相同的 NDK
工具链）而非 CMake 来构建它。`externalNativeBuild` 保持禁用，AGP 因此不会覆盖
vendored 的 pty_bridge 等库；jieba 与 crash_handler 则由专用脚本
（`deps/build_jieba.sh` / `deps/build_crash_handler.sh`）在 CI 中重建。

**权衡：** `src/android/app/src/main/cpp/` 下的改动不走 Gradle 编译——
proot / jieba / crash_handler 由各自的脚本构建，其余 cpp 改动需要恢复 CMake
块并在 CI 中安装 NDK。Kotlin、UI、提示词与模型集成不受影响——正常构建。

---

## 内置平台集成（GitHub）

> 本 fork 在应用内置提示词中动态说明 GitHub 技能当前可用的能力，
> 让智能体不用靠试错判断是否已配置对应 token。

### GitHub 集成做什么

| 平台 | 技能 | 能做什么 | 需要的 token | 最低 / 完整等级 |
|---|---|---|---|---|
| **GitHub** | `github-ops` | 推送代码、触发 CI、管理 issue/label/release/PR、查状态 | `GITHUB_TOKEN` | Tier 1 只读 · Tier 2 完整 |

配置入口：**Settings → Environments**（或 `minis-config envvars`）。Token 本地保存，
不会出现在日志中，默认不纳入备份导出（除非显式勾选「包含机密」）。

### 能力等级怎么算（`buildIntegrationStatus`）

GitHub 内置技能的 `requirements.json` 声明所需环境变量。运行时对照应用
环境变量存储计算 Tier 1（只读）或 Tier 2（完整），并将结果写入
`[IntegrationStatus]` 日志、注入 system prompt 的「内置集成」表格。未配置时标为
「🔒 需配置」，不会误标为可用。

### 技能存储

用户导入的技能仍由通用技能仓库管理。应用不因 APK 内置技能名单变化而删除已保存
的技能；本地 `/var/minis/skills/<skill>/` 内容优先，没有时才回落到 APK 的内置资产。

---

## 它能做什么

| | |
|---|---|
| **自带模型** | 通过 API 密钥和服务地址配置 Claude、GPT、Gemini 及其他兼容服务。 |
| **真正的 Linux Shell** | 设备上运行沙箱化的 Alpine Linux 环境——智能体可以安装软件包、运行脚本、操作真实文件。 |
| **设备集成** | 日历、联系人、剪贴板、定位、媒体、闹钟、通知等，作为工具开放给智能体。**无障碍服务**进一步提供读屏 / 点击 / 滑动级的 UI 自动化；**Shizuku** 授权后可执行 `pm` / `am` / `cmd` / `settings` 等特权命令（能力面等同 `adb shell`，需单独安装并授权）。 |
| **定时任务** | 按计划自动唤起智能体：一次性 / 每天 / 工作日，到点执行预置 prompt，结果写回会话并通过通知告知——触发不要求应用停留在前台。 |
| **大目录高速原语** | 沙箱里的 `rm` / `cp` / `tar` / `du` 有原生实现兜底（`minis-fastio`），绕开 PRoot 每次系统调用 100–200 µs 的翻译税：2 万条目删除实测 6.0 s → 0.84 s，复制 23.0 s → 3.2 s。内容搜索仍用 ripgrep。 |
| **浏览器自动化** | 智能体可以代表你浏览并操作网页。 |
| **技能与记忆** | 可扩展技能 + 跨会话的持久记忆。完整技能包与记忆文件包含在本地备份中。 |
| **平台集成** | 内置 GitHub 集成，按配置的 token 动态注入可用能力（详见上节）。 |
| **本地备份与恢复** | 把配置、凭据（可选）、技能、记忆、MCP 服务器与聊天历史（文本、最近 N 天）导出到一个可移植的 JSON 文件。 |
| **工作区** | 把工作组织到独立上下文中，通过 `minis://workspace/` 访问。工作区、附件、offload 与浏览器目录是**每会话私有**的（`minis-sessions/<sid>/`）；跨会话共享的只有 `shared/`、`memory/`、`skills/`、`mcp-servers/` 与挂载目录。 |
| **原生卸载（offload）** | 繁重或平台特定的工作交给原生代码而非沙箱处理。 |

**→ [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)** — 系统全貌与复杂度边界（哪些是继承的、哪些是本 fork 自写的）。

**→ [稳定性复盘](docs/stability/2026-11-22-surgery-final.md)** — 最近一轮跨域改动、发布状态与验证边界；改代码前先看[跨边界协议不变量](docs/stability/protocol-invariants.md)。

**→ [OpenMinis/MinisSkills](https://github.com/OpenMinis/MinisSkills)** — 现成技能。
为 Claude、Codex、OpenClaw 或 Hermes Agent 构建的技能通常可以直接在 Minis 中运行。

**→ [OpenMinis/AwesomeMinis](https://github.com/OpenMinis/AwesomeMinis)** — 精选的
用例与工作流合集。

---

## 本地构建

```sh
git clone --recurse-submodules https://github.com/logicflow-GYW/RikkaMinis.git
cd RikkaMinis
# Release APK 的完整本地构建（NDK r28）
./deps/build_proot.sh
./deps/build_crash_handler.sh
./deps/build_jieba.sh
cd src/android
./gradlew assembleRelease
```

需要 JDK 17、Android SDK（compileSdk 36）和 NDK r28。构建细节见 [BUILDING.md](BUILDING.md)。
没有设置 release 签名变量时，本地构建使用 debug 签名，不能覆盖安装官方 release；
跨签名卸载前先备份本地数据。

---

## 跟上上游

上游是单向镜像，不接受 pull request。**本 fork 已停止跟随上游 rebase 同步**：
包名迁移（`com.openminis.app` → `com.rikkaminis.app`，741 个文件）之后，两棵树
的差异已经大到整树重放不再现实。

上游的改动改为按需**融合**——需要某个上游修复时，挑出对应 commit 手工移植，
而不是整树重放。

有一条约束仍然成立：原生库与 Kotlin 源码必须**配对**。vendored 的
pty_bridge 等库，以及由 CI 从 `src/main/cpp/` 重建的 jieba / crash_handler，
都绑定到 Kotlin 侧的类名与方法签名——搬运上游改动了 JNI 边界的 Kotlin 时，
必须在同一次改动里同步更新对应的 C++ 源码或 vendored 库
（`./scripts/sync_official_binaries.sh`；jieba / crash_handler 走
`deps/build_jieba.sh` / `deps/build_crash_handler.sh`），否则应用会在运行时崩溃。
proot 例外：它由 CI 从源码构建（`deps/build_proot.sh`），只需在上游升级时
bump `deps/proot` 子模块。

**→ 历史上的 rebase 同步流程、冲突文件清单与恢复方法见
[docs/SYNCING_UPSTREAM.md](docs/SYNCING_UPSTREAM.md)**（保留为参考，不再是常规操作）。

---

## 隐私

本 fork 不添加任何追踪，上游也没有。具体来说：

- **无分析或遥测 SDK。** 没有 Firebase、Crashlytics、Sentry 或类似组件。
- **崩溃报告留在设备上。** 包含 ACRA 但仅 `acra-core`——未配置任何网络发送器。
  报告写入本地文件，并在应用的日志界面中展示。
- **不收集设备标识符。** 没有 IMEI，没有广告 ID。
- **发布构建中没有调试服务器。** 开发用的本地 JSON-RPC 服务器位于
  `127.0.0.1:5321`，由 `BuildConfig.DEBUG` 门控，并已从这里发布的 release APK
  中编译移除。

模型请求发往你配置的提供方。智能体也能访问你指定的端点。配置 WebDAV 后，
手动上传和已启用的自动备份会把文件发往相应服务器。外部冗余副本位于设备的
共享存储，其他有权限的应用可以读取。如果勾选「包含机密」，导出的 JSON 会以
可恢复形式包含 API 密钥和环境变量值，请像保管密码一样保管该文件。
即使包含机密的备份也排除 MCP OAuth 令牌与客户端密钥。

应用请求较宽泛的权限（存储、联系人、日历、麦克风、定位、无障碍），因为它们
支撑智能体工具。这些权限在使用时按需请求——智能体只能使用你授予的能力。

[Shizuku](https://shizuku.rikka.app/) 是可选的：需要你**单独安装 Shizuku 并在系统
层面授权本应用**，授权后智能体才能执行 `pm` / `am` / `cmd` / `settings` 这一类
等同于 `adb shell` 的命令。应用自身不请求 root，也不会在后台使用 Shizuku——
未安装或未授权时，相关工具直接不可用。

---

## 仓库结构

```
src/android/      Android 应用（Kotlin / Compose）
  app/src/main/jniLibs/arm64-v8a/   原生库（pty bridge、C++ 运行时等 vendored；
                                    jieba / crash handler 由 CI 从源码重建，
                                    libproot.so 同样是 CI 构建产物）
  app/src/main/assets/              Alpine minirootfs + 内置平台技能（skills/）
src/shared/       跨端共享的规则资源（bashism 规则）
deps/             proot 源码（子模块）+ build_proot.sh（NDK r28 构建）
scripts/          二进制同步与开发者工具
scripts/scan/     静态检查注册表、并行 runner 与自测夹具（test_scan.py）
tests/            trace golden 等独立测试资产
docs/             架构 / 生命周期 / 同步流程 / 稳定性规范 / 开发档案（dev-history/）
fix-reports/      各批次修复报告（每批一份，含证据、变异负控与残留登记）
```

---

## 致谢

RikkaMinis 建立在大量开源工作之上——完整清单见
[THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)。本 fork 派生自
**[OpenMinis/OpenMinis](https://github.com/OpenMinis/OpenMinis)**，并从头构建其
沙箱二进制：`deps/proot` 子模块（OpenMinis 的 PRoot fork，含其 native-offload
与 W^X 扩展）在每次 CI 运行中通过 `deps/build_proot.sh` 用 NDK r28 编译。
本仓库不提交任何预构建的沙箱二进制。

**沙箱** — [PRoot](https://github.com/termux/proot)（GPLv2），Android 沙箱的用户态
chroot，经由 [OpenMinis 的 fork](https://github.com/OpenMinis/proot)；
**[talloc](https://talloc.samba.org)**（LGPLv3+）是其底层；
**[Alpine Linux](https://alpinelinux.org)** — 沙箱启动所用的 minirootfs。

**文本与渲染** — [cppjieba](https://github.com/yanyiwu/cppjieba)（MIT）、
[KaTeX](https://katex.org)（MIT）。

**终端** — [Termux](https://github.com/termux/termux-app) 的 `terminal-view`
0.118.0（JitPack，`com.termux.termux-app:terminal-view`）提供应用内终端的
ANSI/CSI/OSC 解析与 TUI 渲染引擎。

**交互参考 — [RikkaHub](https://github.com/rikkahub/rikkahub)**（AGPL-3.0），Android
多 LLM 客户端，为 RikkaMinis 的聊天 UI 与交互逻辑提供设计灵感（借鉴灵感，
非代码复制）。

**Android 端侧 AI 智能体参考** — 以下项目为 RikkaMinis 的 agent 运行时、
自动化与系统集成能力提供了设计参考（借鉴思路，非代码复制）：

- **[Hermes Agent](https://github.com/NousResearch/hermes-agent)** — harness 纪律型
  agent 参考：repetition_guard（重复中止）、empty_response_guard（确定性空快出）、
  continuation ceiling、session 级 system prompt 冻结、verification_stop 验证
  门控、预算护栏可见化。落地清单见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §12
- **[Operit](https://github.com/AAswordman/Operit)**（LGPL-3.0）— 浏览器工具补缺
  （console 消息 / 网络请求瀑布 / 文件上传）、CI 脚本自测模式、语义记忆混合评分公式。
  落地清单见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §12
- **[OmniBot](https://github.com/omnimind-ai/OmniBot)** — 工具并发、回合折叠、
  自动压缩、记忆 rollup、子代理系统
- **[OpenClaw](https://github.com/riley0122/OpenClaw)** — 技能目录化、触发式 skill
  （经上游技能体系参考，落地为可扩展技能系统）
- **[肉包 Roubao](https://github.com/Turbo1123/roubao)** — 宏脚本、执行追踪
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

**Android** — [AndroidX & Jetpack Compose](https://developer.android.com/jetpack)、
[OkHttp](https://square.github.io/okhttp/)、[Coil](https://coil-kt.github.io/coil/)、
[kotlinx](https://github.com/Kotlin) 序列化与协程、
[Reorderable](https://github.com/Calvin-LL/Reorderable)、[ACRA](https://github.com/ACRA/acra)
（均为 Apache-2.0），以及 [Shizuku](https://github.com/RikkaApps/Shizuku-API)（MIT）。

**平台服务** — [GitHub Actions](https://github.com/features/actions)（APK 构建与发布 CI）。

---

## 许可证

RikkaMinis 以 **[GNU General Public License v3.0](LICENSE)** 许可。

应用链接了 GPL 许可的组件——[PRoot](https://github.com/OpenMinis/proot)
（GPLv2）——因此合并后的作品以 GPLv3 分发。捆绑的第三方许可证列在
[THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)。

---

## 上游

原始项目、iOS 应用、issue 与社区：

**→ [OpenMinis/OpenMinis](https://github.com/OpenMinis/OpenMinis)** ·
[openminis.app](https://openminis.app) ·
[Telegram](https://t.me/+2NzhOJuzRyI1YmM1)

对于一般应用 bug，请检查官方上游构建是否也会出现。上游 issue 属于
OpenMinis/OpenMinis；本 fork 的构建、APK、备份/恢复流程或 Android UI 改动
的问题请提交到本仓库。
