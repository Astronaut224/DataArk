# ADR-0057 JM 重建后的作业恢复：人工一键、三级恢复源、不做自愈

- 状态：已接受（**方案定稿，尚未实施**）
- 日期：2026-12-08
- 关联：`ADR-0011-admission-and-queue.md`（准入与排队）、`ADR-0021-actor-attribution.md`（操作者归属）、
  `ADR-0026-savepoint-cross-filesystem.md`、`ADR-0028-savepoint-management.md`（保存点登记）、
  `ADR-0031-pause-backfill-resume.md`（编排里的恢复原语）、`ADR-0036-switchover-dual-run.md`（切换）；
  台账见 `docs/DEVELOPMENT-PROGRESS.md` 附录 A · B69

## 背景：问题到底卡在哪

本项目**没有启用 Flink HA**（全仓无 `high-availability` 配置）。于是 JobManager 一旦重建——
容器被 `docker compose up -d` 重建、进程 OOM、节点重启、或改配置后重新拉起——
作业的元数据（jobId、checkpoint 指针、运行态）随 JM 内存一起消失，**作业不会自己回来**。

平台侧其实已经能看到这件事：状态巡检拿到 `404` 就把 run 收敛为 `FAILED`，写一条
`TASK_RUN_LOST` 审计，消息是「作业在 Flink 中已不存在（JobManager 可能被重建，需重新提交）」。
问题在于**后半句只能靠人**：一个现场几十个任务，就是一个个人点「启动」——而且每人点之前都要
自己判断「这个任务该用哪个保存点」「哪个表还在跑」，判断错就是重复全量或丢一段增量。

本 ADR 要解决的是「怎么把这件事做对、做一次」，不是「怎么让它看起来没发生」。

## 现状取证（写方案前先确认的事实，不是推断）

| 事实 | 证据 | 对方案的意义 |
|---|---|---|
| 没有任何 Flink HA 配置 | 全仓 grep `high-availability` / `zookeeper` 无命中 | JM 重建后**必然**要外部重新提交，平台必须自己做 |
| 平台已能识别该故障 | `TaskRunService#refreshState`：404 → `TASK_RUN_LOST` + `FAILED` | 触发点现成，缺的是「批量 + 策略」 |
| 提交路径已支持带状态启动 | `CdcEngineClient#submit(Path, String savepointPath)`；`FlinkCdcCli#appendSavepoint` 拼 `-s` | 恢复不需要改引擎侧 |
| 保存点有登记表 | `sync_task_savepoint(task_id, run_id, path, status, created_at)`（V016），停止成功与巡检补回时自动登记 | 「同版本保存点」是可查的，不必靠人工翻文件 |
| **checkpoint 的 `external_path` 已在落库** | `sync_run_checkpoint.external_path`（V026）、`RunCheckpointRepository` 写入、`FlinkRestClient` 解析 `latest.completed.external_path` | 「从 checkpoint 恢复」的地基已经存在，缺的是开启保留策略与实测 |
| 准入/排队/超时/审计/唯一活跃 run 都现成 | `launchInternal` → `SlotAdmission` → `QUEUED`；`ux_sync_task_run_active` 覆盖 `QUEUED`（V005）；`drainQueue` FIFO | 恢复**不需要**另开特权通道 |
| 现存缺口：LOST 没有落库标记 | 只有审计行 + message 文案 | 恢复候选**不能**靠 message 字符串匹配（文案一改就崩），必须加结构化标记 |
| 现存缺口：恢复期能建补数 | `guardAgainstActiveBackfill` 只在实时**正在跑**时生效 | 恢复空窗期是漏洞，必须补守卫 |
| 平台容器挂了 savepoints 卷、**当时没挂** checkpoints 卷 | `deploy/compose/compose.images.yml` dataark-server volumes | 实测证明这会**直接导致 checkpoint 恢复失败**（不是"预检误报"）→ 已补挂只读卷，见「实测」一节 |

## 决策

### 1. 只做「人工一键」，不做自动自愈

