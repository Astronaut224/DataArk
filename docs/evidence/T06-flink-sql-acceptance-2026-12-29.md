# R3-T06 Flink SQL 复合键与发布前治理真机验收证据

- 日期：2026-12-29（Asia/Shanghai）
- 结论：**通过**。在隔离平台实例与运行专属 Flink 集群上，使用复合主键
  `(tenant_id, id)` 的两张 MySQL 源表、复合 JOIN ON 与复合 Doris `UNIQUE KEY(tenant_id, order_id)` 目标表，
  验证快照/增量、表达式与 WHERE、复合键维表更新/删除、JOIN 键变化、TM 丢失后 checkpoint 恢复与继续追平；
  并验证目标表独占、无自动 DDL、结构漂移防护、重复启动 409、凭据/审计/SQL 临时文件边界及停止回收。
  最终一次完整执行 `EXIT=0`，**127 项 PASS、0 项 FAIL**。
- 完整原始输出：[t06-flink-sql-acceptance-2026-12-29.txt](t06-flink-sql-acceptance-2026-12-29.txt)
  （146 行；SHA-256 `CC08C289377A6B88826EBE57DC88EAA6C66501696EBC5585E21EDF5DB6214FC8`；
  已检查不含口令/密钥）。
- 脚本：[tests/e2e-flink-sql/run.sh](../../tests/e2e-flink-sql/run.sh)（`E2E_SCENARIO=t06`）、
  [tests/e2e-flink-sql/verify-t06.py](../../tests/e2e-flink-sql/verify-t06.py)；用法见
  [tests/e2e-flink-sql/README.md](../../tests/e2e-flink-sql/README.md)。
