# ETL 开发交接（截至 2026-12-13 · V1.1 压缩版最终验收）

> 本文档给"接手的人"看：现在到哪一步、下一步做什么、哪里还有坑。
> 更完整的结论看 [ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)（五级分类）与
> [ETL-G-GATE](ETL-G-GATE.md)（门禁台账）。

## 1. 一句话状态

**功能类验收全部通过，时间类验收按授权延期，可进入受控试用。**

- 功能面：并行度 > 1 静默丢增量已修复（放开到 1~4）、GL5 删除语义 9 项直接通过、
  GL10 千万级（实时/补数/核对）全部通过、S2 平台内存定性并整改（存活集峰值 −73%）。
- 时间面：**14.76 小时长稳实测通过**（一致性 166/166 轮、checkpoint 1802 次零失败、容器 0 重启）；
  **24h/72h 连续运行未完成**（授权明确延期），已交付可独立执行的长稳工具 `tests/etl-soak/`。
- 未通过：GL5 #10/#11（单 TM 拓扑下 TM 失效后作业恢复，`NoResourceAvailableException`）、
  S1 共享集群长期运行（每次提交 +26~34 MiB 元空间，约 6~8 次提交必崩）。
- 生产开关：`dataark.etl.enabled` **保持 `false`**，由发布负责人确认后开启。
- 交付包：`dist/dataark-etl-0.3.0-<sha>.tar.gz`（含 BUILD-INFO.txt 与 sha256）。
- **ETL 能力边界**：当前只开放 `ROUND` / `UPPER` 两个函数与四类类型，过滤只引用源列（F1–F6 禁止项）。
  边界、根因与**后续开发计划**见 [ETL-NEXT-PLAN](ETL-NEXT-PLAN.md)。受控试用环境已开启（开启需 compose 透传，
  见 [DEPLOY-CROSS-NET](DEPLOY-CROSS-NET.md) 坑 4）；**生产仍为 false**。
- 2026-12-29 复核：自 12-13 起功能代码未变（仅 12-14 两笔部署/文档提交）；本轮只更新文档与新增计划，
  详见 [DEVELOPMENT-PROGRESS](DEVELOPMENT-PROGRESS.md) 第十九轮。

**三条最重要的运维前提（不看会踩）**：
1. **容器内存上限必须 ≥ 组件自报进程内存**（FE 给 1500m 会跑到 1497/1500；JM/TM 同理）；
2. **TM 至少 2 个**（单 TM 时 kill 它就等于集群无 slot，作业重试耗尽而失败）；
3. **共享集群必须开 checkpoint 且元空间 ≥1024m**（checkpoint 不开则并行度 > 1 静默丢增量；
   元空间 256m 时约 6~8 次作业提交就 OOM，且 **JM 与 TM 都会崩**）。

## 2. 本轮（2026-12-13）新增/更正的事实

| 事实 | 说明 |
|---|---|
| S1 影响面**扩大** | 不只 JM：TM 也会 `OutOfMemoryError: Metaspace`（GL5 跑到第 6~7 个作业时实测） |
| 保存点能力**更正为可用** | 早前"卡在 STOPPING"是 JM/TM 处于元空间崩溃边缘的表现；1024m 下生成保存点 + 从保存点恢复均通过。**但保存点目录必须平台/JM/TM 三方共享** |
| 专属集群**最小内存** | JM ≤512m 起不来（Total Flink Memory 64mb < Off-heap 128mb）；可行下限约 704m，实践取 1024m |
| 专属集群**隔离有效** | 5 轮元空间仅 +0.04 MiB、类加载 0 增长、每轮 clusters 1→0 / 进程 3→1 |
| 专属集群**记录累积** | `/api/v1/engine/clusters` 的 instances 保留 DESTROYED 记录（实测 40 条），无清理窗口 |
| SQLite 元数据 | 主库 3.00 MiB、**WAL 3.96 MiB**、`auto_vacuum=0`、freelist 1.31 MiB；审计 2148 行只增 |
| 日志轮转 | Docker `max-size=50m × max-file=5` ⇒ 单容器硬上限 250 MB，不会无限增长 |