批量恢复由人触发一次，平台按策略逐个拉起。**不提供默认开启的自动恢复。**

原因不是「怕麻烦」，而是一个具体的失败模式：源库权限被回收、目标表被删、表结构不兼容这类问题，
每一次自动恢复都会**立刻失败**。自动自愈在这种场景下会变成「每 30 秒重启一轮」的风暴，
把「真正的原因」淹没在几百条失败记录里——比现在的手工重提更糟。

自动化的前提是「失败是可自愈的」，而我们无法在恢复前区分这件事。所以：
**人可以一键做 30 次，机器不许替人做 30 次。**

### 2. 三级恢复源：checkpoint → 同版本保存点 → 只报告

| 优先级 | 恢复源 | 条件 |
|---|---|---|
| ① | `sync_run_checkpoint.external_path`（最近一次成功 checkpoint） | 路径非空、可达 |
| ② | `sync_task_savepoint` 中该任务 **同 `task_version`** 的最新 `ACTIVE` 保存点 | 版本一致才用——版本变了意味着映射/表可能变了，拿旧状态恢复是赌 |
| ③ | 无 | **只报告，不提交**，等人决定 |

第 ③ 档是这份 ADR 最重要的一条取舍：**没有恢复源时，平台不替人做「全量重扫」的决定。**
全量重扫的代价是「整张表再读一遍」——5M 行约 65 秒（B34-L1 实测），上亿行就是几小时，
期间该表在 Doris 一侧处于「正在重建」状态。这不是一个可以静默发生的操作。

界面必须把两条路的代价同时摆出来，让人选：「从 checkpoint/保存点恢复（秒级接上）」或
「确认全量重扫（会重读整张表，期间数据滞后）」。

### 3. 候选判定必须落库，不靠文案

新增 `sync_run_lost(run_id, task_id, from_status, lost_at)`，在**判定 LOST 的那一刻**写入，
与 `TASK_RUN_LOST` 审计同时发生。恢复候选 = 「`from_status = 'RUNNING'` 且该 run 是任务最近一次运行」。

这条要挡住两类误伤：

- **用户主动停止的任务不能被救活。** LOST 有两个产生点：巡检发现 404，和「停止时保存点失败且作业已不在」。
  后者是用户按了「停止」之后作业才消失的——把它自动拉起来，等于平台对抗操作者。
- **切换中的 run 不进候选。** 带 `switchover_id` 的 run 由切换状态机负责收尾（`ABORTED`/`FAILED`），
  混进批量恢复会与「旧作业仍在跑」的前提打架。

### 4. 执行走既有提交路径，不另开特权通道

恢复本质就是「提交一次」，因此必须复用 `launchInternal`：容量准入、`QUEUED` 排队、加密解密、
审计、唯一活跃 run 一个都不跳过。恢复不是特权操作——如果集群 slot 不够，它就该排队，
而不是插队把别人的作业挤掉。

执行形态：

- 后台**单线程**顺序推进（一次修复只有一个会话在跑），每条之间留间隔；
  提交本身有 180 秒超时，几十个任务并行会把 JM 打崩，也会把 SQLite 写锁打成热点；
- 每个任务提交前再查一次「是否已有活跃/排队 run」——运维可能刚好手工点了一个；
- 会话与明细落库，平台重启后可查、可续（单实例部署，见 B37，不需要分布式锁）。

### 5. 恢复期间禁止对该任务建补数

`guardAgainstRealtimeWrite`（补数侧）只在**存在活跃 run**（`QUEUED/SUBMITTING/RUNNING/STOPPING`）时生效。
恢复的**待确认窗口**（作业已 `FAILED`、恢复还没提交）恰好落在这个集合之外——此时建补数不会被拦，
而全量重扫与补数同时写同一张 Doris 表是明确要避免的。

所以新增的守卫只需覆盖这一段：处于「待恢复 / 恢复中」的任务，建补数直接 409 并说明原因。
一旦恢复提交出去（哪怕只是 `QUEUED`），既有守卫就接管了，不需要重复实现。

