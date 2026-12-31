# DataArk 正式发布验证流程（可执行版）

- 状态：生效（2026-12-30）
- 范围：ETL（CDC 任务中的计算列 / 行过滤 / 补数 / 核对）正式发布前的候选验证
- 入口：`tests/release/verify.py`
- 判定规则：`tests/release/gates.json`；报告逻辑：`tests/release/report.py`
- 前置口径：[ETL 发版就绪报告](ETL-RELEASE-READINESS.md)、[ETL 门禁台账](ETL-G-GATE.md)

> 这套流程解决的是“当前开发环境里能真正跑出哪些证据”。它**不把**短时测试折算成
> 24h/72h 长稳，也**不假装**本地参考栈就是生产环境；这两类证据的缺口由发布负责人
> 在 `waiver.json` 中显式签核，报告会把风险逐条列出。

## 1. 结论口径

| 结论 | 含义 | 是否等于可以上线 |
|---|---|---|
| `READY_FOR_RELEASE_SIGNOFF` | 干净候选、静态门禁、真实 ETL 功能、20 轮专属集群生命周期全部通过；长稳达到 72h 或已签核；生产环境缺口已签核 | **否**，这是“可以提交发布签核”，仍需发布动作与发布后冒烟 |
| `NOT_READY` | 有步骤缺失/失败/阻塞、工作区不干净、长稳不足且未签核、签核无效 | 否 |

阶段：

| 阶段 | 需要 Docker | 本机参考栈 | 主要证明 | 大致耗时 |
|---|---|---|---|---|
| `static` | 否 | — | 候选可构建、单测/集成测试、前端门禁、CI 门禁、交付包 | 5–15 分钟 |
| `functional` | 是 | 共享集群，2 TM（每 TM 2 slot），JM/TM Metaspace 均为 1024m，ETL=true | 真实 MySQL → Flink CDC 3.7 → Doris 的 ETL 功能、故障恢复、GL5 删除矩阵 | 30–60 分钟 |
| `reliability` | 是 | 专属集群开启，2 TM，最多 4 套独立集群 | S1 隔离方案 E2E、20 轮生命周期与资源回收 | 30–90 分钟 |
| `soak`（单独执行） | 是 | 专属集群开启，2 TM | 有界长稳抽检；默认 2h，**不满足** 72h 门禁 | 按小时计 |

`reliability` 里的 20 轮生命周期是“轮次级”证据，响应快、可重复；它不能替代
24h/72h 墙钟时间的连续运行证据。两者在报告中分开呈现。

## 2. 前置条件

1. **Windows**：Git Bash（`C:\Program Files\Git\bin\bash.exe`）、Docker Desktop
   （Linux 容器引擎必须运行）、Python 3.11、Node ≥ 20.19、pnpm、JDK 21、Maven。
2. 本机先有一次本地全栈数据：`.loop/secrets.env` 由 `deploy/scripts/loop-stack.sh` 生成；
   它含本地口令，已被 `.gitignore` 忽略，**不要提交或外传**。
3. 参考栈需要足够内存：建议至少 16 GiB。共享阶段是 2 × 4096m TaskManager +
   Doris/MySQL/平台；专属阶段每套集群 JM 1024m + TM 1024m，最多 4 套。
   **共享集群的 JobManager 和 TaskManager Metaspace 都必须 ≥1024m**（默认 256m 会在
   约 6–8 次提交后 `OutOfMemoryError: Metaspace`；编排器已显式设为 1024m，并开启
   128m 的 JM 余量安全网）。专属集群是每作业新建 JM/TM，使用 256m Metaspace +
   1024m 进程内存；不要把专属 TM 的 Metaspace 调到 512m，否则可用 Flink 内存会被
   挤到 320m 以下而启动失败。
4. 不需要生产库、不需要生产账号。所有真机测试只使用隔离库（`p3_verify`、`t09_sql`、
   `s1life_*` 等）和本地容器。
5. 正式候选必须是**干净提交**：先提交/清理工作区，再用同一提交跑完整流程。
   工作区脏时脚本会照常跑可跑的阶段，但报告一定判 `NOT_READY`。

常见环境变量（都有自动探测，通常不用手填）：

