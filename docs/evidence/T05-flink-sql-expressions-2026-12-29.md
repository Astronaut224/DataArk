# R3-T05 Flink SQL 表达式、WHERE 与 BIGINT 真机验收证据

- 日期：2026-12-29（Asia/Shanghai）
- 结论：**通过**。在隔离平台实例与运行专属 Flink 集群上，验证受限投影表达式（CAST / CASE / 算术）、
  可选 WHERE（含 INSERT 过滤、UPDATE 变 FALSE 后目标行删除）、BIGINT 键列/普通列/表达式结果写入，
  以及 TM 丢失后的 checkpoint 自动恢复与继续追平；最终一次完整执行 `EXIT=0`，
  **114 项 PASS、0 项 FAIL**。
- 完整原始输出：[t05-flink-sql-expressions-2026-12-29.txt](t05-flink-sql-expressions-2026-12-29.txt)
  （133 行；SHA-256 `5BABB15D97775788067825682CEDDB8A890B2DB7E143C28143ED09B8F6D913BF`；
  已检查不含口令/密钥）。
- 脚本：[tests/e2e-flink-sql/run.sh](../../tests/e2e-flink-sql/run.sh)（`E2E_SCENARIO=t05`）、
  [tests/e2e-flink-sql/verify-t05.py](../../tests/e2e-flink-sql/verify-t05.py)；用法见
  [tests/e2e-flink-sql/README.md](../../tests/e2e-flink-sql/README.md)。