### 6. 本轮不引入 Flink HA

Flink HA（ZooKeeper + 共享 `state.checkpoints.dir`）能从根本上让作业在 JM 故障后自动恢复，
比本 ADR 的方案更省事。但它要求：多一个 ZK 组件（现场是单机 Docker，运维面 +1）、
状态目录必须是共享存储（单机 `file://` 下 HA 收益有限）。

更重要的是：**HA 覆盖不了「JM 被重建 + 卷被清」「HA 没配好的现场」「作业被外部取消」**，
而本 ADR 的方案全部覆盖。所以两者不是替代关系。业务确认为此轮不上 HA，本 ADR 记下这个决定与
重新评估的条件（见「后果」）。

### 7. 恢复 ≠ 数据一致

恢复只负责「把作业从正确的状态重新拉起来」。JM 丢失期间源库仍在变，Doris 会滞后；
无 checkpoint/保存点而走全量重扫时，该表在重扫完成前**不能对外声称已同步**。
所以：恢复完成后应提示（或自动触发，见 B30）对该表跑一次核对，用核对结论回答「现在准不准」，
而不是用「作业 RUNNING」回答。

## 被否掉的方案

| 方案 | 为什么否掉 |
|---|---|
| 默认开启自动恢复 | 见决策 1：不可自愈的失败会被无限重启，把根因埋掉。要做也只能做成「同轮巡检中 ≥N 个作业同时 404」才触发的探测式恢复，且不在本轮 |
| 靠 message 文案判断「是否 LOST」 | 文案是给人看的，会改；且无法区分「用户主动停止」。（本次实现前的事实核对就发现有两处 LOST 产生点） |
| 无恢复源时自动全量重扫 | 把几小时级的决定替人做了。大表重扫期间数据滞后、Doris 压力上升，必须由人确认 |
| 直接复用 `RunService#resume()` 做恢复 | 它对 `file://` 路径会做「平台本地是否存在」的预检；恢复走底层 `launch(...)` 可避免把预检结论写进消息。**但实测之后这条理由要更正**：真正的坑不是"预检误报"，而是提交端必须真能读到路径——已通过给平台补挂只读 checkpoints 卷解决（见「实测」） |
| 平台侧定期自动打保存点来保证「总有恢复点」 | 保存点会阻塞 checkpoint、开销大、且需要额外生命周期管理；用 checkpoint（本来就每 30s 一次）成本低得多 |
| 让 Flink 自己重提交作业（调 REST） | Flink 1.20 没有「把已消失的作业按原 YAML 重新提交」的 REST 接口；作业必须由客户端重新提交（这也是平台存在 CLI 提交路径的原因） |

## 实施设计（供开发直接用）

### 数据模型（V031）

沿用 V023/V026 的取舍理由：**不动 `sync_task_run` 的构造点**（RunRecord 有 13 处构造），
状态机外的观测/标记放独立表。

```sql
-- 判定 LOST 的那一刻写一行（与 TASK_RUN_LOST 审计同事务语义）
CREATE TABLE sync_run_lost (
    run_id      TEXT PRIMARY KEY,
    task_id     TEXT NOT NULL,
    from_status TEXT NOT NULL,          -- RUNNING / STOPPING（后者不进候选）
    lost_at     TEXT NOT NULL
);

-- 一次「一键恢复」= 一个会话
CREATE TABLE sync_recovery_job (
    id          TEXT PRIMARY KEY,
    status      TEXT NOT NULL CHECK (status IN ('RUNNING','COMPLETED','FAILED','INTERRUPTED')),
    strategy    TEXT NOT NULL,          -- CHECKPOINT_FIRST / SAVEPOINT_FIRST
    total       INTEGER NOT NULL,
    succeeded   INTEGER NOT NULL DEFAULT 0,
    failed      INTEGER NOT NULL DEFAULT 0,
    skipped     INTEGER NOT NULL DEFAULT 0,
    actor       TEXT,
    message     TEXT,
    created_at  TEXT NOT NULL,
    ended_at    TEXT
);

-- 每个候选任务一行（计划源 + 结果）
CREATE TABLE sync_recovery_item (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    job_id       TEXT NOT NULL,
    task_id      TEXT NOT NULL,
    lost_run_id  TEXT NOT NULL,
    source       TEXT NOT NULL CHECK (source IN ('CHECKPOINT','SAVEPOINT','FULL_RESTART','NONE')),
    source_path  TEXT,
    task_version INTEGER NOT NULL,
    status       TEXT NOT NULL CHECK (status IN ('PENDING','SUBMITTED','QUEUED','SKIPPED','FAILED','NEED_DECISION')),
    run_after    TEXT,
    message      TEXT
);
```