- 工单：[#17 R3-T06 生产门禁与全量验收](https://github.com/Astronaut224/DataArk/issues/17)（父规格
  [#11](https://github.com/Astronaut224/DataArk/issues/11) 保持 open）。

## 环境

| 项 | 实际值 |
|---|---|
| 代码基线 | `main`，HEAD `736fd0d` + 本轮 R3-T06 未提交改动（随后提交） |
| 平台 jar | `backend/dataark-server/target/dataark-server.jar`，42,125,540 字节，2026-12-29 16:12:42 构建，SHA-256 `5F8E66248CB185AA3A27F0F713A16EAD28091F1150E249F93AAB4F148AC155DC`（与 T03/T04/T05 同一最终 jar） |
| loop 来源容器 | `dataark-loop-dataark-server-1`，镜像 `dataark/loop-server:0.3.0-diag` |
| MySQL | `8.0.46`（查询 `SELECT VERSION()`） |
| Doris | FE `apache/doris:fe-3.1.4`，`SELECT @@version_comment`：`doris-3.1.4-rc02-7f5ba43de6` |
| Flink | `/opt/flink-1.20.1/lib/flink-dist-1.20.1.jar`（Flink `1.20.1`）；本机未启动共享 Flink 作业 |
| Flink CDC / 驱动 | `flink-cdc-dist-3.7.0-1.20.jar`、`flink-cdc-pipeline-connector-doris.jar`、`flink-cdc-pipeline-connector-mysql.jar`、`mysql-connector-j-8.4.0.jar` |
| 隔离平台 | 容器 `dataark-flinksql-e2e-platform`（独立卷、随机管理员与主密钥、`DATAARK_FLINK_SQL_ENABLED=true`、`DATAARK_ENGINE_DEDICATED_ENABLED=true`、`MAX_CLUSTERS=1`、`MEMORY_BUDGET_MB=4096`、ETL 关闭、专属集群看护间隔 3s / 首次延迟 3s） |
| E2E 数据库 | `t06_flink_sql`（`t06_orders` + `t06_customers` → `t06_order_wide`）；运行后已清理 |

## 被测 SQL 与复合键

源表 `t06_orders` 与 `t06_customers` 均以 `(tenant_id, id)` 为复合主键，`t06_orders` 另有复合外键
`(tenant_id, customer_id)`；目标 `t06_order_wide` 人工预建为 `UNIQUE KEY(tenant_id, order_id)`，6 列按
`tenant_id INT / order_id BIGINT / total_amount DECIMAL(14,2) / big_amount BIGINT /
customer_name VARCHAR(64) / status_label VARCHAR(16)`。

```sql
SELECT o.tenant_id AS tenant_id,
       o.id AS order_id,
       CAST(o.amount * 2 AS DECIMAL(14,2)) AS total_amount,
       o.big_amount AS big_amount,
       CAST(CASE WHEN c.tier = 'gold' THEN c.name ELSE 'standard' END AS VARCHAR(64)) AS customer_name,
       CAST(CASE WHEN o.status = 'PAID' THEN 'PAID' ELSE 'OTHER' END AS VARCHAR(16)) AS status_label
FROM t06_orders o
INNER JOIN t06_customers c
  ON o.tenant_id = c.tenant_id AND o.customer_id = c.id
WHERE o.status <> 'VOID' AND (o.note IS NULL OR o.status = 'PAID')
```

## 本轮真机断言

1. **能力与复合键 AST**：`GET /flink-sql/capabilities` 暴露表达式/WHERE/BIGINT、函数白名单为空；
   `POST /flink-sql/validate` 对复合 JOIN ON、复合目标键、表达式与 WHERE 返回 `PASSED` 且真实 L4
   `available=true && compiled=true`；保存版本快照含 2 个 `joinConditions`、6 列投影（CAST/CASE AST）、
   WHERE 与复合目标键；脱敏预览含复合键、CASE WHEN、WHERE，响应/版本/运行不含真实口令。
2. **复合键数据语义与隔离**：快照写入 3 行 `1:100 / 1:101 / 2:100`，同一 `order_id=100` 跨租户并存且
   逐键逐列正确；增量 INSERT `1:102`；UPDATE `1:100` 后表达式/CASE 重算为 `total_amount=23.00`、
   `status_label=PAID`；维表 UPDATE 只传播到该租户该客户的全部订单；复合 JOIN 键变化使 `2:100` 切换到
   `alice-two` 且 CASE 重算；维表 DELETE 使 `1:102` 从目标删除；新订单 `1:103` 使用更新后的客户名；
   WHERE 在 UPDATE 越过条件时删除 `1:103`、在 INSERT 不满足条件时过滤 `2:101`、`2:102` 正常写入。
3. **目标表独占**：第二个任务写同一 Doris 目标表，保存返回 `409`（`FLINK_SQL_TARGET_CONFLICT` 语义），
   脚本断言 409。
4. **无自动 DDL**：校验一个缺失的目标表（`t06_missing_target`）不通过，并直接在 Doris 断言该表未被创建。
5. **重复启动、停止与回收**：运行进入 `RUNNING` 且绑定专属集群；活跃运行存在时重复启动返回 `409`；
   停止请求 200，终态再次停止幂等 200 且状态不变；专属集群 `DESTROYED`，平台容器内无残留
   Flink JM/TM/SQL Client 进程，集群 `lib` 目录已清理。
6. **TM 丢失与 checkpoint**：在隔离平台容器内 `kill -9` 当前 TM 进程；平台保持 `RUNNING` 与
   Flink `RESTARTING`，巡检自动拉起新 TM 并更新台账 PID，作业从 checkpoint 恢复 `RUNNING`；
   恢复后新增 `2:103` 被追平且逐列正确。含口令 SQL 的临时目录在提交后删除，checkpoint `_metadata`
   实际落盘；平台容器日志、运行记录、启动/停止审计不含真实口令或 SQL 原文。
7. **结构漂移**：对 `t06_customers` 执行 `ALTER TABLE ... ADD COLUMN` 后，已保存版本复验返回
   `FAILED + F180`；再次启动返回 `409 FLINK_SQL_STRUCTURE_CHANGED`，且未新增运行记录。

## 发布前门禁与回归

同一最终 jar 上，T03/T04/T05/T06 四个场景分别在隔离平台 + 专属 Flink 集群执行并全部 `EXIT=0`：

| 场景 | 断言结果 | 原始输出 |
|---|---|---|
| `t03` 最小运行闭环 | 101 PASS / 0 FAIL，120 行，SHA-256 `0A3A3712F49678776CB599AB86D796380E45CE0612E85B9BBDBCD8A5700B7C8C` | [t03-flink-sql-e2e-2026-12-29.txt](t03-flink-sql-e2e-2026-12-29.txt) |
| `t04` TM 丢失恢复与治理 | 116 PASS / 0 FAIL，135 行，SHA-256 `1B6D933F8A3254624ABED34222ECCAA4CD3CCBDCA5C81F326C29C892C964A738` | [t04-flink-sql-tm-recovery-2026-12-29.txt](t04-flink-sql-tm-recovery-2026-12-29.txt) |
| `t05` 表达式与 WHERE | 114 PASS / 0 FAIL，133 行，SHA-256 `5BABB15D97775788067825682CEDDB8A890B2DB7E143C28143ED09B8F6D913BF` | [t05-flink-sql-expressions-2026-12-29.txt](t05-flink-sql-expressions-2026-12-29.txt) |
| `t06` 复合键与治理 | 127 PASS / 0 FAIL，146 行，SHA-256 `CC08C289377A6B88826EBE57DC88EAA6C66501696EBC5585E21EDF5DB6214FC8` | [t06-flink-sql-acceptance-2026-12-29.txt](t06-flink-sql-acceptance-2026-12-29.txt) |

这是一组**同一最终 jar 的四次隔离真机运行**，不是单次进程内跑完全部断言；四次均 0 FAIL。

**自动化门禁（本轮真实执行）**：

- 后端全量 `mvn test`（JDK 21）：`dataark-engine` 208 个测试（0 failures/errors，3 skipped）、
  `dataark-migrator` 35 个、`dataark-server` 872 个，全模块 `BUILD SUCCESS`；含 OpenAPI 契约、
  迁移指纹（39 个脚本 / V039）、Flink SQL 开关关闭 403、运行治理/容量 fake 测试及全部既有后端测试。
- 复合键单测：`FlinkSqlDraftCompilerTest` 新增 `compositeKeysPass` 与
  `compositeTargetKeyMustMatchWholeLeftPrimaryKey`，覆盖复合左/右主键、复合 JOIN ON、复合目标键与
  目标键集合不等于左主键集合时的 F134。
- 前端：`pnpm run typecheck`、`pnpm test`（38 个测试文件 / 351 个测试）、`pnpm run build` 全部通过；
  已加入工作台提示文案断言（见下）。
- `tests/ci/check-ui-guardrails.sh` 通过；`tests/ci/check-spring-constructors.sh` 通过
  （扫描 123 个 Spring 组件 / 386 个源文件）。
- 批次 S（T09 受限 SQL 表输入）真机回归在当前最终 jar 上重跑：`tests/e2e-sql/run.sh` `EXIT=0`，
  **97 PASS / 0 FAIL**，118 行，SHA-256 `F0186F6117E1751097F9826968A7A57429CEF0726724D708F7B64A359483E996`；
  原始输出：[t06-regression-e2e-sql-2026-12-29.txt](t06-regression-e2e-sql-2026-12-29.txt)。该重跑覆盖
  SQL 表输入校验/真实 L4、真实 Flink CDC 提交、快照/增量/过滤、停止、补数恢复与四类差异核对。
  既有 [T09 证据](T09-sql-e2e-2026-12-29.md) 作为历史基线保留；本次是同一断言集在当前 jar 上的独立重跑。

**开关与专属集群治理的自动化覆盖**（不作为 T06 真机断言计数，来源为本轮全量测试）：关闭时
`/api/v1/flink-sql/**` 返回 `403 FLINK_SQL_DISABLED`（`FlinkSqlDisabledApiTest` 3 个测试），前端
Flink SQL 页签按能力隐藏（`task-list.spec.ts`）；专属集群禁用、容量预检/竞态、结构漂移、目标冲突等
服务端拒绝路径由 `FlinkSqlRunApiTest` 15 个测试等覆盖。T06 真机只验证了其中的目标表独占、无自动 DDL、
结构漂移、重复启动与凭据边界，不把 fake 测试说成真机验证。

## 真实浏览器 1280 / 深色自检

- 方式：本地后端（端口 18090，临时 SQLite、独立管理员、临时 `ui-mysql`/`ui-doris` 数据源、
  `DATAARK_FLINK_SQL_ENABLED=true`）与 Vite 开发服务（端口 5174，`/api` 代理到 18090）；使用 ego-browser
  真实登录、进入“同步任务 → Flink SQL 流式 → 新建任务”，在同一页面切浅色/深色。
- 视口 **1280×900**（CDP `Emulation.setDeviceMetricsOverride`，刷新后重新设置），dpr ≈ 1：
  light/dark 均 `documentScrollWidth = documentClientWidth = bodyScrollWidth = bodyClientWidth = 1280`，
  无横向溢出；弹窗 left 80 / right 1200 / width 1120 / height 792，`scrollHeight = clientHeight = 790`
  （不超出视口、无内部滚动截断）；light 主色 `#ad5508`、dark 主色 `#f0a04b`、dark 弹窗背景
  `rgb(26,29,34)`；能力区显示“表达式与 WHERE 已开放”、BIGINT、CASE WHEN、CAST。
- **发现并修复**：真实浏览器发现 `FlinkSqlWorkbench.vue` 仍写“不支持表达式”，与 T05 能力清单矛盾。
  已改为基于服务端能力的 computed 提示（`data-test="flink-sql-hint"`），并新增组件测试断言；修复后
  重新执行 typecheck、全量前端测试、构建与浏览器自检。
- 截图（1280×900）：
  [浅色](T06-browser-light-2026-12-29.png)（181,006 字节，SHA-256 `96E83D70B30343B897B6C93238A0691AE0A265F0D6475CE68234684D360C43A8`）、
  [深色](T06-browser-dark-2026-12-29.png)（178,979 字节，SHA-256 `A3C19C4FE730A5E269F58F9CD7B2FD3E57D77E8C977573691B315FE7DD7C4DCD`）。
- 边界：该自检验证真实登录、页签/弹窗、能力文案、1280 布局与深色 token；使用临时 SQLite 与临时数据源，
  未提交真实 L4/作业。真实 L4 与提交结果以本页真机 E2E 为准。浏览器任务空间已
  `finish({ keep: [] })` 关闭，本地后端与 Vite 已停止。

## 配置透传与默认关闭

- `FlinkSqlProperties.active()` 仅在显式 `true` 时为真，默认关闭；T06 未改变生产默认值。
- `deploy/compose/compose.images.yml`、`compose.dev.yml` 新增 `DATAARK_FLINK_SQL_ENABLED`、专属集群开关与
  容量参数透传，默认 `false`，state dir 为 `/var/lib/dataark/clusters`；`compose.loop.yml` 新增
  `DATAARK_LOOP_FLINK_SQL_ENABLED` 透传，默认 `false`；`.env.example` 追加默认关闭块。
- 已实际执行配置渲染（`docker compose ... config --quiet`）：`.env.example` + `compose.images.yml`、
  `.env.example` + `compose.dev.yml` 均 `exit 0`；loop 在设置 `DATAARK_LOOP_STATE=<repo>/.loop` 并使用
  `.loop/secrets.env` 后 `config --quiet` `exit 0`。**未验证**在生产 compose 镜像中真实启动 Flink SQL：
  镜像必须另含 Flink 1.20.1 SQL Client 与 CDC 连接器；本轮真机使用 loop 来源镜像 + 隔离平台容器。

## 边界与未验证

- 首期范围仍是单并行度、单 TM（TM 进程丢失恢复，不含 JobManager 丢失）、合成数据与一次 TM 丢失；
  函数白名单为空；不支持聚合/窗口/LEFT/RIGHT/FULL/CROSS JOIN/第三张表/子查询/CTE/UNION/DISTINCT/
  ORDER BY/LIMIT/`*`/UDF/多语句/注释/DML/DDL；复合主键/唯一键按 D4 集合一一映射在本轮已验证。
- 未验证：长稳/吞吐/规模、exactly-once 承诺、JobManager 丢失恢复、保存点/停止保存点、生产发布/审批/
  rollout、真实生产 compose 部署与镜像构建。不得把本证据写成这些场景已通过。
- 回归口径：本轮跑了全量后端测试（含补数/核对/编排/CDC 的集成测试）与批次 S 真机回归；**未重复运行**
  `tests/e2e`、`tests/e2e-cdc`、`tests/etl-p3-*` 等全部旧真机套件，历史 T09 等证据保留为既有基线。
  旧真机套件是否仍可运行未被本轮单独证明。
- 父规格 [#11](https://github.com/Astronaut224/DataArk/issues/11) 保持 open；本票关闭不等于父规格关闭或
  生产开关开启。