- 工单：[#16 R3-T05 表达式与 WHERE](https://github.com/Astronaut224/DataArk/issues/16)（父规格
  [#11](https://github.com/Astronaut224/DataArk/issues/11) 保持 open）。

## 环境

| 项 | 实际值 |
|---|---|
| 代码基线 | `main`，HEAD `d711578` + 本轮 R3-T05 未提交改动（随后提交） |
| 平台 jar | `backend/dataark-server/target/dataark-server.jar`，42,125,540 字节，2026-12-29 16:12:42 构建，SHA-256 `5F8E66248CB185AA3A27F0F713A16EAD28091F1150E249F93AAB4F148AC155DC` |
| loop 来源容器 | `dataark-loop-dataark-server-1`，镜像 `dataark/loop-server:0.3.0-diag` |
| MySQL | `8.0.46`（查询 `SELECT VERSION()`） |
| Doris | FE `apache/doris:fe-3.1.4`，`SELECT @@version_comment`：`doris-3.1.4-rc02-7f5ba43de6` |
| Flink | `/opt/flink-1.20.1/lib/flink-dist-1.20.1.jar`（Flink `1.20.1`）；本机未启动共享 Flink 作业 |
| Flink CDC / 驱动 | `flink-cdc-dist-3.7.0-1.20.jar`、`flink-cdc-pipeline-connector-doris.jar`、`flink-cdc-pipeline-connector-mysql.jar`、`mysql-connector-j-8.4.0.jar` |
| 隔离平台 | 容器 `dataark-flinksql-e2e-platform`（独立卷 `dataark-flinksql-e2e-data`、随机管理员与主密钥、`DATAARK_FLINK_SQL_ENABLED=true`、`DATAARK_ENGINE_DEDICATED_ENABLED=true`、`MAX_CLUSTERS=1`、`MEMORY_BUDGET_MB=4096`、ETL 关闭、专属集群看护间隔 3s / 首次延迟 3s） |
| E2E 数据库 | `t05_flink_sql`（`t05_orders` + `t05_customers` → `t05_order_wide`）；运行后已清理 |

## 被测 SQL 与目标表

源表 `t05_orders` 含 BIGINT 主键 `id`、BIGINT `big_amount`、DECIMAL(12,2) `amount`、VARCHAR `status` 与可空
`note`；`t05_customers` 含 `id`、`name`、`tier`。目标 `t05_order_wide` 人工预建为
`UNIQUE KEY(order_id)`，列类型为 `BIGINT / INT / DECIMAL(14,2) / BIGINT / VARCHAR(64) / VARCHAR(16)`。

```sql
SELECT o.id AS order_id,
       o.customer_id AS customer_id,
       CAST(o.amount * 2 AS DECIMAL(14,2)) AS total_amount,
       o.big_amount AS big_amount,
       CAST(CASE WHEN c.tier = 'gold' THEN c.name ELSE 'standard' END AS VARCHAR(64)) AS customer_name,
       CAST(CASE WHEN o.status = 'PAID' THEN 'PAID' ELSE 'OTHER' END AS VARCHAR(16)) AS status_label
FROM t05_orders o
INNER JOIN t05_customers c ON o.customer_id = c.id
WHERE o.status <> 'VOID' AND (o.note IS NULL OR o.status = 'PAID')
```

## 本轮真机断言

1. **能力清单与版本快照**：`GET /flink-sql/capabilities` 返回 `phase=R3-T05`、类型含 `BIGINT`、
   函数白名单为空、`expressionsSupported=true`、`whereSupported=true`；任务版本快照保存 6 列投影
   （直通列 `sourceAlias/sourceColumn` 保留、表达式列 `expression` 为 CAST/CASE AST）与 `where`
   二元表达式；脱敏预览含 `CASE WHEN`、`WHERE`、`AS DECIMAL(14,2)`；版本/响应不含真实口令。
2. **校验与真实提交**：保存前复验 `PASSED`，真实 L4 `available=true && compiled=true`；启动后在专属
   Flink 集群进入 `RUNNING` 且有 `jobId`；运行中重复启动返回 `409 FLINK_SQL_TASK_ACTIVE_RUN`；
   含口令临时 SQL 目录在提交后删除，checkpoint `_metadata` 实际落盘。
3. **表达式结果与 BIGINT**：快照 3 行逐键逐列符合 SQL：
   `100/1/20.00/1000/alice/OTHER`、`101/1/40.00/2000/alice/PAID`、`102/2/60.00/3000/standard/OTHER`。
4. **增量 INSERT / UPDATE 的表达式重算**：插入 `103`（customer 2, amount 40, big_amount 4000）得到
   `total_amount=80.00`、`big_amount=4000`、`customer_name=standard`；更新 `100` 的 amount/status 后
   `total_amount=23.00`、BIGINT 不变，CASE 结果变为 `PAID`。
5. **维表更新 / JOIN key 变化**：更新 `customers.name` 传播到该客户全部订单（100/101）；
   把订单 `102` 的 `customer_id` 从 2 改为 3 后，`customer_name` 由 `standard` 重算为 `carol`（gold 分支），
   其余列保持正确。
6. **WHERE 跨边界过滤与删除**：
   - 删除 `customers.id=2` 后，订单 `103` 因 INNER JOIN 不再匹配而从目标删除；
   - 插入 `104`（note NULL）正常写入，随后 UPDATE `status='VOID'` 使其 WHERE 为 FALSE，目标行被删除；
   - 插入 `105`（note 非空、status NEW）被 WHERE 过滤；插入 `106`（note NULL）正常写入后目标 ID 集合为
     `100,101,102,106`，确认 `105` 不存在。
   - `106` 行逐列：`customer_id=3`、`total_amount=140.00`、`big_amount=7000`、`customer_name=carol`、
     `status_label=OTHER`。
7. **TM 丢失与 checkpoint 恢复**：从 `/engine/clusters` 取得当前 `tmPid` 并在隔离平台容器内
   `kill -9`；运行记录平台保持 `RUNNING`、`flinkState=RESTARTING` 且消息含“集群侧重启中”；
   巡检自动拉起新 TM 且 PID 更新；作业恢复为 `RUNNING` 且消息标记“作业已恢复运行”；恢复后插入
   `107`（customer 3, amount 80, big 8000）被追平，逐列为 `3/160.00/8000/carol/OTHER`。
8. **停止与回收**：停止后运行收敛为 CANCELED/STOPPED，终态再次停止返回 200 且状态不变；
   专属集群 `DESTROYED`，平台容器内无残留 Flink JM/TM/SQL Client 进程，集群 `lib` 目录已清理；
   启动/停止审计存在且不含口令/SQL 原文。
9. **既有场景回归**：同一最终 jar 上再次执行默认 `t03` 场景（`verify.py`）`EXIT=0`；断言集未变，
   保持 T04 的 **116 PASS / 0 FAIL** 回归口径，确认 T05 改动未破坏直通列 JOIN 与 TM 恢复闭环
   （该回归未另存原始输出文件）。

## 边界与未验证

- 本证据证明 R3-T05 首期受限表达式（算术、比较、逻辑、`IS [NOT] NULL`、搜索式 `CASE`、`CAST`）在
  **单并行度、单 TM、合成数据**下可经真实 MySQL→Flink SQL→Doris 执行，且 WHERE 跨边界过滤/删除与
  BIGINT 写入符合预期；函数白名单仍为空，未开放任何函数。
- 未验证：函数调用、复合/多列键、并行度 > 1、长稳/吞吐、exactly-once 承诺、JobManager 丢失恢复与保存点恢复
  （首期不做）；R3-T06 的生产门禁与既有全量链路回归。不得把本证据写成这些场景已通过。
- 隔离范围：隔离平台容器、独立卷/管理员/主密钥与每运行专属 Flink 集群；MySQL/Doris 使用 loop 测试实例中的
  独立测试库 `t05_flink_sql`，不改 `ark_demo`。E2E 结束后脚本清理隔离平台容器、卷、测试库与账号授权；
  为 E2E 启动的 loop 容器在验证后停止。