### 流程

1. `GET /api/v1/recovery/candidates`：列候选（任务、丢失时版本、当前版本、可用恢复源、建议动作）。
   版本不一致的必须显著标出（「丢失时 v3，按 v5 提交」）。
2. `POST /api/v1/recovery/jobs`：创建会话（只落库，**不提交任何作业**）——与 B04/B29 的
   「先计划、后确认」一致，避免误点。
3. `POST /api/v1/recovery/jobs/{id}/start`：后台单线程逐条提交；每条走 `launch(taskId, savepointPath, "RESUME")`。
4. 无恢复源的条目：状态 `NEED_DECISION`，**不提交**；人确认后才走
   `launch(taskId, null, "SUBMIT")`（全量重扫），并在审计里记下「已告知代价」。
5. 进度与结果落 `sync_recovery_item`，页面轮询；平台重启后会话标 `INTERRUPTED`，可继续未完成条目。
6. 审计：`RECOVERY_CREATE` / `RECOVERY_START` / `RECOVERY_ITEM_DONE` / `RECOVERY_ITEM_FAILED`，
   后台线程记 `system`（ADR-0021）。

### 前端入口

运维中心新增「作业恢复」页：候选表（任务 / 丢失时间 / 恢复源 / 版本差异 / 建议）、
策略选择（默认 checkpoint 优先）、创建 → 确认 → 进度。**不放在任务列表的批量勾选里**——
恢复是运维动作，不是日常任务管理动作。

## 验收口径

| 编号 | 口径 |
|---|---|
| AF1 | 用户主动停止（`from_status='STOPPING'`）的任务**不出现**在候选 |
| AF2 | 带 `switchover_id` 的 run 不出现在候选 |
| AF3 | 同一任务重复创建会话，只保留一个进行中的（409 或复用，且不重复提交） |
| AF4 | 10 个任务一键恢复：容量不足的进 `QUEUED`，数量与准入结果一致，最终各自收敛 |
| AF5 | 已有人手工点了启动的任务，恢复时被跳过并说明（不双提交） |
| AF6 | 无恢复源的条目为 `NEED_DECISION`，**一行都没提交**，审计可见 |
| AF7 | 恢复期间对该任务建补数返回 409 并说明「任务正在恢复」 |
| AF8 | 任务版本与丢失时不一致时，候选里必须显式标注，且不允许在无提示下静默提交 |
| AF9 | 恢复完成后的审计能回答：谁触发、每个任务用了哪个恢复源、结果如何 |
| AF10 | 平台在恢复中途重启：会话标 `INTERRUPTED`，已完成条目保留，未完成可继续且不重复提交 |
| AF11 | 单个任务失败不中断会话，其余继续 |
| AF12 | 契约：新增接口进 OpenAPI 与 `API.md`（`OpenApiContractTest` 双向校验） |

## 实测（2026-12-08，B1 已闭环）

用**部署同款镜像**（`dataark/dataark-server:0.2.9-cdc`，内置 Flink 1.20.1）起 JM+TM，
按部署的 `FLINK_PROPERTIES` 配置，提交有状态示例作业后逐项测量。**两条推断被实测否定**，
记在这里避免以后照着错的结论做设计。

