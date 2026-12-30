备份恢复七项已完成

本次范围为一/P1-1～3、二/W1、W2、W3、S1。改动位于约定的备份、技能仓库、备份设置界面和 ScheduledTasksStore.kt，资源单独放在七语言 strings_backup_reliability.xml。

| 项目 | 实现及验证 |
|---|---|
| P1-1 | ConfigBackup.validatePayload 与正式导入共用 BackupPayload.parse，界面在创建快照之前校验。无效 JSON、尾随数据、错误格式和未来版本均不触发快照轮转。文件回归逐项核对旧回滚点名称、内容及列表。 |
| P1-2 | 技能附属文件写入失败汇总路径后抛出，Stage 5 通过既有 catch 加入 ImportResult.skipped，失败技能不计入 skillsImported，也不执行旧文件清理。文件与目录冲突用真实临时目录验证。 |
| P1-3 | 会话列表查询经 readRequiredBackupSource。空结果正常导出，查询异常中止导出，取消继续传播。回归分别覆盖三种结果。 |
| W1 | WebDavSync.restoreAuto 在返回下载文本前执行同一预检，正式文件替换和本地轮转发生在预检之后。MockWebServer 覆盖空对象、截断 JSON、未来版本及合法包，并逐项核对同名本地文件和其余副本内容。 |
| W2 | 本地恢复列表展示全部实际留存副本。拉取成功后展开本地列表，以对应的 local 文件设置恢复确认目标。源码接线回归核对目标与列表，既有轮转测试覆盖旧时间戳和时钟回拨保护。 |
| W3 | PUT 与清理结果分开，列举或单项删除失败设置 remoteCleanupFailed。界面显示已上传但旧副本清理未完成。MockWebServer 覆盖 PUT 失败、PUT 成功后列举失败、单项删除失败及全部成功。 |
| S1 | exportDocument 在 unreadable 时中止，所有备份入口均获得明确失败。不存在、空白和有效空表可导出，读取异常、损坏 JSON 和 v2 均被拒绝，原始源文件保留。 |

局部验证结果为新增 15 个 JUnit 测试和相邻 164 个既有测试全部通过。使用工程的 app_release 模块名，通过 Kotlin 编译器直接编译相关核心源文件及测试。最初的直接编译模块名不匹配已在测试装配中修正并复跑。

以下扫描和检查通过。

- backup_streaming_export_check.py 的 11 项检查
- backup_remap_rollup_check.py
- skill_restore_session_cleanup_check.py
- scheduled_store_release_guard.py
- 七语言资源的 XML 语法与键名一致性
- git diff --check

验证日志位于 /tmp/backup-reliability-jvm。新增回归文件为 BackupReliabilityTest.kt、BackupReliabilityWiringTest.kt、WebDavBackupReliabilityTest.kt 和 ScheduledTasksBackupExportTest.kt。

实现选择为聊天会话列表和定时任务源不可读时中止导出，避免生成缺失这些内容的备份。技能导入保持按项尽力恢复，附属文件失败前 SKILL.md 可能已更新，报告会列出失败文件。

按约定未运行 Gradle，未提交、推送或切换分支。Compose 运行交互和真实 WebDAV 回读未实测，交由统一验收。