## 2. Git 状态（执行前先 `git log` 核对）

| 项 | 值 |
|---|---|
| 分支 | `main` |
| HEAD | `bd08dda`（docs: GL10/GL14 暂缓与六级解禁条件） |
| 领先 origin | 52 个提交（**未推送**） |
| 工作树 | 干净 |

关键提交（近 8 条）：

```
bd08dda docs(plan): GL10/GL14 暂缓与六级解禁条件
39f2543 docs(s1): ADR-0062（A/C 对比）+ 发版就绪报告更新
441597d fix(gl5): 追加 sink.ignore.update-before=false；验收分两半如实记录（护栏保留）
1cf104c fix(gl5): 部分列更新的删除标记进白名单——参考场景 7/7 通过（护栏保留）
a9db800 poc(s1): 方案 A 隔离环境 POC 跑通——基线不累积
f598a62 test(p3): 长序列 + 大 batch 补数 × 删除竞争（6/6）
1e4d130 docs: 《ETL 发版就绪报告》
9cdb146 test(s1): 排除第五条方案——是"引用未断"，不是"清理太慢"
```

---

## 3. 已完成（都有真机证据）

### 3.1 功能验收（P3/P4/P5）

- **P3 四项强制验收全部通过**：编排端到端（停实时→savepoint→补数→恢复→追平→逐主键逐字段核对）、
  可靠版本列并发一致性、DELETE 与补数竞争不复活、断点续跑用原任务版本 + 原规则版本；
- **扩展验收**：无版本列拒绝并发、跨 Filter 边界、中断恢复、重启恢复、Label 幂等、
  重补数、逐主键逐字段核对、DECIMAL 数值语义（`5.25 == 5.250000` 不算差异）；
- **P3 最后一项未覆盖面已补齐**：长序列值（10¹²）+ 大 batch（5000/批）× 补数中删除竞争，**6/6**；
- **P4**：六维核对（结构/数量/键集/值/目标端残留/规则版本）+ settle + 归属范围，17 PASS；
- **P5**：影响面预览 9/9；
- **GL7**：四种存量策略 + 高风险把关 + 混合口径标记 + 保存点拦截 + 行数预估 + 前端向导，通过。

### 3.2 工程门禁

- `tests/ci/check-spring-constructors.sh`：103 个 Spring 组件 / 314 源文件，0 违规；
- `FullContextStartupTest`：全量 ApplicationContext 启动测试通过。

### 3.3 回归（GL9，五类套件全绿）

| 套件 | 结果 |
|---|---|
| 后端 | **785 例全绿**（2026-12-12 复跑，含专属集群 14 例） |
| 前端 | **313 例全绿**（vue-tsc 0 错、vite build 通过） |
| `tests/e2e`（补数+核对闭环） | **95 项断言全绿** |
| `tests/e2e-cdc`（表级映射/列改名/增量） | 全部通过 |
| `tests/e2e-browser`（含三页 35s 零轮询） | 13 条通过 |

### 3.4 S1 诊断（根因确定，非推断）

| 事实 | 数据 |
|---|---|
| 每作业残留 **6 个** `ChildFirstClassLoader` | JFR `jdk.ClassLoaderStatistics`：0→6→12→18 |
| 每加载器约 3 442 个类 | 20 652 / 6 |
| 增长在**作业运行期**（提交阶段 +0.0） | `when-loaded.py`：运行 20s +21.5 MiB |
| Full GC 不回收；重启 JM 回落 | 77.7 → 132.0，重启后 40.9 |
| **不是"清理太慢"** | 把 `blob.service.cleanup.interval` 设 30s 后空闲 150s 仍不释放 ⇒ 引用未断 |

