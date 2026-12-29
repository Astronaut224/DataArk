# ADR-0065：路线 3（原 P6）——独立的 Flink SQL 流式任务通道立项

- 状态：已采纳（2026-12-29；首期双表 INNER JOIN PoC 已完成，首期正式规格已定稿；R3-T01 校验工作台（#12）、R3-T02 可保存任务/不可变版本（#13）、R3-T03 最小运行闭环（#14）、R3-T04 运行可靠性与治理（#15）、R3-T05 表达式与 WHERE（#16）与 R3-T06 生产门禁与全量验收（#17）均已完成；父规格 #11 保持 open，生产开关默认 false，未执行生产发布）
- 日期：2026-12-29
- 相关：[ADR-0061 受限 ETL 表达式](ADR-0061-etl-constrained-expressions.md)、
  [ADR-0062 S1 每作业专属集群](ADR-0062-s1-per-job-jm.md)、
  [ADR-0063 作业级 checkpoint](ADR-0063-checkpoint-for-all-cdc-jobs.md)、
  [ADR-0064 受限 SQL 表输入](ADR-0064-restricted-sql-table-input.md)、
  [ETL-PLAN](../ETL-PLAN.md) §6.9、§7.1 P6 预研、
  [ETL-NEXT-PLAN](../ETL-NEXT-PLAN.md) 批次 E
- 影响面：新的 `mysql-cdc → Flink SQL → Doris` 流式任务通道（新任务类型、新运行器/提交路径、
  独立版本/状态模型）；不改动现有 CDC pipeline/YAML 通道与批次 S
