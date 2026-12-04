# ADR-0007：CDC 引擎边界（TaskSpec → Flink CDC YAML → CLI / REST）

- 状态：已接受
- 日期：2026-11-24
- 关联：T004；`backend/dataark-engine`、`docs/ARCHITECTURE.md` §4.2、§7

## 背景

T004 需要把「用户配置的同步任务」变成 Flink CDC 3.7 能执行的东西。约束：

1. Flink CDC 3.x 的执行入口是 **YAML pipeline**，必须用 `flink-cdc.sh -f pipeline.yaml` 提交；
   Flink REST **不能**把 YAML 当 JAR 提交（AGENTS.md 明确禁止这种错误做法）。
2. YAML 内含源库/目标库的明文密码，属于**敏感产物**，不能落库、不能进日志、不能回显。
3. 任务配置需要可审计、可复现：同一 TaskSpec 必须生成同一份 YAML。
4. 引擎逻辑要能被 CLI、测试、后续独立进程复用，不应被 Spring 生命周期绑死。

## 决策

### 1. `dataark-engine` 是纯 Java 模块，不依赖 Spring

- 只依赖 Jackson（解析 Flink REST 响应）；
- 与 Spring 的装配留在 `dataark-server`（T005 引入 TaskSpec 持久化与任务 API 时再接）；
- 好处：引擎可单测（本模块 21 个用例）、可被 CLI 复用、可在不启 Web 上下文的情况下回归。

### 2. YAML 生成是纯函数，输出确定

`FlinkCdcYamlGenerator.generate(TaskSpec)`：