**已排除的五条便宜方案**：`parent-first`、升级 Flink（无修复证据）、驱动 jar 进集群 lib、
等库缓存 TTL、缩短 `blob.service.cleanup.interval`。

### 3.5 S1 方案 A 的 POC（`ADR-0062`）

| 作业 | 集群就绪 | 提交→RUNNING | 销毁 | 基线 Metaspace | JM RSS |
|---|---|---|---|---|---|
| 1 | 9.5s | 9.5s | 0.6s | 43.8 | 526M |
| 2 | 9.2s | 8.4s | 0.6s | 43.8 | 527M |
| 3 | 9.4s | 8.5s | 0.5s | 43.7 | 530M |

**基线极差 0.1 MiB ⇒ 残留不跨作业累积。** 场景：TM kill 后恢复、取消重建基线回落、
stop+savepoint 正常、并发 2 套互不影响。**HA 未验证**（需 ZK/k8s，本栈没有）。

---

### 3.6 S1 方案 A 产品化（2026-12-12，真机 15/15）

- 代码：`backend/.../engine/cluster/*`（执行模式、进程型创建器、台账 V037、容量准入、回收、启动收敛）；
- API：`GET /api/v1/engine/clusters`、`POST /api/v1/engine/clusters/{id}/destroy`（ADMIN）；
- 开关：`dataark.engine.dedicated.enabled`（默认 **false**，与生产一致）；
  loop 栈用 `DATAARK_LOOP_DEDICATED_ENABLED=true bash deploy/scripts/loop-stack.sh up`；
- 验证：`PYTHONUTF8=1 python3 tests/etl-s1-cluster/e2e.py`（创建/提交/写入/取消/销毁/重启识别/孤儿清理 15/15）；
- 已知边界：本形态平台重启会带走专属集群 ⇒ 只能识别 LOST + 清理 + 重新提交，
  **不能接管**；HA、CPU 硬限制、前端界面、跨集群 savepoint 恢复都**未做/未验证**。

### 3.7 ⛔ 并行度 > 1 丢增量：边界已钉死，临时护栏已上线（根因仍未定位）

- **规则（5 组单变量实测，`tests/etl-g-gate/parallelism-matrix.py`）**：
  与表数量无关，**只要并行度 > 1**，首轮快照能写入、之后增量一条不到（静默丢数据）。

  | 组 | 表数 | 并行度 | 快照 | 增量 |
  |---|---|---|---|---|
  | A | 1 | 1 | ok | ok |
  | B | 1 | 2 | ok | 丢失 |
  | C | 2 | 1 | ok | ok |
  | D | 2 | 2 | ok | 丢失 |
  | E | 2 | 3 | ok | 丢失 |

- **文档已更正**：`docs/SIZING-onepage.md` 原来建议"并行度 ≥ 表数量"，正好把人引向故障配置；
  当时改为"并行度只允许 1"；2026-12-13 根因（缺作业级 checkpoint）修复后，
  已改为"并行度 1~4 已验证"，并附上面这张表。
- **临时护栏（已真机验收 6/6，`tests/etl-s1-cluster/parallelism-guard.py`）**：
  - 保存时拒绝（400）：文案说明"快照能写、之后不再同步、平台仍显示运行中"；
  - 提交时拒绝（409）：覆盖**改造前就存在的历史任务**（用"先放宽阈值建任务、再恢复 1"复现）；
  - 并行度 1 不受影响（增量仍正常）；阈值 `dataark.engine.max-sync-parallelism`（默认 1，0=不限制）。
- **根因已定位（未修复）**：TM 日志显示——并行度 1 时快照读完会继续
  `adds split MySqlBinlogSplit{binlog-split}`（binlog 阶段启动）；
  并行度 2 时快照读完就**停在原地，没有任何 `MySqlBinlogSplit` 被分配**。
  ⇒ 是 Flink CDC 内部 enumerator 在并行度 > 1 时不下发 binlog split，不是平台配置能改的。
  可选路线（保持护栏 / 找"只压 source 并行度"的配置 / 升级 CDC 需单独立项）见 G-GATE。

