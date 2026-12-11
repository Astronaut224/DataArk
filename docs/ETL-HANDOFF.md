# ETL 开发交接（截至 2026-12-11 12:30）

> 用途：让**新会话**从当前进度直接继续，不重复讨论已冻结的决策。
> 精简优先：这里只写"现在是什么状态、下一步做什么、怎么验证"。
> 详细方案见 [ETL-PLAN](ETL-PLAN.md) / [ETL-P2-DESIGN](ETL-P2-DESIGN.md) / [ETL-P3-DESIGN](ETL-P3-DESIGN.md) /
> [S1-METASPACE-ANALYSIS](S1-METASPACE-ANALYSIS.md) / [ADR-0061](ADR/ADR-0061-etl-constrained-expressions.md)。

---

## 1. 一句话状态

**P0/P1/P2 功能已验收；P3 的 8 个真机场景已全部在真机通过（56 条断言 0 失败）。
P4 设计已提交（`docs/ETL-P4-DESIGN.md`），P4 第一项已实现并有单测：**核对期望值渲染**
（计算列参与核对：源库按同一份 AST 快照算出期望值 + 源侧谓词并入 filter）。
S1（JM Metaspace）已定位到"每作业残留一个 ChildFirstClassLoader"，尚未修复——仍是 G 门禁硬项。**
生产开关 `dataark.etl.enabled` 必须保持 **false**。

---

## 2. Git 状态（唯一事实来源，执行前先核对）

| 项 | 值 |
|---|---|
| 分支 | `main` |
| HEAD | `36cf5f7`（`feat(etl): 实时 ETL 与历史补数（P2/P3 …）`） |
| 前一条 | `e10a6a5`（`feat(etl): 受限表达式引擎与 transform 规格（P1 引擎侧）`） |
| 已提交 | P1 引擎全部代码 + P2/P3 服务端/前端/迁移/真机脚本/文档 |
| 未提交（本轮新增） | 见 §9 文件清单（S1 分析、P3 编排验收脚本、若干缺陷修复与单测、Springer 门禁） |

本轮修的真实缺陷（都有单测/真机回归，详见 `tests/etl-p3-orchestration/README.md`）：
1. **冗余投影裁剪吞掉 ETL**（最严重：作业 RUNNING、计算列恒 NULL、平台无报错）；
2. Doris `decimalv3(20, 6)` 类型映射不上，误报"计算列不存在"；
3. L4 只认 `FLINK_HOME`，容器配 `DATAARK_ENGINE_FLINK_HOME` 时报 `ParseException`；
4. 核对器：`Timestamp` 亚毫秒被算两次（跨秒假差异）、`Float` 扩宽成 double（0.1f ≠ 0.1d）。

---

## 3. 已完成（有真机证据）

### 3.1 P0/P1（不变）
70 格语义矩阵；受限表达式引擎 163 例；L4 真机 11/11；真机 7 行×10 列逐格一致。

### 3.2 P2 实时 ETL（功能验收通过）
`projection` + 原生 `filter`；四态校验 `PASSED/FAILED/L4_UNAVAILABLE/UNVERIFIED`；
前端无 SQL 输入框；真机快照/增量 12/12；浏览器 8 场景。

### 3.3 P3 真机验收（2026-12-11，8 场景全通过）

环境：本机 Docker Desktop 隔离全栈（Flink 1.20.1 + CDC 3.7 + MySQL 8.0 + Doris 3.1.4）。
脚本：`PYTHONUTF8=1 python3 tests/etl-p3-orchestration/driver.py s1 s2 s3 s4 s5 s6 s7 s8`
（说明见 `tests/etl-p3-orchestration/README.md`）。

| 场景 | 覆盖 | 结果 |
|---|---|---|
| s1 | 编排端到端：停实时（savepoint）→ 补数 → 恢复 → 追平；期间 INSERT/UPDATE/DELETE；恢复后继续增量；逐主键逐字段核对 | PASS 14/14 |
| s2 | 无可靠版本列的 ETL 任务（**即使没有 Filter**）实时与补数并发必须被拒；反方向同样拒；取消后可正常提交 | PASS 6/6 |
| s3 | 有 sequence 时实时与补数**并发**写入，终值 = 最新源值 | PASS 5/5 |
| s4 | DELETE 与补数竞争：已删除行不复活；全表一致 | PASS 4/4 |
| s5 | 补数（含执行/续跑）始终用**原始任务版本**表达式：改配置产生 v2 后，v1 作业仍按 v1 写；新作业按 v2 写 | PASS 12/12 |
| s6 | 同一 job 重试 label 幂等（行数不变）、新 job 合法重补（行数不变）、全表一致 | PASS 6/6 |
| s7 | 编排进行中重启平台：重启后编排继续到 SUCCEEDED、数据一致、写入互斥仍生效 | PASS 3/3 |
| s8 | 跨 Filter 边界（行跨出→目标行删除；跨入→出现）+ filter 任务禁止并发补数（文案指向受控编排） | PASS 6/6 |

