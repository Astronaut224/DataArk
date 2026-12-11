# ETL 开发交接（截至 2026-12-11 10:30）

> 用途：让**新会话**从当前进度直接继续，不重复讨论已冻结的决策。
> 精简优先：这里只写"现在是什么状态、下一步做什么、怎么验证"。
> 详细方案见 [ETL-PLAN](ETL-PLAN.md) / [ETL-P2-DESIGN](ETL-P2-DESIGN.md) / [ETL-P3-DESIGN](ETL-P3-DESIGN.md) / [ADR-0061](ADR/ADR-0061-etl-constrained-expressions.md)。

---

## 1. 一句话状态

**P0/P1/P2 功能已验收；P2 生产稳定性未通过；P3 核心链路已实现但端到端未验证——不进行阶段验收。**
生产开关 `dataark.etl.enabled` 必须保持 **false**。

---

## 2. Git 状态（唯一事实来源，执行前先核对）

| 项 | 值 |
|---|---|
| 分支 | `main` |
| HEAD | `2a62a4b`（2026-12-10 13:18，"docs: 沉淀前端界面规范…"） |
| 已暂存未提交 | **135 个文件**（含本文件），**尚未 commit** |
| 未跟踪文件 | 0 |
| 未暂存改动 | 0（`git diff --name-only` 为空） |

核查命令：`git status --short | cut -c1-2 | sort | uniq -c` → 期望只有 `A `（新增）与 `M `（修改），
且 `git diff --name-only` 为空、`git ls-files --others --exclude-standard` 为空。

含义：**P1 + P2 + P3 的全部代码与文档都在暂存区，尚未形成提交点**。新会话第一件事是核对上表，
再决定是否提交（建议按阶段拆 3 个 commit，见 §8）。

---

## 3. 已完成（有证据）

### 3.1 P0 约束厘清
- 70 格表达式语义矩阵（含除法、NULL、溢出）；指标口径探明；Filter 语义量清。

### 3.2 P1 受限表达式引擎（`backend/dataark-engine/.../etl/`）
`Expression`（sealed AST）/ `TypeChecker` / `CdcRenderer` / `MysqlRenderer` / `ExpressionCompiler` /
`ExpressionJson`（AST JSON codec）/ `CdcClassLoaderCache` / `L4Validator` + `CdcClasspathL4Validator`。

- 引擎 **163 例**全绿；L4 真机 11/11；真机 7 行×10 列与 MySQL 逐格一致。
- 已知边界：仅 `ROUND`/`UPPER`；除法只放行 `DivisionSupport.VERIFIED`；可空列算术/比较一律拒绝。

### 3.3 P2 实时 ETL（功能验收通过）
- 模型：`TableTransform` / `ComputedColumn` / `EtlTableConfig` / `TaskSpecDocument.etlEnabled` + `etlRulesVersion`。
- YAML：只发 `projection` 与原生 `filter`；`spec_json` 不可变（触发器保护）。
- 接口：`GET /api/v1/etl/capabilities`、`POST /api/v1/etl/validate`（四态 `PASSED/FAILED/L4_UNAVAILABLE/UNVERIFIED`，试算只读限行）。
- 前端：`EtlConfigPanel.vue` + `ExpressionBuilder.vue`（无 SQL 输入框，白名单来自服务端）。
- 真机：快照 4×7 一致；**增量 12/12**；浏览器 8 场景（真实 Chromium + 桩 API）。

### 3.4 P3 核心链路（已实现，未端到端验证）
| 能力 | 落点 |
|---|---|
| 表达式同源 | 补数只取 `ExpressionCompiler` 的 `mysqlText`，无第二套逻辑 |
| 版本绑定（不可变） | 新表 `sync_backfill_job_etl`（`task_version`/`rules_version`/`snapshot_hash`/`projection_json`/`filter_sql`），**无 update 方法** |
| 补数 SQL | `SELECT 源列, <expr> AS 目标列` + `WHERE (分片) AND (filter)` |
| 护栏 | `EtlBackfillGuard`：部分输出字段 / `partial_columns` / 共享表 / filter+实时并发 → 拒绝；非 ETL 旧任务不拦 |
| 修掉的旧缺陷 | `columnsOf(job)` 由 `currentDocument` 改为 `documentOfVersion(job.taskVersion())` |

---

## 4. 未完成验收项（P3 不验收的原因）

| # | 项 | 状态 | 缺什么 |
|---|---|---|---|
| 1 | 编排端到端：停实时（savepoint）→ 补数 → 恢复 → 追平 | **未验证** | 真实集群跑一遍 + 逐主键核对 |
| 2 | 并发补数 + 实时同跑（有可靠版本列/sequence 放行场景） | **未验证** | 真机并发 + 终值判定 |
| 3 | DELETE 与补数竞争"不复活已删行" | **未验证** | 源端删除与补数交错时序测试 |
| 4 | 断点续跑使用绑定版本（逻辑已改） | **无真机证据** | 中途改配置后续跑，比对分片数据 |
| 5 | Label 幂等：超时已提交/部分批次失败 | 沿用既有实现 | 现有用例覆盖重试，缺"超时但已提交"注入 |
| 6 | 双引擎对照扩展到全 70 格 | 仅覆盖已验证组合 | 矩阵扩展（需 S1 受控的提交额度） |
| 7 | 索引/性能：filter 在无索引列 | 未量化 | `EXPLAIN` 抽检 + 千万级分片实测 |