### 3.7b 长稳采样的判读口径

`D:/tmp/soak/samples.jsonl`（Windows 路径）里**干净起点是 2026-12-12 16:38:47**（之前的几条是采样器自测）。
判读要点：① 一致性列必须全 OK（已带 90s 收敛窗口，假告警已排除）；
② 共享集群没有定期 checkpoint，`checkpointsCompleted` 恒 0 **不是**故障；
③ 内存看**趋势是否收敛**——注意 TM2 在最初 11 分钟涨了 61 MiB，属"待观察"，
只有 24h 曲线才能区分堆扩张与泄漏。

### 3.8 环境状态（2026-12-12 15:55 起）

Docker Engine（WSL2 `docker-desktop` 发行版）**已停止**，`docker` 命令报
`failed to connect to the docker API ... dockerDesktopLinuxEngine`，loop 栈全部不可用。
本机未找到 Docker Desktop 图形程序（Program Files 下无），仅 WSL 发行版；`wsl -d docker-desktop`
启动后仍为 Stopped。⇒ **真机验证类工作必须等 Docker Desktop 重新启动后再继续**；
代码/文档/单测类工作不受影响（mvn 与 vitest 不需要 Docker）。

## 4. 未完成 / 待决策（截至 2026-12-29）

> 状态口径以 [ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)（五级分类）为准。
> 12-12 以前的条目（GL5 根因分析等）仍可在 [DEVELOPMENT-PROGRESS](DEVELOPMENT-PROGRESS.md) 与
> [ETL-G-GATE](ETL-G-GATE.md) 检索。**后续开发计划见 [ETL-NEXT-PLAN](ETL-NEXT-PLAN.md)。**

### 4.1 生产开关（仍未到开启条件）

- `dataark.etl.enabled` **生产必须保持 `false`**；受控试用可按环境开启。
  开启需**同时**确认 `.env` 与 compose 透传（`DATAARK_ETL_ENABLED` / `DATAARK_ETL_L4_MODE`），
  见 [DEPLOY-CROSS-NET](DEPLOY-CROSS-NET.md) 坑 4。
- 达到"正式生产发布"仍缺：① 24h/72h 连续长稳（已延期，工具 `tests/etl-soak/`）；
  ② S1 长期处置落地（默认走专属集群或定期重启）；③ GL5 #10/#11 在 ≥2 TM 拓扑下复验；
  ④ HA 与生产容量验证。

### 4.2 GL5（10/12，2 项未通过）

- 9 项删除语义直接通过（含保存点恢复后删除）；#8 判据竞态（先停实时再补数、2s 后删源行）
  应改为"先删再补"的确定性顺序。
- **#10/#11 未通过**：单 TM 拓扑下 kill 唯一 TM ⇒ slot 归零 ⇒ `NoResourceAvailableException`，
  作业 10×10s 重试耗尽而 FAILED。**生产须 ≥2 TM**，并在多 TM 下复验。

### 4.3 S1（共享集群元空间残留）

- 共享集群：每轮提交 **+26~34 MiB**（JM 与 TM 各一份），约 6~8 次提交 OOM；**缺陷未修复**。
- 独立集群（ADR-0062）：5 轮 **+0.04 MiB**、类加载 0 增长、`clusters 1→0`、`procs 3→1` ——
  隔离与回收已验证。
- 建议：默认/长周期任务走专属集群；共享集群需 ≥1024m 元空间 + 定期重启 + 提交次数配额。
- 遗留：`/api/v1/engine/clusters` 的 `instances` 累积 DESTROYED 记录（实测 40 条）无清理窗口。

### 4.4 后续开发

见 [ETL-NEXT-PLAN](ETL-NEXT-PLAN.md)：批次 R（可靠性收尾）、A/B/C/D（表达式与类型扩展）、
E（多表/高级，需单独立项）、F（产品化）。