## 4. P3 未完成验收项

| # | 项 | 状态 | 缺什么 |
|---|---|---|---|
| 1 | 编排端到端 | **s1 通过** | — |
| 2 | 有可靠版本列（sequence）时实时与补数并发一致性 | **s3 通过** | — |
| 3 | DELETE 与补数竞争"已删行不复活" | **s4 通过** | 建议再加"长时序 + 大批量"压力变体 |
| 4 | 执行/续跑使用原始任务版本 + 规则版本 | **s5 通过** | 建议再加"真中断（cancel 中途）后续跑"变体 |
| 5 | 中断/失败/取消后正确恢复 | 部分（s5 覆盖执行期版本；取消中断未单独验证） | 需真中断注入 |
| 6 | 平台重启后编排与互斥恢复 | **s7 通过** | — |
| 7 | 同一批次重试幂等 / 合法重补 | **s6 通过** | 缺"超时但已提交"注入（Stream Load 超时） |
| 8 | 跨 Filter 边界 | **s8 通过** | — |
| 9 | 双引擎对照扩展全 70 格 | 仅已验证组合 | 需要 S1 受控的提交额度 |
| 10 | filter 在无索引列的 `EXPLAIN` 抽检 | 未量化 | 需千万级数据 |
| 11 | 核对器：计算列不参与核对（能力缺口） | 未实现 | 需"源端按表达式渲染同一列"的能力，P4 承接 |
| 12 | 设计 §7 的软删除谓词（平台自动加"仅取未删除行"） | **未实现**（平台无软删除概念） | 设计/实现差异，需决策是否纳入 P4 |

---

## 5. 测试命令与最新结果（2026-12-11，本机 Windows）

> `mvn` 在 `D:/workspace/apache-maven-3.8.8/bin/mvn.cmd`，本地仓库 `D:/opt/maven-repository`（离线 `-o`）；
> JDK `C:/Users/WYH/scoop/apps/temurin21-jdk/current`；本机 node 用 nvm v22
> （`C:/Users/WYH/AppData/Roaming/nvm/v22.22.2/node.exe`）。
> **打 jar 一律 `mvn clean package`**：本机增量编译会吃到旧 class（本轮因此把缺 `@Autowired`
> 的 class 打进了 jar，真机 500，排查花了一小时）。

| 目标 | 命令（仓库根/子目录见括号） | 最新结果 |
|---|---|---|
| 后端全量 | `cd backend && mvn -o -B -pl dataark-server -am test -Dmaven.repo.local=D:/opt/maven-repository` | **686 例全绿**（11:01，改动前基线） |
| 引擎 | `cd backend && mvn -o -B -pl dataark-engine test …` | 163 例全绿 |
| 前端单测 | `cd frontend && <node22> node_modules/vitest/vitest.mjs run` | **303 例全绿**（11:02；与 maven 并行跑会因 5s 超时假红） |
| 前端类型/构建 | `<node22> node_modules/vue-tsc/bin/vue-tsc.js --noEmit` / `node_modules/vite/bin/vite.js build` | 0 错 / 通过 |
| P3 编排+并发拒绝 | `PYTHONUTF8=1 python3 tests/etl-p3-orchestration/driver.py s1 s2` | **s1 14/14、s2 6/6** |
| S1 Metaspace 测量 | `S1_ROUNDS=3 bash tests/etl-s1-metaspace/run.sh` | 见 §7 |
| 补数 SQL 形状 | `bash tests/etl-p3-backfill/run.sh` | PASS 8 / FAIL 0（历史结果） |
| 仓库门禁 | `bash tests/ci/check-repo-completeness.sh`；`bash tests/ci/check-spring-constructors.sh` | OK / OK |