已闭环的验收子项：补数 SQL 形状、双引擎数值一致（已验证组合）、四类禁止项拦截、旧任务零改动（686 例回归）。

---

## 5. 测试命令与最新结果

> Windows 环境；`mvn` 在 `D:/workspace/apache-maven-3.8.8/bin/mvn.cmd`，本地仓库 `D:/opt/maven-repository`（离线 `-o`）。
> 本机 `timeout mvn` 会失败（exit 126），不要用。JDK：`C:/Users/WYH/scoop/apps/temurin21-jdk/current`。

| 目标 | 命令（在仓库根执行） | 最新结果（2026-12-11） |
|---|---|---|
| 后端全量 | `cd backend && mvn -o -pl dataark-server -am test` | **686 例全绿**（10:1x，P3 代码完成时） |
| 引擎 | `cd backend && mvn -o -pl dataark-engine test` | **163 例全绿**（10:2x） |
| 前端单测 | `cd frontend && node node_modules/vitest/vitest.mjs run` | **303 例全绿**（09:30，P2 面板完成时） |
| 前端类型 | `cd frontend && node node_modules/vue-tsc/bin/vue-tsc.js --noEmit` | 0 错 |
| 前端构建 | `cd frontend && node node_modules/vite/bin/vite.js build` | 通过 |
| 真机：补数 SQL + 双引擎 | `bash tests/etl-p3-backfill/run.sh`（需 docker，仅 MySQL） | **PASS=8 / FAIL=0**（10:2x，改随机口令后复跑仍 8/8） |
| 真机：增量 CDC | `bash tests/etl-p2-engine/run-incremental.sh`（需 Doris 口令） | 12/12（历史结果） |
| 仓库门禁 | `bash tests/ci/check-repo-completeness.sh` | `[B10] OK` |

> 说明：以上结果在**最后一次代码改动之后**跑的；本次交接只改了文档，
> 因此数字仍代表当前代码。若新会话改了任何 Java/TS，必须重跑对应套件再引用数字。
>
> 前端 `node` 必须是 nvm 的 v22（`C:/Users/WYH/AppData/Roaming/nvm/v22.22.2/node.exe`）：
> PATH 里的全局 node 过旧，跑 `vue-tsc` 会报 `Unexpected token '??='`。

---

## 6. 测试环境与恢复方式

**形态**：一台隔离测试机（凭据由会话方提供，**不入库、不写进文档**），上面跑着 Docker Compose：
平台容器 + Flink JobManager/TaskManager + 单 BE 的 Doris。Flink 侧 2 slots。

**恢复步骤**（新会话照做即可）：
1. 确认三个容器在跑：`dataark-*-server-1`、`flink-jobmanager-1`、`flink-taskmanager-1`；
2. 健康检查：`curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:18098/api/v1/health` → 期望 `200`；
3. 确认没有残留作业：`curl -s http://flink-jobmanager:8081/jobs/overview`，活跃作业应为 0；
4. 真机脚本都是自建自清（`trap` 里删容器/库/临时文件），中断后手工清理：
   `docker ps -a | grep dataark-p` → `docker rm -f`，并删掉 `/dev/shm/dataark-p*`；
5. 客户端工具在容器内（`flink-cdc.sh`、`mysql` 客户端），宿主机不需要装。

**环境限制（会直接影响判断，务必记住）**：
- Flink 镜像只有 JRE：没有 `jcmd/jmap/jstat`，Metaspace 只能走 REST 指标（见 §7）；
- `/metrics` 端点不可用，但 `/jobmanager/metrics`、`/taskmanagers/{id}/metrics` **可用**；
- 平台容器控制台是 GBK，SSH 回传中文会乱码——判断结果看数字与 `[PASS]/[FAIL]` 标记；
- **S1 未解除前，不要扩大真实 Flink 作业的重复提交/故障注入/大规模压测**（单轮提交数 ≤5）。

---

## 7. S1 遗留风险：Flink JM/TM Metaspace（未解决，生产发布硬门禁）

**实测证据**（`tests/etl-p2-engine/metaspace-baseline.sh`）：

| 时点 | JM | TM |
|---|---|---|
| 基线 | 226.4 MB / 39,370 类 / 卸载 573 | 167.7 MB / 29,749 / 401 |
| 第 1 轮后 | 246.7 MB / 42,695 / 573 | 187.2 MB / 33,235 / 895 |
| 第 2 轮（提交失败） | **0.0 MB / 8,845（进程重启）** | 187.6 MB / 33,359 / 895 |
| 第 3 轮后 | 79.6 MB / 15,380 | 210.3 MB / 37,222 / 895 |

