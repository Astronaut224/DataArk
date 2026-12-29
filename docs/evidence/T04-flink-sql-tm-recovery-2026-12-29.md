# R3-T04 Flink SQL TM 丢失恢复与运行治理真机验收证据

- 日期：2026-12-29（Asia/Shanghai）
- 结论：**通过**。在隔离平台实例与运行专属 Flink 集群上，`kill -9` 当前 TaskManager 进程后，
  平台状态保持 `RUNNING`、Flink 原始状态保留 `RESTARTING`，平台自动拉起新 TM 并更新台账 PID，
  作业从 checkpoint 恢复为 `RUNNING`，恢复后继续追平新增数据；最终一次完整执行 `EXIT=0`，
  **116 项 PASS、0 项 FAIL**。
- 完整原始输出：[t04-flink-sql-tm-recovery-2026-12-29.txt](t04-flink-sql-tm-recovery-2026-12-29.txt)
  （135 行；SHA-256 `1B6D933F8A3254624ABED34222ECCAA4CD3CCBDCA5C81F326C29C892C964A738`；
  已检查不含口令/密钥）。
- 脚本：[tests/e2e-flink-sql/run.sh](../../tests/e2e-flink-sql/run.sh)、
  [tests/e2e-flink-sql/verify.py](../../tests/e2e-flink-sql/verify.py)；用法见
  [tests/e2e-flink-sql/README.md](../../tests/e2e-flink-sql/README.md)。
- 工单：[#15 R3-T04 运行可靠性与治理](https://github.com/Astronaut224/DataArk/issues/15)（父规格
  [#11](https://github.com/Astronaut224/DataArk/issues/11) 保持 open）。

## 环境

| 项 | 实际值 |
|---|---|
| 代码基线 | `main`，HEAD `9c8bcad` + 本轮 R3-T04 未提交改动（随后提交） |
| 平台 jar | `backend/dataark-server/target/dataark-server.jar`，42,095,537 字节，2026-12-29 15:53:41 构建，SHA-256 `A5FD0CF5707D83AB28FDBC371EA2748BCDB271CD7235F299E3B5BD0EFD96ADA5` |
| loop 来源容器 | `dataark-loop-dataark-server-1`，镜像 `dataark/loop-server:0.3.0-diag` |
| MySQL | `8.0.46`（查询 `SELECT VERSION()`） |
| Doris | FE `apache/doris:fe-3.1.4`，`SELECT @@version_comment`：`doris-3.1.4-rc02-7f5ba43de6` |
| Flink | 平台镜像内置 Flink `1.20.1`（Commit ID `cb1e7b5`）；本机未启动共享 Flink 作业 |
| Flink CDC / 驱动 | `flink-cdc-dist-3.7.0-1.20.jar`、`flink-cdc-pipeline-connector-doris.jar`、`flink-cdc-pipeline-connector-mysql.jar`、`mysql-connector-j-8.4.0.jar` |
| 隔离平台 | 容器 `dataark-flinksql-e2e-platform`（独立卷 `dataark-flinksql-e2e-data`、随机管理员与主密钥、`DATAARK_FLINK_SQL_ENABLED=true`、`DATAARK_ENGINE_DEDICATED_ENABLED=true`、`MAX_CLUSTERS=1`、`MEMORY_BUDGET_MB=4096`、ETL 关闭、专属集群看护间隔 3s / 首次延迟 3s） |
| E2E 数据库 | `t03_flink_sql`（`t03_orders`、`t03_customers` → `t03_order_wide`）；运行后已清理 |

## 本轮真机断言

1. **T03 运行闭环回归**：真实 L4、创建任务/不可变版本、启动提交、RUNNING/jobId、专属集群 RUNNING、
   临时 SQL 清理、checkpoint 实际落盘、快照与增量 INSERT/UPDATE/DELETE、维表更新/删除、JOIN 键变化，
   共 101 项保持通过。
2. **重复启动与拒绝审计**：运行中再次启动返回 `409`，错误码 `FLINK_SQL_TASK_ACTIVE_RUN`；
   运行列表仍只有 1 条记录；`FLINK_SQL_RUN_REJECT` 审计存在且不含口令/SQL 原文。
3. **TM 进程丢失与平台状态**：从 `/engine/clusters` 取得当前 `tmPid`，在隔离平台容器内
   `kill -9 <tmPid>`；运行记录仍为平台 `RUNNING`，`flinkState` 为 Flink 原始 `RESTARTING`，
   消息包含“集群侧重启中”，没有被误报为终态失败。对应原始日志中的
   `PASS TM 丢失后平台仍为 RUNNING 并保留 Flink RESTARTING`。
4. **自动重启与恢复**：专属集群巡检用同一实例的 `conf`/`lib`/checkpoint 目录重启 TM，
   `/engine/clusters` 中的 `tmPid` 已更新且与旧 PID 不同；作业从 checkpoint 自动恢复为
   平台 `RUNNING` / Flink `RUNNING`，消息标记“作业已恢复运行”。
5. **恢复后继续追平**：恢复后向 MySQL 插入 `order_id=105`，Doris 目标行 5 列与 MySQL 一致
   （`customer_id=1`、`amount=60.00`、`customer_name=alice-updated`、`status=NEW`）。
6. **停止/终端幂等**：停止后运行收敛为 CANCELED/STOPPED，终态再次停止返回 200 且状态不变；
   专属集群 `DESTROYED`，平台容器内无残留 Flink JM/TM/SQL Client 进程，集群 `lib` 清理完成。
7. **未泄露凭据**：启动、拒绝审计、停止审计及运行/版本响应均不含真实源/目标口令；运行记录不含 SQL 原文。

## 边界与未验证

- 本证据证明**专属 Flink 集群的 TaskManager 进程丢失**后的自动重启、checkpoint 自动恢复与追平；
  未验证 JobManager 丢失恢复、并行度 > 1、复合/多列键、长稳/吞吐、exactly-once 承诺与保存点恢复。
- 本证据不替代 R3-T05 的表达式/WHERE 与跨边界删除验收，也不替代 R3-T06 的全量生产门禁与既有全量链路回归。
- 隔离范围：隔离平台容器、独立卷/管理员/主密钥与每运行专属 Flink 集群；MySQL/Doris 使用 loop 测试实例中的
  独立测试库 `t03_flink_sql`，不改 `ark_demo`。E2E 结束后脚本清理隔离平台容器、卷、测试库与账号授权；
  为 E2E 启动的 loop 容器在验证后停止。
