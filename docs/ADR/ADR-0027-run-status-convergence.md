# ADR-0027 运行状态自动收敛：巡检轮询 + 只在变化时留痕

- 状态：已采纳（B02）
- 日期：2026-11-25
- 相关：[ADR-0026 保存点跨文件系统](ADR-0026-savepoint-cross-filesystem.md)、[ADR-0011 提交准入与排队](ADR-0011-admission-and-queue.md)

## 背景

平台状态此前**只能靠人点「刷新」**才会更新。后果很具体：

- 作业在 Flink 侧失败或被外部取消，平台一直显示「RUNNING」——监控不可信；
- 用户看到的"运行中"与集群真实情况脱节，排查时先被误导一轮；
- ADR-0026 里「保存点仍在生成，稍后刷新可见」的"稍后"，实际要靠人记得来点。

## 决策

### 1. 轮询而不是等事件

Flink REST 没有作业状态推送（只有拉取接口），所以只能轮询。这与
`RunQueueScheduler`（B01 排队推进）的取舍一致，理由也一样：**实现简单且可自愈**——
平台重启后照样能把状态补到真实值，不依赖"事件曾经送达"。

间隔默认 30 秒，可配（`dataark.engine.status-interval-seconds`），也可整体关闭。

### 2. 只查活跃 run

`SUBMITTING` / `RUNNING` / `STOPPING` 才查；终态直接跳过。
不这么做的话，巡检成本会随历史记录线性增长——一个跑了一年的平台，每 30 秒去查几千个
早已结束的作业，而 Flink 对久远 job 的查询还会失败。

### 3. 巡检判断「引擎是否可用」必须问 client，不问 properties

第一版实现里调度器读 `EngineProperties.configured()`，而服务层其它地方一律用
`CdcEngineClient.configured()`。**两个真相源必然漂移**——测试里就真的出现了
properties 未配、client 已配的情况，导致巡检静默不工作，而测试却"通过"了（因为它直接调
service 不经过调度器）。

统一到 `CdcEngineClient.configured()`：一处判断，一个来源。

### 4. 失败只在「状态变化」时写一次审计

`refreshState` 每 30 秒跑一次，如果每次都写审计，一个挂掉的作业一天能写 2880 条
`TASK_RUN_FAILED` —— 审计表被自己的巡检淹没，真正的证据反而找不到。

所以只在 `mapped != 当前状态` 时写：
- `TASK_RUN_FAILED`（作业自己失败，带 flinkState）
- 用户点取消的情况不重复记——那次操作已经由 `TASK_CANCEL` 记过。

### 5. 派生的保存点动作也留痕

B14 的"停止时没等到路径"在这里闭环：

| 巡检发现 | 动作 | 审计 |
|---|---|---|
| `operation.location` 有值 | 落库 `savepoint_path`，消息改为「已停止，保存点：…」 | `TASK_SAVEPOINT_READY` |
| `failure-cause` 有值 | 原因写进消息（不掩盖） | `TASK_SAVEPOINT_FAILED` |
| 仍在进行 | 原样返回，下一轮再查 | — |

**保存点失败不把 run 判死**：作业是否真的停了由 `/jobs/:id` 决定，
保存点失败只是"这次没拿到恢复点"，两件事不能混。判死会让用户以为作业还在跑。

### 6. 单条失败不能中断整轮

一个 run 查询抛异常（连接抖动、job 已从 Flink 历史里清除）只记日志，
其余 run 继续收敛。巡检本身绝不能因为一条坏数据停摆——那正是它要解决的问题的放大版。

## 交付

| 位置 | 内容 |
|---|---|
| `RunStatusScheduler` | `@Scheduled` 巡检，开关与间隔可配 |
| `TaskRunService#reconcileActiveStates` | 返回"真正变化"的条数（供日志去噪） |
| `TaskRunService#refreshState` | 保存点补全 → 状态映射 → 失败留痕 |
| `RunRecord#copy/withStatus` | 加字段不再 churn 十几个构造调用点 |
| `V015__run_savepoint_trigger.sql` | `savepoint_trigger_id` 列（巡检凭它续查） |
| `CdcEngineClient#savepointOperation` | 引擎未配置时返回 null，巡检不因此抛错 |

## 验收

`RunStatusConvergenceTest` 8 例：

| 用例 | 证明 |
|---|---|
| `convergesToFailedWithAudit` | 平台以为在跑、Flink 已失败 → 平台跟上 + 1 条审计 |
| `doesNotRepeatFailureAudit` | 连跑 3 轮巡检，审计仍只有 1 条 |
| `skipsTerminalRuns` | 终态不再查 Flink（只断言本 job，避免被共享库其它 run 干扰） |
| `resolvesPendingSavepoint` | 只有 triggerId → 巡检补回路径 + `TASK_SAVEPOINT_READY` |
| `savepointFailureIsReportedNotFatal` | 保存点失败只报原因，不把 run 判死 |
| `engineErrorDoesNotBreakPolling` | Flink 查询抛异常，状态保持不变且不崩 |
| `schedulerRespectsDisabledSwitch` | 关闭后不发任何请求 |
| `schedulerConverges` | 走真实调度器入口（不只是直接调 service） |

## 已知限制

1. **30 秒窗口意味着最长 30 秒的状态滞后**——对监控足够，对"秒级止损"不够；
2. 轮询间隔内若作业已从 Flink 历史中清除（`rest.async-store-duration`），
   查询会失败并保持原状态，只能靠人工判断；
3. 不做告警推送（没有 webhook/邮件），只写审计与日志；告警钩子仍是后续工作；
4. 巡检是**单实例**假设（与 ADR-0025 一致）：多实例部署会让每个实例都轮询同一批 run，
   浪费请求但不产生错误结果（状态写入幂等）。