- 校验先行（`TaskSpecValidator`，一次返回全部问题），非法配置不产出半成品 YAML；
- 不含时间戳/随机量/UUID，同输入同输出，便于审计与 diff；
- 键顺序固定，便于人工 review；
- 字符串一律双引号并转义，避免密码中的 `"`/`\` 破坏结构。

### 3. 密码只存在于内存与受限临时文件

- `TaskSpec`/`MySqlSource`/`DorisSink` 的 `toString()` 全部脱敏（`password=***`），
  防止 `log.info("{}", spec)` 这类常见事故；
- 需要展示/记录 YAML 时**只能**用 `generateRedacted()`（结构保留、密码替换为 `******`）；
- 提交时由调用方写入临时文件（T005 实现：`Files.createTempFile` + `POSIX 600` + `finally` 删除），
  YAML 不进数据库、不进审计日志正文。

### 4. 提交走 CLI，状态/停止走 REST

| 动作 | 通道 | 说明 |
|---|---|---|
| 提交 pipeline | `flink-cdc.sh <pipeline.yaml> --flink-home <home> -t remote` | 唯一受支持的提交方式；命令由 `FlinkCdcCli` 构造 |
| 查询状态 | `GET /jobs/{id}`、`GET /jobs/overview` | `FlinkRestClient` |
| 取消 | `PATCH /jobs/{id}?mode=cancel` | 不等待保存点 |
| 停止 | **`POST /jobs/{id}/stop`**（body 可带 `drain`/`targetDirectory`） | Flink 1.20 移除了 `?mode=stop`；PATCH 该路径返回 404 |

`FlinkRestClient` 只做这三类调用；错误统一抛 `EngineException`（带 HTTP 状态码），
消息不包含 Flink 响应体全文，避免把集群内部细节透到界面。

### 5. 版本与默认值

- 锁定 Flink 1.20 + Flink CDC 3.7，不使用 3.8-SNAPSHOT；
- Doris sink 默认 `replication_num=1`（单机 PoC）、`light_schema_change=true`（避免大范围重建表）；
- `schema.change.behavior` 只允许 `evolve / lenient / ignore / exception`；
- route 未显式给出时按 `源库表 → sink.database.同名表` 推导，保证 Doris 侧始终有明确库名。

## 后果

- **尚未在真实 Flink/Doris 集群验证**：本模块目前只做了契约级测试（YAML 结构、脱敏、校验、
  CLI 参数、REST 请求构造）。YAML 的字段名/取值需在 T004 的集群 PoC 中用
  `flink-cdc.sh` 实跑确认（尤其 `route`、`schema.change.behavior`、Doris sink 的
  `table.create.properties.*`），差异要在本 ADR 与生成器里同步修正。
- 单机 Doris 必须 `replication_num=1`，否则建表失败；该默认值不可用于生产多副本集群，
  生产环境应由数据源属性覆盖（T005 增加配置项）。
- 保存点/断点恢复（T006）需要 CLI 支持 `--from-savepoint`，本模块预留了命令构造扩展点，
  但本轮未实现。
- 引擎不做事务保证：提交成功 ≠ 数据正确；全量快照与 binlog 交接仍需故障恢复与逐键一致性验证（T004 PoC 的验收重点）。

## 实测修正（2026-11-24，Flink 1.20.1 + CDC 3.7.0 + MySQL 8.0.46 → Doris）

用真实 CLI 提交引擎生成的 YAML 后，发现并修正了以下问题（均已写入代码与测试）：

1. **`-f` 选项不存在**：CDC 3.7 的 `flink-cdc.sh` 把 pipeline 文件作为**位置参数**，
   目标用 `-t local|remote|yarn-session|...`，单机自测可用 `--use-mini-cluster`。
   引擎最初生成的 `flink-cdc.sh -f pipeline.yaml` 直接被 CLI 拒绝
   （`UnrecognizedOptionException: Unrecognized option: -f`）。已改为位置参数并加回归测试。
2. **MySQL 8 认证需要 `allowPublicKeyRetrieval`**：源库使用 `caching_sha2_password` 且未启用 TLS 时，
   CDC 建连报 `Public Key Retrieval is not allowed`。引擎新增
   `MySqlSource.jdbcProperties`，渲染为 `jdbc.properties.<key>: <value>`。
3. **`server-time-zone` 必须与源 MySQL 服务器一致**：源库为 UTC 而配置 `Asia/Shanghai` 时，
   CDC 直接拒绝：`The MySQL server has a timezone offset (0 seconds ahead of UTC) which does not match
   the configured timezone`。该值应从数据源探测结果推导，不能沿用浏览器/服务器本地时区。
4. ~~**MySQL 8.4 不可作为 CDC 3.7 源库**~~：**该结论已作废（2026-12-04 实测推翻）**。
   原判断说 8.4 移除了 `SHOW MASTER STATUS`（改为 `SHOW BINARY LOG STATUS`）导致 Debezium 失败；
   实测连接器会先探新语句、失败才回落，8.4 上走新语法。后续又误判为 `binlog_format` 被移除，
   同样不成立——8.4.5 里该变量仍在（值为 ROW）。
   **实测结论：MySQL 8.4.5 + 本连接器可正常跑 CDC**（快照与增量均通过），详见 ADR-0056。
   教训：不要用手册推断替代实测。
   > **2026-12-04 修正（第二次）**：本条判断**已完全推翻**。第一次修正说原因是
   > `binlog_format` 被移除——不对，8.4.5 实测该变量仍在（值为 ROW）。真实的端到端结论是：
   > **MySQL 8.4.5 + 本连接器可以正常跑 CDC**（快照与增量均通过）。详见 ADR-0056。
   > 教训：不要用手册推断替代实测。
5. **源库账号需要 CDC 权限**：至少 `SELECT, RELOAD, SHOW DATABASES, REPLICATION SLAVE, REPLICATION CLIENT`，
   否则报 `Access denied; you need (at least one of) the SUPER, REPLICATION CLIENT privilege(s)`。
6. **`--use-mini-cluster` 会触发 Doris 连接器类重复加载**：
   `ClassCastException: cannot assign instance of org.apache.doris.flink.cfg.DorisOptions`。
   Doris pipeline connector jar 内未 shade 地打包了 9773 个 `org.apache.doris` 类，
   mini-cluster 下与 `lib/` 形成双亲委派冲突。改用 `-t remote` 提交到独立集群可规避。
7. **MySQL JDBC 驱动需显式随作业分发**：仅放入 `$FLINK_CDC_HOME/lib` 不够，
   远端提交必须在命令行加 `--jar <mysql-connector-j>.jar`，否则 TaskManager 侧
   `ClassNotFoundException: com.mysql.cj.jdbc.Driver`。

8. **优雅停止端点是 `POST /jobs/{id}/stop`**：`?mode=stop` 在 1.20 已移除；改用 PATCH 同路径会 404，
   必须 POST，成功返回 202 + request-id。引擎已修正并加测试。

### PoC 最终结果（2026-11-24，已完成）

环境：Flink 1.20.1 + CDC 3.7.0（`-1.20` 版本）+ MySQL 8.0.46（ROW/FULL binlog）
→ Doris 3.1.4-rc02（远端测试集群，仅用自建临时库 `dataark_poc`，验证后已 `DROP DATABASE`）。

| 环节 | 结果 |
|---|---|
| YAML 被 CLI 接受并提交 | ✅ `Pipeline has been submitted` + Job ID |
| 源端全量快照 | ✅ 2 行 |
| Doris 自动建表 | ✅ `UNIQUE KEY(id)`、`enable_unique_key_merge_on_write=true`、`replication_allocation:1` |
| 增量 INSERT/UPDATE/DELETE | ✅ 逐键与源库完全一致 |
| 优雅停止 + 保存点 | ✅ `POST /jobs/{id}/stop`(drain) 生成 `savepoint-3022b9-...` |
| 从保存点恢复 | ✅ 停机期间写入的行恰好一次到达，无丢失无重复 |
| 本平台元数据读取 Doris | ✅ `/tables`、`/schema` 返回真实 Key 模型与 DDL |

遗留（T005/T006 处理）：任务持久化与鉴权、多并行度压测、Doris UNIQUE KEY 乱序覆盖策略确认
（当前表无 sequence 列，merge-on-write 下仍是“按写入顺序覆盖”，切换/补数前必须显式确认）。
