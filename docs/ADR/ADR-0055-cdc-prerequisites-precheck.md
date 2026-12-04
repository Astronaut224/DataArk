# ADR-0055 CDC 前置条件预检与「快照不加锁」

- 状态：已接受
- 日期：2026-12-03
- 关联：`docs/ADR/ADR-0007-cdc-engine-boundary.md`（源库账号权限第 5 条）、`docs/RUNBOOK.md`（权限矩阵）、
  `docs/API.md`（连接测试分级）、现场权限受限（DBA 只卡 RELOAD）

## 背景

现场反复卡在同一类问题：连接测试显示「可用」，但提交 CDC 后作业起不来，根因在源库账号权限或 binlog 配置，
而平台把这两件事都留给 Flink 日志去暴露：

1. 缺 `REPLICATION CLIENT` → 读不到 binlog 位点，作业启动即失败并无限重启（2026-12-03 事故，见 ADR-0051 相关记录）；
2. 缺 `REPLICATION SLAVE` → 读不到 binlog 内容；
3. `log_bin=OFF` / `binlog_format≠ROW` / `binlog_row_image≠FULL` → CDC 收不到可解析的变更；
4. DBA 只拒绝 `RELOAD` 一条 → `FLUSH TABLES WITH READ LOCK` 失败，初始快照起不来。

平台原有设计把「CDC 能力」硬编码为 `NOT_TESTED`（`DataSourceCapabilities`），理由是“平台没有 binlog 权限探测”，
`V022` 迁移注释也预留了“将来加 binlog 权限探测”。本 ADR 就是补上这块，并顺带解决第 4 条。

## 决策

### 1. 预检放在「测试连接」里，但结果不是「成功/失败」二选一

MySQL 测试连接变为四步：`TCP → JDBC → CDC 权限预检 → binlog 配置预检`。

新增 `ProbeStatus.WARN`：**连得上、但按当前配置用不起来**。它与 `FAIL` 的语义严格区分：

| 状态 | 含义 | 是否短路后续步骤 | 是否影响 `success` / `status` |
|---|---|---|---|
| `FAIL` | 连接不可用（TCP/JDBC/HTTP） | 是，后续标 `SKIPPED` | 是（`DOWN`） |
| `WARN` | 连接可用、CDC 前置条件不满足 | 否 | **否** |

理由：现场最常问的是“到底连没连上”，把缺权限的库打成 `DOWN` 会让这个答案失真；
“能不能 CDC”由 `capabilities.cdc` 单独回答（任一步 `WARN` 即 `FAILED`）。

### 2. 权限判定：`SHOW GRANTS` 只是证据之一，实测才是口径

`SHOW GRANTS` 有两个硬限制：

- **不展开角色授权**（角色只显示为 `GRANT 'role'@'%' TO ...`），只解析文本会把角色授权误判成缺权限；
- 云上代理/中间层可能与文本不一致。

因此：解析文本用于**展示与生成 GRANT 语句**，另外实测 `SHOW MASTER STATUS`（8.4 为 `SHOW BINARY LOG STATUS`，
8.0 自动回落）与 `SHOW BINLOG EVENTS LIMIT 1` 用于**定性**；冲突时以实测为准，并在证据里写明冲突原因。

**绝不实测 `FLUSH TABLES WITH READ LOCK`**：测连接不能真的锁住生产源库、阻塞业务写入。
`RELOAD` 只依据授权文本判断，并接受动态权限 `FLUSH_TABLES` 等价（MySQL 8.0 报错原文即
`need (at least one of) the RELOAD or FLUSH_TABLES privilege(s)`）。

实测事实（MySQL 8.0.46，仅本机一次性测试账号，已删除）：

| 操作 | 权限要求 |
|---|---|
| `SHOW GRANTS`（自身） | 无额外权限 |
| `SHOW MASTER STATUS` / `SHOW BINARY LOGS` | `SUPER` 或 `REPLICATION CLIENT` |
| `SHOW BINLOG EVENTS` | `REPLICATION SLAVE` |
| `FLUSH TABLES WITH READ LOCK` | `RELOAD` 或 `FLUSH_TABLES` |
| `SHOW VARIABLES` | 无额外权限 |
| `SHOW BINARY LOG STATUS`（8.4 语法） | 8.0 直接 1064 → 必须回落 |

GRANT 语句使用 `REPLICATION SLAVE`（8.0.46 实测：`GRANT REPLICATION REPLICA` 报 1064，
`SHOW GRANTS` 也只回显 `REPLICATION SLAVE`），账号取自 `CURRENT_USER()`。

### 3. binlog 预检分「阻断」与「建议」两级

阻断项：`log_bin=ON`、`binlog_format=ROW`、`binlog_row_image=FULL`、`binlog_row_value_options` 不含
`PARTIAL_JSON`、`binlog_do_db`/`binlog_ignore_db` 不过滤目标库。
建议项：`binlog_expire_logs_seconds` 过短（默认阈值 1 天）——大表快照可能跑很久，位点被清理会丢数据。

每项都标注**是否需要重启**：`log_bin` 是只读系统变量，必须改配置重启；`binlog_format`/`binlog_row_image`/
`binlog_row_value_options`/保留期都可 `SET GLOBAL` 动态生效。页面与接口都直接给出动作，而不是一句“配置不对”。

读不到变量时判 `UNKNOWN` 并写“无法判定”，**不默认通过**。若某个版本真的移除了 `binlog_format`
（8.4.5 实测**未**移除），判阻断并给出升级连接器 / 本地补丁的出路（见 ADR-0056）。

### 4. 「快照不加锁」做在数据源上，且如实标注代价

新增 `sync_datasource.snapshot_locking_mode`（`NULL` / `NONE`），开启后生成
`debezium.snapshot.locking.mode: none`：

- 依据：锁定的 `flink-cdc-pipeline-connector-mysql-3.7.0` 支持 `debezium.` 前缀透传
  （`MySqlDataSourceFactory` 取 `DebeziumOptions`），Debezium `SnapshotLockingMode` 含 `NONE`；
- 效果：快照阶段不取全局读锁 → 不再需要 `RELOAD`/`FLUSH_TABLES`；
- 放在数据源而不是任务：权限是按账号/实例授予的，同一数据源下所有任务行为应一致，
  权限预检也必须据此判断 `RELOAD` 是否必需；
- 只暴露 `NONE`，不放 `minimal`/`extended`：那两种都要 `FLUSH TABLES WITH READ LOCK`，
  正是要绕开的东西，放开只会误导。

**代价（必须写进界面与文档）**：不加锁的初始快照不再是严格的时间点一致快照。
flink-cdc 3.7 默认走增量快照（本身 lock-free），常规场景影响有限，因此平台不提供关闭增量快照的入口；
但这不是“零成本开关”，不得宣传成没有影响。

## 后果

- **正面**：权限/配置问题在保存数据源时就能看到，并附可执行的 GRANT 语句；
  只有 `RELOAD` 被卡的现场可以直接打开开关，无需改 Flink 配置或让 DBA 额外授权。
- **边界**：`SHOW GRANTS` 与实测都会给源库增加 3 条只读查询（毫秒级）；
  代理账号可能仍无法读取授权文本，此时页面如实显示“无法判定”。
- **不做**：不在测试连接里执行任何会加锁/改配置的语句；不自动提交 GRANT；不自动修改源库配置。
- **未验证**：`snapshot.locking.mode=none` 尚未在真实 Flink + 源库上跑通一次完整“提交 → 快照 → RUNNING”，
  只做了连接器能力与 YAML 生成验证，需按 RUNBOOK 现场复跑后升级为“已验证”。