| 变量 | 用途 |
|---|---|
| `DATAARK_JAVA_HOME` / `DATAARK_MVN` | JDK 21 / Maven 路径 |
| `DATAARK_MAVEN_REPO` / `DATAARK_MVN_OFFLINE` | 本地 Maven 仓库；设为 `0` 可改为在线解析 |
| `DATAARK_NODE` / `DATAARK_PNPM` / `DATAARK_BASH` | 工具路径（Windows 默认优先 Git Bash） |
| `DATAARK_DOCKER` | docker 可执行文件路径 |
| `DATAARK_LOOP_SERVER_PORT` / `DATAARK_LOOP_FLINK_PORT` | 参考栈端口（默认 8081 / 18081） |

## 3. 推荐执行序列

在仓库根目录执行（Windows 用 PowerShell 或 Git Bash 均可，脚本内部自行找 Git Bash）：

```bash
# 1) 一条命令跑完构建 + 真实功能 + 可靠性，自动生成报告
PYTHONUTF8=1 python tests/release/verify.py all

# 查看当前 run 的报告
cat .loop/release/CURRENT
cat .loop/release/<run-id>/report.md
```

`all` 的规则：`static` 没有全绿就不启动真实环境（避免拿失败的构建浪费长时间测试）；
`functional` 没有全绿就不启动 `reliability`；仍会生成报告说明缺什么。
`all` **不包含** `soak`，长稳验收需要按 3.1 单独执行并追加到同一个 run。
分阶段命令的退出码只代表该阶段是否全绿；是否达到发布签核条件一律以 `report.md/json` 为准。

也可以分阶段跑，便于排查；每个阶段都要复用同一个 `--run-id`，且候选提交不能变：

```bash
PYTHONUTF8=1 python tests/release/verify.py static
PYTHONUTF8=1 python tests/release/verify.py functional --run-id <run-id>
PYTHONUTF8=1 python tests/release/verify.py reliability --run-id <run-id>
PYTHONUTF8=1 python tests/release/verify.py report --run-id <run-id>
```

### 3.1 长稳

```bash
# 2 小时有界抽检（默认；用于补充观察，不会满足 72h 门禁）
PYTHONUTF8=1 python tests/release/verify.py soak --hours 2 --interval 300 --wait

# 如果发布窗口允许，跑完整 72h（注意：这是真实墙钟时间，不是加速测试）
PYTHONUTF8=1 python tests/release/verify.py soak --hours 72 --interval 300 --wait --run-id <run-id>
```

`soak` 使用 `tests/etl-soak/soak-ctl.sh`，会创建 3 个 `soak-*` 任务并持续写入、核对；
采样结果写入 `.loop/soak/`，结束时会复制为当前 release run 的 `soak-report.json`。
不传 `--wait` 时采样在后台运行；期间可以继续做别的事。采样结束后执行下面的命令
把已有结果收进同一个 run（不会重新启动采样）：

```bash
PYTHONUTF8=1 python tests/release/verify.py soak --collect --run-id <run-id>
```

当前 `gates.json` 的 `soak.requiredContinuousHours` 是 **72**。报告会读取
`effectiveContinuousHours`，所以 2h 只会显示“2h”，不会显示成通过 72h 门禁。

### 3.2 发布签核（waiver）

复制模板到当前 run，填完后让报告校验：

```bash
cp tests/release/waiver.template.json .loop/release/<run-id>/waiver.json
# 编辑 waiver.json：owner / role / approvedAt / reviewBy / reason /
#                   covers / missingEvidence / residualRisks / compensatingControls
PYTHONUTF8=1 python tests/release/verify.py report --run-id <run-id>
```

签核规则（`tests/release/report.py`）：

- `owner`、`role`、`approvedAt`、`reviewBy`、`scope`、`reason` 不能为空，不能仍是 `<占位符>`；
- `missingEvidence`、`residualRisks`、`compensatingControls` 必须是非空数组；
- `covers` 必须包含 `production-env`；长稳不足 72h 时必须同时包含 `soak`；
- `approvedAt` / `reviewBy` 必须是 `YYYY-MM-DD`，且 `reviewBy` 不早于 `approvedAt`；
- 签核只能覆盖“长稳/生产环境”这类无法在本地参考栈取得的证据，**不能**覆盖
  失败的自动化步骤、缺失步骤、脏工作区或构建失败。

## 4. 每一步到底跑什么