**改动 Java 后必须重跑**：至少 `-pl dataark-server -am test`（686 例）。只跑单类会漏掉装配类回归。

---

## 6. 测试环境（本机 Docker Desktop，不是远端机器）

`deploy/scripts/loop-stack.sh up` 起完整隔离栈：MySQL 8.0（binlog ROW/FULL）+ Doris 3.1.4（单 BE）
+ Flink 1.20.1（2 slot）+ 平台 + 可选前端。版本与生产锁定版本一致。

本轮实际使用的参数（16GB 内存机器的可行配置）：
```bash
DATAARK_ETL_ENABLED=true \
DATAARK_LOOP_SLOTS=2 DATAARK_LOOP_SLOTS_PER_TM=2 DATAARK_LOOP_TM_MEM_MB=3072 \
DATAARK_LOOP_MIN_FREE_MEMORY_MB=256 \
DATAARK_LOOP_FLINK_IMAGE=dataark/flink-jcmd:1.20.1 \
DATAARK_LOOP_JM_METASPACE_MB=512 DATAARK_LOOP_TM_METASPACE_MB=512 \
bash deploy/scripts/loop-stack.sh up
```

- **jcmd 镜像**：`deploy/docker/flink-jcmd/Dockerfile`（给 Flink 官方镜像补 JDK 工具，不改 JAVA_HOME）。
  生产不用它；S1 的测量必须有 `jcmd`（REST 不暴露 classloader 数）。
- **CDC 发行版**缓存在 `.loop/flink-cdc`（首次会下载约 20MB + 3 个连接器 jar）。
- 平台 jar 变更会由脚本自动重建 `dataark-server` 容器；**单文件挂载**所以必须整容器重建。
- 口令在 `.loop/secrets.env`，管理员初始口令在 `.loop/data/initial-admin-password.txt`（均 git 忽略）。

---

## 7. S1 遗留风险：JM/TM Metaspace（已定位，未修复，G 门禁硬项）

### 7.1 本轮实测（`tests/etl-s1-metaspace/run.sh`，CSV 在 `.loop/s1-metaspace-*.csv`）

| 时点 | JM loaders / classes / Non-Class | TM loaders / classes / Non-Class |
|---|---|---|
| 基线 | 177 / 9,069 / 37.8 MB | 170 / 7,860 / 32.1 MB |
| 3 次提交+取消后 | 629 / 20,669 / 93.0 MB | 589 / 12,675 / 55.3 MB |
| **GC×2 后** | **627 / 20,677 / 93.0 MB（几乎不回落）** | **387 / 9,782 / 40.4 MB（回落约 2/3）** |

### 7.2 关键证据

- **JM 每提交一次 ≈ +150 loaders / +3.9k classes / +18 MB，全 GC 后不回落** → 真实滞留（可达，不是"没卸载"）。
- `jmap -clstats`：3 次提交后 JM 里**正好 3 个 `org.apache.flink.util.ChildFirstClassLoader`**，
  每个 2,817–2,821 类 / ~2.25 MB —— **每作业残留一个用户代码类加载器**。
- `GC.class_histogram` 里同一个 ANTLR 类出现 3 份同名条目（三个 classloader 各加载一份），互相印证。
- **开启作业归档（`jobmanager.archive.fs.dir`）无效**：3 轮后 JM 仍是 175→661（GC 后 655），与不归档一致。
- TM 的类增长**大部分可回收**（589→387），与 JM 不同：不要用同一个结论覆盖两边。

### 7.3 复现过的故障

第 6 次左右提交后 TM 直接
`java.lang.OutOfMemoryError: Metaspace … The task executor has to be shutdown`，
占位作业失败、TM 进程退出（`RestartCount=0`、`OOMKilled=false`，是 JVM 因 Metaspace 满退出）。
**因此 P3 真机验收期间把 JM/TM metaspace 临时调到 512m**（`DATAARK_LOOP_*_METASPACE_MB`），
这是**测试手段，不是修复**。

### 7.4 下一步（按序）

