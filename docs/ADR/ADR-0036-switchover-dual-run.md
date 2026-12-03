# ADR-0036 配置升级「先起后停」：用双跑消除切换空窗

- 状态：已采纳（B04）
- 日期：2026-11-25
- 相关：[ADR-0013 Doris sequence 与乱序](ADR-0013-doris-sequence-and-out-of-order.md)、
  [ADR-0014 补数与实时并发写](ADR-0014-concurrent-writes.md)、
  [ADR-0027 运行状态收敛](ADR-0027-run-status-convergence.md)、
  [ADR-0031 暂停实时→补数→恢复](ADR-0031-pause-backfill-resume.md)

## 背景

平台为保证「两个作业不写同一张 Doris 表」，在数据库层用**部分唯一索引**限制
「同一任务最多一个活跃 run」（`ux_sync_task_run_active`，见 V003/V005）。
这条约束救了并发点击，也带来一个副作用：

> **升级任务配置只能「先停再起」**，切换窗口内该表停止同步。

对时效敏感的表（订单、库存、账务）这个窗口不可接受——尤其配置改动通常发生在业务高峰期之外，
但数据却一直在写。B04 要求：

- 切换期间源端持续写入；
- Doris **无空窗**，且与 sequence 版本策略一起保证**无回退**；
- 失败时不能停在「两个都停」或「两个都在写但没人管」。

## 决策

### 1. 先起后停：旧作业是「保命」的那一个

顺序固定为：**启动新版本 → 新作业 RUNNING → 等 settle → 优雅停止旧作业**。

任何一步失败都回到「旧作业还在跑」：

| 失败点 | 处理 | 终态 |
|---|---|---|
| 新作业提交失败 | 不碰旧作业 | `ABORTED` |
| 新作业起来后又挂了 | 不碰旧作业 | `ABORTED` |
| 人工取消（settle 前） | 停新作业，不碰旧作业 | `ABORTED` |
| 旧作业停不下来（超时） | **无法回到安全侧**，必须人工 | `FAILED` |

换句话说：`FAILED` 只用于「两个作业都可能在写」这一种情况，而且消息里直接写“请人工处理”。

### 2. 硬前提：必须配置 sequence 列

双跑意味着两个写入源写同一张表。ADR-0013/0014 已实测：没有 `function_column.sequence_col`
时迟到的旧值会覆盖新值（CDC 写 v10、补数迟到写 v5 → 最终 v5）。所以：

- 未配置 `sequenceColumn` → **直接 409**，给出两条出路：
  ① 配 sequence 再切换；② 仍用「先停再起」（并明说会有空窗）；
- 不做“先允许、再提示风险”的降级——那等于把数据回退留给用户事后发现。

### 3. 「追平」用 settle 窗口 **下界** 近似，并如实说明

精确判定「新作业已追平」需要比较 binlog 位点或 Flink 的增量指标；平台只有作业状态
（RUNNING/FAILED）与保存点，**拿不到位点就不装作拿得到**。

因此采用：新作业进入 `RUNNING` 后，再稳定 `settleSeconds`（默认 120，可配）才允许停旧作业。
这是**下界**：等得够久，绝大多数增量已追平；但它不是证明。ADR 与 PRD 都写明这一点，
并把「精确判定」列为后续增强（需要引擎侧提供位点/指标）。

### 4. 数据安全由 sequence 兜底，不是由「停得够快」兜底

双跑窗口内同一条记录可能被两个作业各写一次。因为有 sequence 列，Doris 会按版本收敛
（保留较大版本），所以**重复写是幂等的**；这正是允许双跑的前提。
反过来：没有 sequence 时窗口再短也不允许——顺序与快慢不能替代版本保护。

### 5. 数据库层如何允许「两条活跃 run」

不放松原有的不变量，而是给它加一个**明确的例外开关**（V019）：

```sql
ALTER TABLE sync_task_run ADD COLUMN switchover_id TEXT;

-- 普通活跃 run：每任务仍然最多一个
CREATE UNIQUE INDEX ux_sync_task_run_active ON sync_task_run (task_id)
  WHERE status IN ('QUEUED','SUBMITTING','RUNNING','STOPPING') AND switchover_id IS NULL;

-- 一条切换最多产生一个 run
CREATE UNIQUE INDEX ux_sync_task_run_switchover ON sync_task_run (switchover_id)
  WHERE switchover_id IS NOT NULL;
```