---

## 5. 测试命令与最新结果（本机 Windows，2026-12-13 最终构建：后端 810 / 前端 319）

```bash
# 后端（810 例，2026-12-13 最终构建全绿）
cd backend && export JAVA_HOME=C:/Users/WYH/scoop/apps/temurin21-jdk/current
"D:/workspace/apache-maven-3.8.8/bin/mvn.cmd" -o -B -pl dataark-server -am test \
  -Dmaven.repo.local=D:/opt/maven-repository

# 前端（319 例，2026-12-13 最终构建全绿）
cd frontend && "C:/Users/WYH/AppData/Roaming/nvm/v22.22.2/node.exe" node_modules/vitest/vitest.mjs run

# Spring 构造器门禁
bash tests/ci/check-spring-constructors.sh

# S1 专属集群：单元（服务层）+ 真机（生命周期）
"D:/workspace/apache-maven-3.8.8/bin/mvn.cmd" -o -B -pl dataark-server -am test \
  -Dmaven.repo.local=D:/opt/maven-repository \
  -Dtest='ProcessClusterProvisionerTest,DedicatedClusterServiceTest' \
  -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false
PYTHONUTF8=1 python3 tests/etl-s1-cluster/e2e.py         # 生命周期 15/15（需 loop 栈带 DEDICATED_ENABLED=true）
PYTHONUTF8=1 python3 tests/etl-s1-cluster/capacity.py    # 容量并发 9/9（需 max-clusters=2）
PYTHONUTF8=1 python3 tests/etl-s1-cluster/savepoint-restore.py  # 跨集群保存点恢复 18/18 + 3 轮生命周期
PYTHONUTF8=1 python3 tests/etl-s1-cluster/checkpoint.py --wait 30    # 定期 checkpoint 6/6（专属集群）
PYTHONUTF8=1 python3 tests/etl-s1-cluster/capacity-guard.py       # C 方案容量保护 5/5（先把余量下限调高再起栈）
PYTHONUTF8=1 python3 tests/etl-s1-cluster/parallelism-guard.py    # 并行度护栏 6/6（保存 400 / 历史任务提交 409）
PYTHONUTF8=1 python3 tests/etl-s1-cluster/soak.py --hours 26 --interval 300   # 24h 长稳采样（可续跑）
PYTHONUTF8=1 python3 tests/etl-s1-cluster/soak.py --report                    # 汇总已采样点
PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-shared-legacy.py      # GL5 专项 A/B（存量任务 + 共享表）
PYTHONUTF8=1 python3 tests/etl-g-gate/concurrency.py            # 多任务并发(≥3) + 单任务失败隔离
PYTHONUTF8=1 python3 tests/etl-g-gate/scale.py --rows 200000     # 第 4 级小规模压测
PYTHONUTF8=1 python3 tests/etl-g-gate/gl5-matrix.py             # GL5 回归矩阵（2026-12-13 最终构建 10/12）
PYTHONUTF8=1 python3 tests/etl-g-gate/s2-closure.py --task <taskId>   # S2 收口 5 条件
bash tests/etl-soak/soak-ctl.sh start --hours 24                 # 可独立运行的长稳（start/status/stop/report）
```

单测只跑指定类时必加：`-DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false`。
**要跑可执行 jar 必须 `mvn clean package`**（不是 `compile`）。

> 注：并行度护栏已按已验证范围**放开到 1~4**（2026-12-13）；`parallelism-guard.py` 的 6/6
> 是护栏收紧时期的旧证据，保留作历史。长稳现用 `tests/etl-soak/`（可脱离 Agent 运行）。

---

## 6. 本机隔离栈（不是远端机器）