> **2026-12-11 补充（已写入 `docs/S1-METASPACE-ANALYSIS.md` §8）**：
> ① 穷举 `flink-dist` 的 `jobmanager.*` 配置键，**不存在**"限制保留作业"的开关；
> ② 穷举 REST 路由，**不存在** `DELETE /jobs/:jobid`；
> ③ 4 次提交后 JM 内 `ChildFirstClassLoader` 与 `ArchivedExecutionGraph` 各为 **4**，一一对应；
> ④ `unregisterJob` 唯一调用点在 `JobMaster`。
> ⇒ 可用修复只剩：应用模式/每作业独立 JM（架构变更）、升级或打补丁 Flink（引擎变更）、
> 或把该成本写进容量模型并在阈值处明确拒绝提交。前两项**需先取得明确许可**。

1. **谁持有那 3 个 `ChildFirstClassLoader`**：`jcmd 1 GC.heap_dump` + 引用链分析（MAT 或
   `jhsdb jmap --heap`）；已排除"归档没开"这一条。
2. 对照：普通 CDC vs ETL CDC 的每轮增量（ETL 侧多一路 projection/Janino，但本轮 plain CDC 已 +18MB/轮，
   说明**与 ETL 无关**，先按普通 CDC 修）。
3. 平台侧可行方向：作业终态后触发 Flink 侧作业清理（REST `DELETE /jobs/{id}` 在 1.20 返回 404，
   需改用可用手段）；或升级/调整 Flink 版本行为。**禁止**用"调大 Metaspace / 定期重启"收尾。

---

## 7.5 P4 进度（核对口径扩展）

设计与范围：`docs/ETL-P4-DESIGN.md`。

| 项 | 状态 |
|---|---|
| 期望值渲染：计算列参与核对（源库按同一份 AST 快照算） | **已实现 + 真机验证**（`EtlBackfillRenderer.renderComputedTexts` + `ScanRequest.expressions` + `JdbcReconcileRowSource.buildSql`；`tests/etl-p4-reconcile/driver.py` 11/11） |
| 源侧谓词并入 filter（`(分片) AND (filter)`，两侧加括号） | **已实现**（`ReconcileService.sourcePredicate`） |
| 计算列允许比对、禁止用作组合键 | **已实现**（`create` 校验） |
| 金样：非 ETL 任务核对 SQL 逐字符不变 | **已测**（`JdbcReconcileRowSourceTest`） |
| 报告记录 `etlRulesVersion` + 快照 checksum + 口径是否已变更 | **已实现**（`TaskService.etlProvenance`；视图 4 字段；前端"口径已变更"标签；单测 2 例 + 前端用例 1 例） |
| 行数计 filter | **已覆盖**（源侧扫描谓词已并入 filter，而 `sourceRows` 取的就是源侧扫描键数；注意它等于键数而非物理行数，主键唯一时等价） |
| settle 窗口 | **已实现（更强：默认拒绝）**：`ReconcileProperties.settleSeconds`（默认 120s，可配）；有活跃运行或最近运行结束不足 N 秒 → 创建核对 409，显式 `allowWhileWriting=true` 才放行并在结论留痕 |
| 全表残留扫描（不受分片边界限制） | **已实现 + 真机验证**：`GET /reconciliations/{id}/residual-scan`（只读）；窄范围核对的 `extraKeys=0`，残留扫描找到边界外 2 条残留 |
| 归属范围护栏（共享表删除默认禁止） | **已实现**：`TaskService.sinkTableWriters` + `RepairService.plan` 默认 409，`acknowledgeSharedTable=true` 才放行并写审计/告警日志 |
| 软删除独立口径 | **本期不实现**（平台无软删除概念，见设计 §2.6） |

**P4 真机证据（2026-12-11）**：`PYTHONUTF8=1 python3 tests/etl-p4-reconcile/driver.py`
→ **15/15 通过**：计算列参与核对 0 差异（含"只比计算列"）、实时运行中默认为 409 且提示
`allowWhileWriting`、确认后 201 且结论留痕、把目标端某行 `c_amount` 改坏后判 `DIFF_FOUND`
且样本定位到 `c_amount`、按原规则修回后重新判 `SUCCEEDED`。

**顺带修正（2026-12-11）**：`scanExtraKeys` 的源侧原先没带 ETL filter/表达式，与分片扫描口径不一致——
filter 任务上"本该被过滤掉的行"会被当成"源端仍存在"，导致残留永远修不掉。已改为复用同一套
`sourceScanRequest`（少删是安全的，但会让人以为修完了）。

**P4 下一步**：settle 窗口（需要可证伪的写入活动信号 + 迁移）→ 全表残留扫描 → 归属范围护栏，
每项都要有单测 + 真机证据。