切换产生的新 run 带 `switchover_id`，因此**不占**「普通活跃 run」的唯一位。
切换成功/中止后清掉标记，恢复「每任务一个活跃 run」——如果此时旧作业还没终态，
清标记会撞唯一索引，**这正是我们想要的**：数据库替我们拒绝了一个不成立的完成。

### 6. 取消只能在 settle 之前

`DRAINING_OLD` 之后拒绝取消：那时旧作业已经在停，取消会把新的也停掉 = 主动制造断流。
需要回退时，等切换完成后再发起一次反向切换（新→旧），而不是中途撤手。

### 7. 与编排（B18）的分工

两者都「动实时同步」，但目的相反：

| | 编排（B18） | 切换（B04） |
|---|---|---|
| 目的 | 补历史数据（要**独占**写入） | 换配置（要**不停**同步） |
| 顺序 | 停实时 → 补数 → 恢复 | 起新 → 等稳 → 停旧 |
| 前提 | 无 sequence 时也必须能跑（所以先停） | **必须**有 sequence（所以能双跑） |

所以它们是两条独立的路径，`SwitchoverService` 不复用编排状态机。

## 交付

| 位置 | 内容 |
|---|---|
| `V019__task_switchover.sql` | 切换表 + `switchover_id` 例外列 + 两个部分唯一索引 |
| `RunRepository#insert(run, switchoverId)` | 带标记插入；另有 `clearSwitchoverMarker`、`findBySwitchover` |
| `TaskRunService#launchForSwitchover` | 复用准入/排队/提交，跳过「已有活跃 run」检查并打标记 |
| `SwitchoverService` | 创建/确认/取消/推进；失败方向永远是「旧作业继续跑」 |
| `SwitchoverScheduler` | 10 秒巡检（`dataark.switchover.*`，可关） |
| `SwitchoverController` | 5 个操作：创建/列表/详情/确认/取消 |
| 契约 | OpenAPI + `docs/API.md` §10.11（`OpenApiContractTest` 双向校验） |

## 验收

`SwitchoverApiTest` 12 例（详见 PRD §6.30）：创建无副作用、确认后双跑且不停旧作业、
settle 到点才停、旧作业收敛后成功并清标记、新作业提交失败→中止且旧作业继续、取消、
`DRAINING_OLD` 拒绝取消、旧作业超时→FAILED、4 条前置校验（无 sequence / 版本不新 /
无活跃 run / 重复切换），以及**直接插库验证**「普通活跃 run 仍唯一、带标记才并存」。

## **未验证**（必须说清）

**没有在真实 Flink + Doris 上做「双跑期间持续写入、切换后逐键核对无缺失无回退」的端到端验证**：

- 本机没有可用集群（`tests/e2e` 只覆盖补数与核对）；
- 该场景需要「源端持续写入 + 两个作业并行消费 + Doris 侧逐键比对」，
  属于 ADR-0016 那类必须真实环境才能证明的事项。

已实现并测试的是：状态机与数据库不变量、失败回退方向、接口契约。
**“无空窗”在真实环境仍属未验证**，已写入 PRD §8 与 DEVELOPMENT-PROGRESS.md 附录 A 关闭说明，不宣称已通过。

## 已知限制

1. **settle 是下界不是证明**：极端情况（新作业启动慢、增量积压大）仍可能在「还没追平」时就停旧作业；
   需要精确判定就得拿 binlog 位点，属引擎侧能力；
2. 双跑期间**集群资源占用翻倍**（两个作业各占 slot），容量不足时新作业会排队，切换会等更久
   （但旧作业仍在同步，没有空窗）；
3. 双跑期间该表的写入是**两倍**，Doris 侧 compaction 压力上升；
4. 没有自动回滚（切换成功后想回到旧版本，需要再走一次切换）；
5. 未做「按表粒度互斥」：同一张表被**两个不同任务**同时写的情况仍无平台级保护（B04 原文的另一条建议），
   属独立问题；
6. 本轮只交付后端与契约，**界面入口未做**——用户目前用 API 发起切换；
   按 B18→B62 的先例，UI 入口单列为后续项。