```bash
DATAARK_ETL_ENABLED=true DATAARK_LOOP_SLOTS=2 DATAARK_LOOP_SLOTS_PER_TM=2 \
DATAARK_LOOP_TM_MEM_MB=3072 DATAARK_LOOP_MIN_FREE_MEMORY_MB=256 \
DATAARK_LOOP_FLINK_IMAGE=dataark/flink-jcmd:1.20.1 \
DATAARK_LOOP_JM_METASPACE_MB=640 DATAARK_LOOP_TM_METASPACE_MB=640 \
bash deploy/scripts/loop-stack.sh up     # 停止用 down
```

| 组件 | 容器 | 端口 |
|---|---|---|
| 平台 | `dataark-loop-dataark-server-1` | 8081 |
| Flink JM | `dataark-loop-flink-jm-1` | 18081 |
| MySQL | `dataark-loop-mysql-1` | 13306 |
| Doris FE | `dataark-loop-doris-fe-1` | 9030 / 8030 |

- 状态目录 `.loop/`（gitignored）；管理员密码 `.loop/data/initial-admin-password.txt`；
  密钥 `.loop/secrets.env`（`DATAARK_LOOP_MYSQL_PASSWORD`、`..._MYSQL_APP_PASSWORD`、`..._DORIS_PASSWORD`）。
- **metaspace 调大只是为了跑得下去，不是 S1 的修复**。
- 真机脚本几乎都支持 `prefix` 清理；跨脚本共用 `p3_verify` 库，冲突时先清理旧任务。

---

## 7. 本机环境坑（省时间用）

| 现象 | 原因 / 处理 |
|---|---|
| 提交后队列/容量异常 | 可能是 S1 把 TM 打挂了：先看 `/overview` 的 `slotsTotal`，为 0 就重启栈 |
| `docker run requires at least 1 argument` | 脚本被写成 CRLF（`\` + CR 破坏续行）。仓库已加 `.gitattributes` 强制脚本 LF |
| Docker Desktop 上容器连宿主服务 | `127.0.0.1` 指容器自己；用 `host.docker.internal` 或宿主 LAN IP |
| Doris Stream Load 报 `no 100-continue header` | 必须带 `-H 'expect: 100-continue'` |
| Stream Load 307 到 BE 内网地址 | 客户端要 `--location-trusted`；或让调用方与 BE 同网络 |
| 往 sequence 表做普通 SQL INSERT | 被拒：`has sequence column, need to specify the sequence column`，改用 Stream Load |
| 陈述式 `wait_rows_converge` 一直不收敛 | 它比对 `p3_orders` 的固定列；用自己的表时不要用，或任务必须配 `etl_default()` |
| 前端 dev server 起不来 | PATH 需 **node ≥ 18** + pnpm（本机 PATH 的 node 太旧，vite 报 `Unexpected token '??='`） |
| 平台登录接口字段 | 返回 token 在 `data.token`（不是 `accessToken`） |

---

## 8. 与 S1 相关的两条"只看数字会误判"的教训

1. **`jcmd GC.class_histogram | grep` 数类加载器不可靠**：据此曾得出"加载器没累积"的**错误结论**，
   后来用 JFR `jdk.ClassLoaderStatistics` 才发现同一时刻有 16 个。**数字段结论先确认方法可信。**
2. **测 Metaspace 要驻留**：类是在 RUNNING 之后约 20 秒才成批加载的，刚 RUNNING 就测会得到
   "+0.0"，看着像没泄漏。

---

## 9. 新会话建议的第一步

1. 读本文件 + [ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)（3 分钟）；
2. `git log --oneline -5` 与 `git status` 核对 HEAD／工作树；
3. 跑一次后端 771 + 前端 313 确认基座是绿的；
4. 按 §4.1 的"下一步"继续 GL5 的差异定位（这是唯一能做、且不需要新授权的技术硬项）。

**不要**：重新讨论已冻结的方案（S1 走 A 还是 C 已定：A 做 POC、C 长期护栏）；
**不要**：自行扩大压测规模；**不要**：解除 GL5 护栏或改动生产开关。