## 7.6 P5 进度（前端零代码配置）

| 项 | 状态 |
|---|---|
| 列三态 / 表达式构建器 / 过滤条件 / 风险提示 | **已实现**（`EtlConfigPanel.vue` + `ExpressionBuilder.vue`，既有 5 例组件测试） |
| **影响预览**（保存前看会删多少行） | **已实现 + 真机验证 9/9**：`EtlImpactService` + `POST /v1/etl/tasks/{id}/impact-preview` + 面板按钮；数字全部来自源/目标两侧只读 COUNT |
| 任务详情展示规则版本 | 已随 P4 落地（核对报告显示「ETL 规则 vN」+「口径已变更」） |
| 变更策略向导 | 未做（现有：保存时 409 + 明确文案，无向导） |

**影响预览的关键约束（实现时已写进代码与测试）**：
- 计数失败 → `estimated=false` + `risk=UNKNOWN`，**不得**显示成"没有影响"；
- 文案由服务端生成（前端不拼），避免两边口径漂移；
- 只读：不落库、不改配置、不提交作业。

## 7.7 G 门禁（生产发布）

台账：`docs/ETL-G-GATE.md`（GL1–GL14 逐项状态 + 证据 + 阻塞）。

**当前**：GL1、GL2、GL3、GL4、GL6、GL9、GL11、GL12 通过；
**GL5 未通过**（2026-12-11 实测：`partial_columns` 使 DELETE 静默失效，已加默认拒绝护栏）；
GL8/GL13 不适用（软删除未上线）；**GL7 通过**（四策略 + 高风险把关 + 混合口径标记 + 保存点结构拦截 + 行数预估 + 前端向导）；**GL10/GL14 未通过**
（GL14 已有 5 万行小规模对照：ETL 开销在噪声内、增量延迟 ~8.7s 与 ETL 无关；千万级仍等 S1）。

**部分列更新的硬限制（重要）**：`partial_columns=true` 时 Doris sink **不处理 DELETE**——
源端删除的行会永久留在目标端且无报错（全列任务开该开关同样如此，A/B 已验）。
因此平台默认拒绝开启，必须传 `partialColumnDeleteAccepted=true` 显式接受风险。

**重要发现（2026-12-11）**：故障注入查出集群**没配重启策略**，TM 挂一次作业就永久 FAILED
（`Recovery is suppressed by NoRestartBackoffTimeStrategy`）。已在 `compose.loop.yml` 补
`restart-strategy.type: fixed-delay`（生产必须在 `flink-conf` 补同样配置，否则 GL2 不成立）。
**pipeline YAML 里写 restart-strategy 无效**（只映射类型，attempts 变未知键），已加反向断言防回归。

本轮新增：
- GL1 三段合一用例 `tests/etl-g-gate/driver.py` → 真机 **14/14 PASS**
  （实时 400 行 → 同任务补数重写 → 核对 0 差异 → 后续 UPDATE/DELETE 增量仍 0 差异）；
- GL12 补齐：审计记录 `etl=true/false, rules=<版本>, computedColumns=<数量>, filter=<bool>`
  （此前只记 name/version，等于无法回答"谁给这个任务开了 ETL"）+ 2 个单测。

## 8. 下一步任务（可直接执行）

**P0（P3 收口，最高优先）**
1. 按 `tests/etl-p3-orchestration/README.md` 的表格，补 `s3`–`s8` 场景（序号 §4 的 2/3/4/5/6/7/8）。
   脚本骨架、断言工具、独立 oracle 已在 `driver.py`，新增场景照 `s2` 的写法加即可。
2. 场景跑完把结果写回 §3.3 与本文件顶部状态；**未跑完不得把 P3 标成通过**。

**P1（S1）**
3. 按 §7.4 做 heap dump 引用链分析；期间继续用小预算（每轮 ≤5 次提交）+ 监控补充证据。

**P2（工程门禁）**
4. `tests/ci/check-spring-constructors.sh` + `FullContextStartupTest` 已就位，纳入每次后端回归。

**不要做**：不提前实现 P4/P5/P6；不改已冻结决策（AST 唯一真源、双渲染、Filter 只引用源列、
永不自动 TRUNCATE、Savepoint 跨 transform 禁止）；不把测试环境的 metaspace 调整当修复。

---

## 9. 本轮新增/修改文件（未提交）