| 步骤 ID | 真实命令/套件 | 证明什么 | 不证明什么 |
|---|---|---|---|
| `static.release_self_test` | `python -m unittest discover -s tests/release -p "test_*.py"` | 发布判定逻辑与生命周期证据校验可回归 | 业务功能 |
| `static.backend_verify` | `mvn -o -B -f backend/pom.xml clean verify` | 全部后端测试 + 打包 | 真实 Flink/Doris 数据链路 |
| `static.frontend_typecheck/test/build` | `pnpm typecheck / test / build` | 前端类型、单测、可构建 | 浏览器真机交互 |
| `static.spring_constructors`、`static.ui_guardrails` | `tests/ci/*.sh` | Spring 构造器与 UI 规范门禁 | 业务语义 |
| `static.package` | `deploy/scripts/package.sh` | 候选 JAR/前端/文档可打成交付包 | 生产部署 |
| `functional.stack_shared` | `deploy/scripts/loop-stack.sh up --slots 4 --per-tm 2 --tm-mem 4096`（JM/TM Metaspace 1024m） | 真实 MySQL + Flink CDC + Doris + 平台就绪 | 生产拓扑 |
| `functional.etl_gl1` | `tests/etl-g-gate/driver.py gl1` | 实时 = 补数 = 核对 0 差异（计算列） | 行过滤三路口径 |
| `functional.etl_gl2` | 同脚本 `gl2` | TM kill + 断网恢复后逐键一致（2 TM 参考栈） | 真实生产故障域 |
| `functional.etl_gl5` | 同脚本 `gl5` | 部分列 × sequence × DELETE | 全部组合矩阵 |
| `functional.gl5_matrix` | `tests/etl-g-gate/gl5-matrix.py` | 12 项删除/部分列/恢复矩阵 | 千万级规模 |
| `functional.etl_sql_e2e` | `tests/e2e-sql/run.sh`（隔离平台 + 候选 JAR） | 受限 SQL 模式 ETL 的快照/增量/补数/保存点恢复/核对 | 生产集群 |
| `reliability.s1_e2e` | `tests/etl-s1-cluster/e2e.py` | 专属集群创建、提交、写入、取消、销毁、重启识别、孤儿清理 | 真实生产 HA |
| `reliability.s1_lifecycle20` | `tests/etl-s1-cluster/lifecycle-20.py --mode dedicated --rounds 20` | 20 轮专属集群生命周期：每轮等待快照写入、优雅停止（保存点）成功、集群/进程回收；失败或超时轮次不能通过 | 72h 连续运行 |
| `soak` | `tests/etl-soak/soak-ctl.sh` + `soak-sample.py` | 持续写入下的一致性、作业状态、checkpoint、资源趋势 | 生产容量/HA |

`reliability.s1_lifecycle20` 的 JSON 证据必须满足：`skipped=false`、`perRound` 长度 20、
每轮无 `error` 且 `orphan_ok=true`。这一步不使用“进程退出码为 0”这个弱条件。

## 5. 长时与生产环境难做的处置

### 5.1 长稳

现实可行的替代不是“把 2h 说成 72h”，而是：

1. 20 轮专属集群生命周期覆盖**反复提交/回收**这一高信号风险（S1 的根因场景）；
2. 可选的 2h 有界 soak 覆盖持续写入/一致性/checkpoint 趋势；
3. 如果发布仍要求 24h/72h，使用 `soak --hours 72` 在发布窗口内真正跑；否则由发布
   负责人在 `waiver.json` 明确接受“未完成 72h”的剩余风险，并写明复核日期。

### 5.2 真实生产环境

本机只能提供**生产形态的参考栈**（2 TM、1024m Metaspace、独立集群、真实 MySQL/Doris/Flink），
不能替代真实生产的容量、网络、HA、权限与数据规模。推荐把发布验收拆成两段：

1. **发布前**：本流程给出候选的构建/功能/可靠性证据（`target=local-reference-stack`）；
2. **发布后**：运维在真实环境执行只读冒烟和首批任务观察：