| # | 测量项 | 结果 | 结论 |
|---|---|---|---|
| 1 | `latest.completed.external_path`（**未开** retention，即原部署状态） | `file:/data/dataark/checkpoints/<jid>/chk-N`，**非空** | **原推断 1 错了**：`external_path` 只要 checkpoint 落到持久目录就有值，与 retention 无关 |
| 2 | JM 崩溃重建后（`docker kill` + 重建容器，卷保留） | `/jobs/overview` 为空；卷里 checkpoint 文件**仍在** | B69 的症状与前提都成立 |
| 3 | 从 checkpoint 恢复（提交端**挂**了 checkpoints 卷） | 提交成功，`counts.restored=1` | checkpoint 恢复**真的可用** |
| 4 | 从 checkpoint 恢复（提交端**未挂**卷 = 原部署拓扑） | 失败：`FileNotFoundException: Cannot find checkpoint or savepoint file/directory` | **原推断 2 错了**：`file://` 由**提交端**读取，不是 JM 解析 |
| 5 | 未开 retention 时优雅取消作业 | checkpoint 文件**被删除** | 平台记录的路径会变成死路径 |
| 6 | 开 `RETAIN_ON_CANCELLATION` 后取消 | 文件保留 | 该开关有效（`-D` 传也可，实测） |
| 7 | `num-retained` 用 `flink run -D...` 传 | **不生效**（22 个 checkpoint 仍只留 1 个） | 必须写进集群配置（`FLINK_PROPERTIES`）；写入后确认保留 3 个 |
| 8 | 用被新 checkpoint 顶掉的旧路径恢复 | 失败（`FileNotFoundException`） | 只留 1 个时，平台记录的路径可能已失效 → 需要 `num-retained` 兜住 |

### 由实测推翻的两条原推断

1. **不是"retention 关了就没有 external_path"。** 只要 `state.checkpoints.dir` 指到持久目录，
   `external_path` 就有值。retention 管的是"作业取消后文件还在不在"，不是"路径有没有"。
2. **不是"路径由 JobManager 解析、客户端无所谓"。** `file://` 的 checkpoint 在**提交端**
   就要能读到（CLI 需要读 `_metadata` 构造 JobGraph）。所以「平台容器不挂 checkpoints 卷」
   不是"预检误报"这种表面问题，而是**功能直接失败**。

### 由此确定的两处部署改动

- `dataark-server` 挂载 `dataark-checkpoints:/data/dataark/checkpoints:ro`（只读，平台从不写 checkpoint）；
- Flink 集群配置增加 `externalized-checkpoint-retention: RETAIN_ON_CANCELLATION` 与
  `state.checkpoints.num-retained: 3`；外部 Flink 集群（不走我们的 compose）由现场的
  `DATAARK_ENGINE_CLIENT_OPTIONS` 带 retention，`num-retained` 需集群侧配置。

### 仍然未验证

- **全量重扫的真实代价**：只有 5M 行约 65 秒的证据；上亿行表的耗时、对 Doris compaction
  与查询的影响未测，界面文案目前只能定性。
- **保存点在同一拓扑下是否也要求提交端可读**：平台一直挂着 `dataark-savepoints`，
  所以历史上没暴露；未单独测"不挂卷时保存点恢复是否也失败"。

## 降级实现（B2，2026-12-08）

三级顺序在**提交前**就要判一次，而不是等 Flink 报错：