新增：
- `tests/etl-p3-orchestration/{driver.py,README.md}` —— P3 真机验收（s1/s2 已通过）
- `tests/etl-s1-metaspace/run.sh` —— S1 受控测量（提交/取消 N 轮 + jcmd 采样 + 重启分段）
- `tests/etl-p2-engine/s1-metaspace-watch.sh` —— 只读 REST 采样（CSV，重启自动分段）
- `tests/ci/check-spring-constructors.sh` —— 多构造器必须 @Autowired 的门禁
- `deploy/docker/flink-jcmd/Dockerfile` —— 测试专用 JDK 版 Flink 镜像
- `docs/S1-METASPACE-ANALYSIS.md` —— S1 离线分析（假设表 + 证伪方法）
- 单测：`SqlTypeMapperTest`、`CdcClasspathL4ValidatorEnvTest`、`RedundantTransformPruningTest`、
  `TaskSpecDocumentJsonTest`、`FullContextStartupTest`、`ReconcileValueSemanticsTest`、
  `ReconcileTimeSemanticsTest`

修改：
- `TaskRunService`（`isPureIdentityProjection` + 提交期 ETL 生效日志）
- `SqlTypeMapper`（decimalv3）、`EtlConfigValidator`（列存在但类型不支持时的文案）
- `CdcClasspathL4Validator`（Flink 目录回退 `DATAARK_ENGINE_FLINK_HOME` → `FLINK_HOME`）
- `ValueNormalizer`（Timestamp 亚毫秒、Float）
- `deploy/compose/compose.loop.yml`（ETL 开关透传、JM/TM metaspace 可调）
- `docs/DEVELOPMENT-PROGRESS.md`（门禁表 + §4.1）

---

## 10. 关键不变量（违反即回归）

1. **AST 是唯一真源**；`expressionText` 只读预览，前端永不拼 SQL。
2. **补数不得另写转换逻辑**：只用 `ExpressionCompiler` 的 `mysqlText`。
3. **补数绑定不可变**：`sync_backfill_job_etl` 只插不改；续跑读绑定版本。
4. **四态不可折叠**：`L4_UNAVAILABLE` ≠ 通过，界面必须显示"未验证"。
5. **非 ETL 旧任务零改动**：补数 SQL 逐字符一致（金样测试）。
6. **双引擎对照比数值，不比字符串**（`5.25` vs `5.250000` 是同一值）。
7. **安全护栏在服务端**：创建/提交/恢复/重试入口都要过，前端隐藏不算控制。
8. **多构造器必须 `@Autowired`**：已三次因 Spring 选不中构造器出问题（`TaskSpecAssembler`、
   `BackfillService`，本轮又一次）。门禁脚本 + 全上下文测试已就位。
9. **"全列直通省略 projection"只允许纯列直通**：带计算列或 filter 一律保留
   （否则计算列恒 NULL、filter 失效，平台无报错）。

---

## 11. 文件地图（改哪里）

| 改什么 | 去哪 |
|---|---|
| 表达式语义/渲染 | `backend/dataark-engine/src/main/java/com/dataark/engine/etl/` |
| YAML 输出 | `engine/pipeline/FlinkCdcYamlGenerator.java`、`pipeline/TransformRenderer.java` |
| 提交链路/裁剪/时区 | `backend/dataark-server/.../task/run/TaskRunService.java`、`task/engine/CliCdcEngineClient.java` |
| 实时校验/开关/接口 | `backend/dataark-server/.../task/etl/` |
| 补数 | `backend/dataark-server/.../backfill/` |
| 编排（停→补→恢复） | `backend/dataark-server/.../orchestration/`（状态机 `OrchestrationService#advanceOnce`） |
| 核对器 | `backend/dataark-server/.../reconcile/`（`ValueNormalizer` 是值语义唯一入口） |
| 迁移 | `V035__backfill_job_etl.sql` |
| 前端面板 | `frontend/src/components/EtlConfigPanel.vue`、`ExpressionBuilder.vue` |
| 真机脚本 | `tests/etl-p3-orchestration/`（平台 E2E）、`tests/etl-p3-backfill/`（SQL 形状）、`tests/etl-s1-metaspace/`、`tests/etl-l4/` |
| 阶段状态 | `docs/ETL-PLAN.md` §0.0、`docs/DEVELOPMENT-PROGRESS.md` §5.1/§5.3/§7 |