- 每轮提交+取消：JM/TM 各 **+20 MB / +3.4k 类**；上限 **256 MB**，JM 基线已 88%；
- TM `ClassesUnloaded` 固定 895 不涨；测量期间 JM `restarts` 4→5（`OOMKilled=false`）。
- **不得**由"卸载数没涨"直接认定永久泄漏根因；**重启前后数据不能当同一进程连续增长**。

**待办（按序）**：① 普通 CDC vs ETL CDC 对照；② `LibraryCacheManager`/`JobClassLoader` 生命周期；
③ Flink CDC/Janino/JDBC 驱动/静态缓存引用；④ CLI 提交方式与动态类加载；
⑤ 显式 GC 后卸载验证（需临时 JDK 工具）；⑥ 结合容器内存评估 metaspace 配置；
⑦ 每次记录进程标识/时长/类数/Metaspace/GC/重启次数。

**禁止**：用"调大 Metaspace"或"定期重启"当最终方案。

---

## 8. 下一步任务（可直接执行）

**P0（先做，半天内）**
1. 核对 §2 的 Git 状态；把暂存内容拆成 3 个提交：P1 引擎 / P2 实时+前端 / P3 补数。
2. 跑一遍 §5 的后端+引擎+前端命令，确认数字仍是 686/163/303（防止交接漂移）。

**P1（P3 收口，需要真实集群窗口）**
3. 编排端到端：用 `OrchestrationService`（stop-with-savepoint → 补数 → resume），
   期间向源端写入 INSERT/UPDATE/DELETE，恢复后**逐主键**核对目标表；结果写进
   `tests/etl-p3-backfill/README.md` 与 DEVELOPMENT-PROGRESS。
4. 断点续跑用绑定版本：创建补数 → 改任务配置 → 续跑 → 断言仍按旧版本表达式写入。
5. filter 在无索引列的 `EXPLAIN` 抽检 + 单分片耗时，给出界面提示所需的实测数字。

**P2（S1 专项，与 P3 并行、不阻塞离线开发）**
6. 按 §7 的 7 项待办推进；第①项（ETL vs 普通 CDC 对照）成本最低、信息量最大。
7. 每次测量把"进程标识/是否重启"记进表格，避免拿重启前后的数据算增长率。

**不要做**：不提前实现 P4（差异清理）、P5（交互打磨）、P6（SQL 预览）；
不改已冻结决策（AST 唯一真源、双渲染、Filter 只引用源列、永不自动 TRUNCATE、Savepoint 跨 transform 禁止）。

---

## 9. 关键不变量（违反即回归）

1. **AST 是唯一真源**；`expressionText` 只读预览，前端永不拼 SQL。
2. **补数不得另写转换逻辑**：只用 `ExpressionCompiler` 的 `mysqlText`。
3. **补数绑定不可变**：`sync_backfill_job_etl` 只插不改；续跑读绑定版本。
4. **四态不可折叠**：`L4_UNAVAILABLE` ≠ 通过，界面必须显示"未验证"。
5. **非 ETL 旧任务零改动**：补数 SQL 逐字符一致（有金样测试）。
6. **双引擎对照比数值，不比字符串**（`5.25` vs `5.250000` 是同一值）。
7. **安全护栏在服务端**：创建/提交/恢复/重试入口都要过，前端隐藏不算控制。
8. **多构造器必须 `@Autowired`**：已两次因 Spring 选不中构造器导致全量上下文失败
   （`TaskSpecAssembler`、`BackfillService`）——新增构造器时务必复查。

---

## 10. 文件地图（改哪里）

| 改什么 | 去哪 |
|---|---|
| 表达式语义/渲染 | `backend/dataark-engine/src/main/java/com/dataark/engine/etl/` |
| YAML 输出 | `engine/pipeline/FlinkCdcYamlGenerator.java`、`spec/TableTransform.java` |
| 实时校验/开关/接口 | `backend/dataark-server/.../task/etl/`（`EtlConfigValidator`、`EtlValidateService`、`EtlController`、`EtlGate`） |
| 任务版本与模型 | `task/TaskService.java`、`task/TaskSpecAssembler.java`、`task/spec/` |
| 补数 | `backend/dataark-server/.../backfill/`（`BackfillService`、`EtlBackfillGuard`、`EtlBackfillRenderer`、`source/JdbcBackfillSourceReader`、`BackfillRepository`） |
| 编排（停→补→恢复） | `backend/dataark-server/.../orchestration/` |
| 迁移 | `backend/dataark-server/src/main/resources/db/migration/V035__backfill_job_etl.sql` |
| 前端面板 | `frontend/src/components/EtlConfigPanel.vue`、`ExpressionBuilder.vue`、`TaskEditDialog.vue`、`api/etl.ts`、`types/etl.ts` |
| 真机脚本 | `tests/etl-p3-backfill/`、`tests/etl-p2-engine/`、`tests/etl-l4/` |
| 阶段状态 | `docs/ETL-PLAN.md` §0.0、`docs/DEVELOPMENT-PROGRESS.md` §5.1/§5.3/§7 |