| 步骤 | 动作 | 依据 |
|---|---|---|
| 1 | 对 `file://` 的恢复源做预检（目录 + `_metadata`） | 平台现在挂了两个卷，能真查明；复用 `SavepointPaths.preflight` |
| 2 | 失效且来源是 checkpoint → 退到**同版本保存点**重试，明细 `source` 改写为 `SAVEPOINT` | 保存点与 checkpoint 是同级状态，换一个能读的比全量重扫便宜得多 |
| 3 | 保存点**也要预检**；两者都失效、或本来就没有保存点 → `NEED_DECISION` | 只剩全量重扫这一条路，**必须人确认**（决策 2）；两个都失效时不再白提交一次 |
| 4 | 分布式 scheme（hdfs/s3）→ 预检 `checked=false`，放行交给 Flink | 平台没有这些文件系统的客户端，不能凭"看不到"否决合法路径（ADR-0026 同一取舍） |
| 5 | 兜底：提交后 Flink 仍报状态文件不存在 → 记 `NEED_DECISION` 而不是 `FAILED` | 检查与提交之间文件可能被删；"状态没了"和"提交失败"是两件事，前者还有全量重扫这条路。**只认 `Cannot find checkpoint or savepoint` / `FileNotFoundException` 两种措辞**——`does not exist` 太宽，会把"源表不存在"这类真故障误藏进 NEED_DECISION |

要点：**降级不等于自动全量重扫**。第 3 步只改状态与说明，平台不替人做"重读整张表"的决定。

## 后果

- **正面**：JM 重建从「几十次手工 + 每次都要判断恢复源」变成「看一眼候选 → 点一次 → 看进度」；
  恢复用哪个状态、谁触发的、结果如何，全部可追溯；不会把用户主动停的任务救活。
- **边界**：没有 checkpoint/保存点的任务仍需人决定全量重扫；恢复完成后数据是否一致由核对回答，
  不由「RUNNING」回答。
- **重新评估 Flink HA 的条件**（满足任一即重新讨论）：
  ① JM 重建在生产每月 ≥1 次；② 现场从单机 Docker 升级为多机集群（共享存储本来就具备）；
  ③ 出现「批量恢复耗时超过业务可接受窗口」的反馈。
- **后续可接**：恢复完成后自动触发一次核对（台账 B30 的口径），把「恢复」与「证明确实追平」连起来。

## 实施状态

| 阶段 | 内容 | 状态 |
|---|---|---|
| A1 | `sync_run_lost` 标记 + 候选查询接口（只读） | **已交付 2026-12-08**（`V031`、`RunLostRepository`、`GET /api/v1/recovery/candidates`，14 例用例） |
| A2 | 恢复会话 + 后台单线程执行 + 审计 | **已交付 2026-12-08**（`V032`、`/recovery/jobs` 六个端点、`RecoveryStartup` 收敛中断会话，9 例用例） |
| A3 | 前端「作业恢复」面板 | **已交付 2026-12-08**（`运维中心 → 作业恢复`：候选表、两步式按钮、进度、确认全量重扫弹窗，9 例用例） |
| B1 | 实测 `external_path` 是否非空（决定「checkpoint 优先」是否真可用） | **已完成 2026-12-08**：`external_path` 非空、checkpoint 恢复可用；同时推翻两条推断并补了部署改动（见「实测」） |
| B2 | 三级降级 + 平台补挂 checkpoints 只读卷 | **已完成 2026-12-08**：只读卷已补挂（B1 强制要求）；路径失效自动降级已实现（预检判定 → checkpoint 退保存点 → 需人工决定） |

A1 交付时纠正了一处设计细节：保存点匹配必须对齐 **`sync_task.current_version`**（恢复按当前版本提交），
而不是丢失那条 run 的 `task_version`。用后者会让「升级后丢失」的任务拿到旧版本保存点、
按新映射恢复——这是写用例时被断言抓到的。

A2 交付时补了两点原设计没写死的细节：

1. **执行前重校版本**：会话创建到启动之间任务可能又被编辑，此时旧恢复源对应旧映射，
   该条记 `SKIPPED` 并说明「请重新生成恢复会话」，而不是硬提交。
2. **`PENDING` 状态与库级单会话约束**：ADR 草案只列了 RUNNING/COMPLETED/FAILED/INTERRUPTED，
   实现沿用「先计划、后执行」两步（与 B29 一致）而补了 `PENDING`；
   「同一时刻只有一个未结束会话」用常量表达式部分唯一索引在库层面保证。