- 首期正式规格：[ETL-FLINK-SQL-STREAMING-SPEC](../ETL-FLINK-SQL-STREAMING-SPEC.md)；发布 Issue：[#11](https://github.com/Astronaut224/DataArk/issues/11)

## 背景

批次 S（ADR-0064）正在开发：它把**单表**受限 SQL 文本编译成现有 AST，继续走现有 Flink CDC
pipeline、MySQL 补数与核对。S 明确不支持 JOIN、聚合、多表、窗口、子查询（见
[ETL-SQL-TABLE-INPUT-SPEC](../ETL-SQL-TABLE-INPUT-SPEC.md) 范围外说明）。

路线 3（原 P6）是真正的 Streaming ETL：`mysql-cdc` + Flink SQL 的 JOIN / GROUP BY / 窗口 →
Doris。它与 S 不是同一层能力，也不是"S 以后开一个 JOIN 开关"：
执行通道、任务模型、流批定义、核对口径都不同。

2026-12-29 用户确认将路线 3 作为独立任务立项，并以
[官方 Streaming ETL 教程](https://nightlies.apache.org/flink/flink-cdc-docs-stable/zh/docs/connectors/flink-sources/tutorials/build-streaming-etl-tutorial/)
作为参考；本 ADR 记录经两轮评审（用户全部同意）的边界与首个 PoC 计划。

## 证据口径：官方教程只作为参考，不构成 DataArk 的可行性结论

官方教程（Flink CDC 3.7 文档）的事实范围：

- 环境：Flink 1.20.5 + `flink-sql-connector-mysql-cdc-3.7.0-1.20.jar` +
  `flink-sql-connector-postgres-cdc-3.7.0-1.20.jar`，Docker Compose（Linux/macOS）；
- 路径：Flink SQL CLI 中 `CREATE TABLE`（`connector='mysql-cdc'` / `'postgres-cdc'`）→
  `INSERT INTO ... SELECT ... LEFT JOIN ...` → Elasticsearch sink；
- 没有涉及：Doris sink、平台生成 Flink DDL 与受控 SELECT、提交前 L4 编译校验、
  历史回填、核对口径、专属集群/版本锁定、故障恢复。

按 [AGENTS.md](../../AGENTS.md) 铁律：手册、教程只能提出假设，不能写成"已验证/可实现"。
因此本立项把"可实现"定义为：在锁定版本下，一条**真实作业**跑通并留下可复现证据。
2026-12-29 静态检查镜像内 `flink-cdc-pipeline-connector-doris.jar` 含
`org.apache.doris.flink.table.DorisDynamicTableFactory`（内嵌 flink-doris-connector 25.1.0）、
`flink-cdc-pipeline-connector-mysql.jar` 含
`org.apache.flink.cdc.connectors.mysql.table.MySqlTableSourceFactory`（CDC 3.7.0-1.20）；
这只证明类与 Factory 注册存在，**不证明** SQL 作业可提交或语义正确；真实 SQL 作业的结论以下文
PoC 实测为准（截至 PoC 之前，[ETL-PLAN](../ETL-PLAN.md) §5.2 将其列为未验证）。

## 决策（2026-12-29 两轮评审全部确认）

### 1. 立项交付物与阶段边界

- 本轮立项交付：本 ADR + 最小真实 PoC（真实 `MySQL → Flink SQL → Doris` 作业跑起来并留证据），
  **不产出生产功能**；沿用 [ETL-PLAN](../ETL-PLAN.md) §7.1 P6 预研出口口径。
- 生产化开发等 PoC 结论与单独排期；S 照常开发，立项不阻塞 S。

### 2. 首期 PoC 验收口径

- 两张 MySQL 合成表做 JOIN → 人工预建的 Doris 表；
- 验证：快照结果；增量 INSERT / UPDATE / DELETE；维表更新传播到宽表；
  一次 checkpoint 或 savepoint 恢复后继续追平；
- 教程的 Elasticsearch 结果不算 DataArk 证据；本 PoC 不纳入吞吐、长稳、并发/并行度矩阵。

### 3. 能力范围

- 本 ADR 覆盖整条路线 3 的边界（JOIN / 聚合 / 窗口 / 多表）；
- 首个 PoC 与首个可承诺切片只做**双表 INNER JOIN**；聚合 / 窗口在 JOIN 证据之后按切片再定；
- UDF / 维表关联不承诺；LEFT JOIN、子查询、CTE、UNION、DISTINCT、ORDER BY / LIMIT、聚合 / 窗口
  在首期 SELECT 方言中显式拒绝（后续切片需新证据）；
- **不做** MySQL 批式回填、**不承诺**复用现有四类核对口径；实时侧只依赖 Flink snapshot /
  checkpoint / savepoint；"批式 SQL 回填 + 核对口径"作为另一个独立设计/立项，不计入本次 PoC
  通过条件（[ETL-PLAN](../ETL-PLAN.md) §6.9 已写明流式 SQL ≠ 批式 SQL）。

### 4. 与批次 S 的关系

- 路线 3 使用**完全独立的 SQL 入口与解析/编译路径**（Flink SQL / Calcite 方言），
  不复用 S 的 parser 作为契约，不要求 S 的 SQL 模式升级支持 JOIN；
- S 的范围与验收不变：JOIN / 聚合 / 多表 / 窗口 / 子查询不在 S；
- 两条路线只共享数据源、审计、治理类平台能力，不共享 SQL 语义实现。

### 5. 执行通道的架构定位

- 路线 3 建模为**独立执行通道**：新任务类型 + 新运行器/提交路径 + 独立版本/状态模型；
- 不是在现有 TaskSpec / CDC YAML 通道上加 SQL 字段或开关，也不复用现有 CDC pipeline 执行语义；
- 需要独立 ADR 与授权（本 ADR），S 不改。

### 6. 平台生成 DDL 的物理边界

- 沿用 [ETL-PLAN](../ETL-PLAN.md) §6.9 的权限模型：平台按元数据生成 **Flink 逻辑表 DDL**
  （源表、目标表 `CREATE TABLE ... WITH`）+ `INSERT INTO` 外壳，用户只写受控 SELECT；
- 物理 Doris 表仍由人预先建立；**不自动建表 / 改列 / TRUNCATE**，源库与 Doris 物理 DDL 不自动执行。

### 7. 运行集群与版本

- 路线 3 只在**专属 Flink 集群**上运行，不复用共享集群（S1，见 ADR-0062/0063）；
- 沿用锁定的 Flink 1.20.x 与 Flink CDC 3.7；Doris connector 先尝试镜像已有的
  `flink-cdc-pipeline-connector-doris.jar`（`DorisDynamicTableFactory`），失败后再评估
  Apache Doris 官方 `flink-doris-connector`（记录来源、版本、许可，以实测为准）；
- 最终可用的 connector 版本与 jar 由 PoC 锁定并写回本 ADR。

### 8. PoC 的隔离与提交方式

- PoC 是孤立实验：SQL 文件 + 命令行/脚本提交 + MySQL/Doris 查数核对；**不改** DataArk 生产代码、
  生产元数据库 schema，也不做 UI；平台如何接入（新任务类型、版本、审计）只写进本 ADR；
- PoC 用 Flink SQL Client（`sql-client.sh -f`）提交到专属集群；生产运行器（SQL Client vs
  SQL Gateway REST）写为后续候选，留到生产化时定；
- 所有真实地址、账号、口令只通过运行环境变量提供，不写入仓库、文档或测试脚本。

### 9. 排期与文档

- 估算沿用 P6 预研的 4–6 人日，不阻塞、不占用 S 的开发资源；
- 本轮只落 ADR-0065 + [ETL-NEXT-PLAN](../ETL-NEXT-PLAN.md) 批次 E 条目 +
  [DEVELOPMENT-PROGRESS](../DEVELOPMENT-PROGRESS.md) 立项记录；S 那样的正式规格、用户故事与
  GitHub issue 等 PoC 后再发。

## PoC 计划（2026-12-29）

| 项 | 计划 |
|---|---|
| 环境 | 隔离专属栈：Flink 1.20.1 + CDC 3.7 + MySQL 8.0.46 + Doris 3.1.4-rc02（实际地址不进仓库） |
| 源数据 | 两张合成 MySQL 表（orders / products，主键 + binlog ROW/FULL）；全部为合成数据 |
| 目标表 | 人工预建的 Doris Unique Key 表（首期 `replication_num=1`、单 BE，测试库中只新建 PoC 表） |
| SQL | 平台生成形态的 Flink DDL（`mysql-cdc` 源表 + `doris` sink）+ 受控 `INSERT INTO ... SELECT ... FROM orders INNER JOIN products ON ...` |
| 提交 | 专属集群上 Flink SQL Client `-f` 提交；提交后通过 Flink REST/REST API 查作业状态 |
| 恢复 | checkpoint 一次（或 savepoint 恢复后）验证增量继续追平；不把未做的恢复写成已验证 |

## PoC 实测证据（2026-12-29）

**环境**：隔离测试机上的专属栈（非共享、不改动既有 `dataark-crossnet` 环境）：
Flink 1.20.1（1 JM + 1 TM，4 slots）+ MySQL 8.0.46（`binlog_format=ROW`、
`binlog_row_image=FULL`、`log_bin=ON`）+ Doris 3.1.4-rc02（1 FE / 1 BE），
目标表人工预建（Unique Key，`replication_num=1`）。实际地址与口令只经运行环境变量提供，未入库。
连接器使用镜像内已有 jar：`flink-cdc-pipeline-connector-mysql.jar`（CDC 3.7.0-1.20）、
`flink-cdc-pipeline-connector-doris.jar`（CDC 3.7.0-1.20，内嵌 flink-doris-connector-1.20 25.1.0）、
`mysql-connector-j-8.4.0.jar`，放入专属集群节点 `/opt/flink/lib` 后在 classpath 上被 Flink SQL 识别。

**提交**：在专属集群的 JobManager 容器内用 Flink SQL Client 执行
`sql-client.sh embedded -f poc.sql`（`execution.target=remote`），作业名
`dataark-sqlpoc-inner-join`，Job ID `83ac58667b99eb23dacf0061e1d5eb24`，提交后状态 RUNNING。
SQL 是平台生成形态的 Flink DDL：两个 `mysql-cdc` 源表 + `doris` sink +
受控 `INSERT INTO ... SELECT ... FROM orders INNER JOIN products ON ...`。

**结果（快照）**：源表 `orders` 3 行、`products` 3 行；Doris 目标表经快照得到 3 行，
逐列与合成数据一致（`1001/Alice/Laptop/Electronics/1200.00` 等）。

**结果（增量，逐项轮询 Doris 验证）**：

| 步骤 | 源表操作 | Doris 目标表观察 | 结论 |
|---|---|---|---|
| 1 | `INSERT orders (1004,'Dave',2,450.00)` | 新增 1004 / Desk / Furniture / 450.00 | 已验证 |
| 2 | `UPDATE orders SET amount=1300.00 WHERE order_id=1001` | 1001 金额变 1300.00 | 已验证 |
| 3 | `UPDATE products SET product_name='Laptop Pro' WHERE product_id=1` | 1001 商品名变 Laptop Pro（维表更新传播） | 已验证 |
| 4 | `UPDATE orders SET product_id=1 WHERE order_id=1003`（JOIN 键变更） | 1003 变 Laptop Pro / Electronics（旧行未残留） | 已验证 |
| 5 | `UPDATE products SET category='Office' WHERE product_id=2` | 1002、1004 类别变 Office（维表更新传播） | 已验证 |
| 6 | `DELETE FROM orders WHERE order_id=1002` | 目标表 1002 行消失，剩 3 行 | 已验证 |

**结果（checkpoint 恢复）**：确认 Checkpoint 15 完成后，`docker kill` TM 容器并重建 TM；
作业状态 RUNNING → RESTARTING → RUNNING，JM 日志记录
`Restoring job ... from Checkpoint 15 ... at file:/tmp/flink-checkpoints/.../chk-15`；
恢复后向 MySQL 插入 `orders (1005,'Eve',1,99.00)`，Doris 出现
1005 / Eve / Laptop Pro / Electronics / 99.00（JOIN 状态与此前维表更新都保留），
其余行保持 1001、1003、1004 的最新值。恢复后 checkpoints 继续完成（观察时 chk-24）。
重启窗口内出现过 checkpoint 中止（checkpoint 失败计数增加属故障窗口现象，数据核对未发现丢失/错值）。
验证结束时 Doris 目标表 4 行：1001、1003、1004、1005。

> 说明：以上结论仅覆盖合成小数据、双表 INNER JOIN、单并行度、单 TM 拓扑的一次 TM 故障恢复；
> 不代表 exactly-once 承诺，也不覆盖吞吐/长稳/聚合/窗口/LEFT JOIN。

## 验证状态（2026-12-29 PoC 回填）

| 验证项 | 结论 | 证据 |
|---|---|---|
| 双表 INNER JOIN 快照 → Doris | 已验证（2026-12-29，合成数据） | 见上"结果（快照）" |
| 增量 INSERT / UPDATE / DELETE | 已验证 | 见上增量表步骤 1/2/6 |
| 维表（products）更新传播到宽表 | 已验证 | 见上增量表步骤 3/5 |
| JOIN 键变更 | 已验证 | 见上增量表步骤 4 |
| checkpoint 恢复一次（TM kill + 重建） | 已验证 | Checkpoint 15 恢复 + 恢复后 INSERT 1005 追平 |
| LEFT JOIN / 聚合 / 窗口 | 未验证（且不在首期 PoC 范围） | — |
| 事务性/端到端 exactly-once、吞吐、长稳 | 未验证（不在本次 PoC 范围） | — |

## 平台实现进展（2026-12-29）

- R3-T01（#12）、R3-T02（#13）、R3-T03（#14）、R3-T04（#15）、R3-T05（#16）与 R3-T06（#17）已落地：独立任务/不可变版本、
  运行记录/专属集群提交/停止回收、CLI SQL Client 运行器、凭据边界、前端校验/任务/运行界面、TM 看护与
  checkpoint 自动恢复、受限投影表达式/WHERE/BIGINT 与快照展示。
- R3-T03 真机 E2E（[证据](../evidence/T03-flink-sql-e2e-2026-12-29.md)，101 PASS / 0 FAIL）补充验证：
  平台可在专属集群上完成双表 INNER JOIN 的快照与增量增删改、维表更新/删除、JOIN 键变化、checkpoint
  实际落盘、停止后集群 `DESTROYED` 与无残留进程。
- R3-T04 真机 E2E（[证据](../evidence/T04-flink-sql-tm-recovery-2026-12-29.md)，116 PASS / 0 FAIL）补充验证：
  `kill -9` 专属 TaskManager 后平台保持 `RUNNING`、保留 Flink `RESTARTING`、自动拉起新 TM 并从 checkpoint
  恢复追平；重复启动 409、停止幂等与审计脱敏。
- R3-T05 真机 E2E（[证据](../evidence/T05-flink-sql-expressions-2026-12-29.md)，114 PASS / 0 FAIL）补充验证：
  CAST/CASE/算术结果、BIGINT 写入、WHERE 对 INSERT 的过滤与 UPDATE 后目标行删除、维表更新/删除、JOIN key
  变化，以及 TM 丢失后的 checkpoint 恢复与继续追平。
- R3-T06 真机 E2E（[证据](../evidence/T06-flink-sql-acceptance-2026-12-29.md)，127 PASS / 0 FAIL）补充验证：
  复合主键 `(tenant_id,id)` / 复合 JOIN ON / 复合 Doris `UNIQUE KEY(tenant_id,order_id)`、跨租户同 `order_id`
  并存、复合键维表更新/删除、JOIN 键变化、TM 丢失后 checkpoint 恢复与追平、目标表独占 409、无自动 DDL、
  结构漂移（`FAILED + F180` / 启动 409 且不新增运行）、重复启动 409、凭据/审计/临时文件边界与停止回收。
  同一最终 jar 上 T03/T04/T05/T06 四次隔离真机运行均 `EXIT=0`；批次 S 真机回归 97 PASS / 0 FAIL。
  真实浏览器 1280×900 浅色/深色自检通过。仍在后续范围/未验证：函数白名单开放（当前为空）、并行度>1、
  长稳/吞吐、exactly-once、JobManager 丢失恢复、保存点恢复（首期不做）、生产发布/真实生产 compose 部署。

## 不在本期范围（明确不承诺）

- 生产功能与 DataArk 平台集成（新任务类型实现、API/UI、版本与状态管理、权限/审计落代码）；
- MySQL 批式回填、复用现有核对口径、窗口/聚合/LEFT JOIN/UDF/维表关联；
- 吞吐、长稳、并行度矩阵、故障注入矩阵、跨文件系统 savepoint、`exactly-once` 承诺；
- S 的任何范围扩大。

## 后果与风险

- PoC 跑不通或语义不符：结论如实写为"未验证/不可行（在记录环境中）"，不出现在线承诺；
  可换 Doris 官方 connector 或调整实现后再验证，不凭教程下结论；
- 共享集群上的 S1 元空间问题要求专属集群，PoC 不扩大共享集群的提交次数；
- 立项期间 S 仍在开发：本立项只写本 ADR 与两处索引文档，不修改 S 的代码、规格与 ADR-0064。

## 参考

- [官方 Streaming ETL 教程](https://nightlies.apache.org/flink/flink-cdc-docs-stable/zh/docs/connectors/flink-sources/tutorials/build-streaming-etl-tutorial/)（Flink CDC 3.7 文档；参考/假设来源）
- [ETL-PLAN](../ETL-PLAN.md) §6.9（SQL 任务权限模型）、§7.1（P6 预研出口）、§5.2（未验证清单）
- [ETL-NEXT-PLAN](../ETL-NEXT-PLAN.md) 批次 E / 批次 S
- [ETL-FLINK-SQL-STREAMING-SPEC](../ETL-FLINK-SQL-STREAMING-SPEC.md)（首期双表 INNER JOIN → Doris 正式规格）
- Issue [#11](https://github.com/Astronaut224/DataArk/issues/11)（路线 3 首期正式规格，`ready-for-agent`）
- [ETL-SQL-TABLE-INPUT-SPEC](../ETL-SQL-TABLE-INPUT-SPEC.md)（S 范围外说明）
- [ETL-FUNCTION-WHITELIST](../ETL-FUNCTION-WHITELIST.md)（S 的函数白名单与边界）