```bash
bash tests/smoke/health-smoke.sh https://<your-production-base-url>
```

   发布后必须逐项确认：
   - 健康检查输出里的 `commit` 与候选提交一致，`version` 是预期版本；
   - 平台 `/api/v1/engine/capacity` 显示 `slotsTotal > 0`，Flink 有 ≥2 个 TaskManager 注册；
   - 生产配置按台账确认：checkpoint 开启（30s / EXACTLY_ONCE / 保留 3）、
     checkpoint-storage 与保存点目录跨重启可用、容器内存上限 ≥ 组件自报进程内存；
   - 在隔离/非生产库上建一个 ETL 金丝雀任务（含一个计算列和一个过滤条件），确认
     快照、增量、删除与核对 0 差异，再观察至少一个巡检窗口的作业状态和 checkpoint；
   - 首日人工巡检：无额外 RESTARTING、Metaspace/metadata 无持续增长、无权限报错。

   并在 `waiver.json` 中把“真实生产环境容量/HA 未在发布前验证”列为残余风险，写明
   发布后巡检窗口、回滚条件与责任人。发布后冒烟失败应按回滚手册处理。

## 6. 报告与证据

每次 run 保存在 `.loop/release/<run-id>/`（git 忽略）：

```
manifest.json          候选提交/脏状态/工具链/产物 SHA-256，无口令
steps.jsonl            每步的 PASS/FAIL/BLOCKED、耗时、退出码、日志路径
logs/                  每个步骤完整输出
evidence/              生命周期等结构化证据
soak-report.json       长稳报告（如果跑了 soak）
waiver.json            发布负责人签核（人工填写）
report.md / report.json 最终判定与阻断项
```

报告不会读取/写入生产数据；日志由现有测试脚本产生，不应包含口令。如果把日志交付
给外部，仍应先做敏感信息检查。

## 7. 故障与重跑

- **Docker 未启动**：`functional/reliability/soak.preflight` 记 `BLOCKED`，报告不会
  把其余步骤写成通过。启动 Docker Desktop 后重跑同一阶段即可（同 run、同候选提交）。
- **候选变化**：同一 run 内检测到 git HEAD 或脏状态变化会阻塞；请为新提交创建新 run，
  不要混用证据。
- **工作区不干净**：只影响 `static` 之后的正式判定（报告始终显示脏）；提交后重跑。
- **内存/磁盘不足**：参考栈默认 2 × 4 GiB TM 加一堆容器；机器不够时先关掉别的栈，
  或调整 `tests/release/verify.py` 中 `_loop_env` 的 TM 内存/槽位（需同步记录）。
- **离线 Maven 缺依赖**：设置 `DATAARK_MVN_OFFLINE=0`，或补全 `DATAARK_MAVEN_REPO`。
- **长稳没有 `CURRENT`**：先 `bash tests/etl-soak/soak-ctl.sh status`；不要手工伪造
  `report.json`，重新跑 `soak`。

## 8. 当前边界（不要超范围引用）

- 本流程的 required 集合只覆盖 ETL 发布的核心真实链路；`tests/e2e`、`tests/e2e-cdc`、
  `tests/e2e-browser`、`tests/e2e-flink-sql`、`tests/etl-g-gate/gl10-scale.py` 等未纳入
  required，需要时另跑并另行记录，不能把本报告当作它们的通过证明。
- `gl2`、`gl5-matrix` 的故障注入运行在本地参考栈的 2 个 TaskManager 上，不等同于
  生产多节点/多可用区故障域。
- 现有 `gl2` / `gl5-matrix` 脚本的 TM 故障注入固定操作 `dataark-loop-taskmanager-1`；
  若作业被调度到 TM2，这次注入并不等价于“承载作业的 TM 失效”。报告逐步骤保留日志，
  但不会自动识别 slot 归属；发布负责人应结合日志/拓扑人工确认，不能把它当作生产 HA 证明。
- **不要为了“让 CDC 作业拿到 connector”把它们放进专属集群的 `lib`**：Flink 默认
  `classloader.parent-first-patterns.default` 含 `org.apache.flink.`，会把 connector 类
  从系统类路径抢先加载；缺少 `flink-cdc-dist` 时报 `NoClassDefFoundError: MetadataApplier`，
  把 dist 一起放入则会出现 `DorisOptions` 类身份分裂的 `ClassCastException`（2026-12-30 实测）。
  CDC/ETL 专属集群的 `lib` 只保留 Flink 自身 JAR，connector 由 CLI 随作业 user JAR 上传；
  只有需要 `FLINK_LIB_DIR` 的 Flink SQL 专属集群才把 connector 放进 `lib`。
- 20 轮生命周期检查的是集群资源回收与进程残留；它不替代 72h 连续运行，也不证明
  生产网络抖动、权限变更或数据规模下的全部行为。
- 本流程不替代安全评审、灾备演练、变更审批与上线窗口确认。
