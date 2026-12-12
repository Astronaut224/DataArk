# ADR-0063：所有 CDC 作业默认注入作业级 Checkpoint

- 状态：已采纳（2026-12-13）
- 相关：ADR-0026（保存点与恢复）、ADR-0050（界面上的 checkpoint 状态）、
  ADR-0062（S1 每作业专属 JM）
- 影响面：提交命令、并行度护栏、SLA 口径、故障恢复语义

## 背景

2026-12-12 真机发现：任务并行度 ≥ 2 时，首轮快照正常写入，**之后的 INSERT/UPDATE/DELETE
一条都不到达目标端**，平台状态仍是 RUNNING（静默丢数据）。

当时的处置是加护栏（只允许并行度 1），并把根因记为"Flink CDC 在并行度 > 1 时不下发 binlog split"。
2026-12-13 用 `javap -p -c` 反汇编 `flink-cdc-pipeline-connector-mysql.jar` 并对照 JM 日志，
定位到真正的条件：

```java
// MySqlSnapshotSplitAssigner.onFinishedSplits(Map)
if (allSnapshotSplitsFinished() && AssignerStatus.isAssigningSnapshotSplits(assignerStatus)) {
    if (currentParallelism == 1) {
        assignerStatus = assignerStatus.onFinish();          // 并行度 1：直接放行
    } else {
        LOG.info("... waiting for a complete checkpoint ..."); // 并行度 > 1：只打日志
    }
}

// 唯一的翻转点（需要 checkpointIdToFinish，而它只在 snapshotState(checkpointId) 里被赋值）
MySqlSnapshotSplitAssigner.notifyCheckpointComplete(long checkpointId) { ... onFinish() ... }
```

翻转之前 `MySqlHybridSplitAssigner.getNext()` 恒定返回 `Optional.empty()`，
`MySqlSourceEnumerator.assignSplits()` 对空结果只 `break`（不打日志、不报错）⇒ 表现为"永远在运行"。

而 CDC 的默认值是 `execution.checkpointing.interval = Long.MAX_VALUE`（等于不检查点），
平台此前**只给专属集群**加了两条 `-Dexecution.checkpointing.*`，共享集群没有 ——
于是默认部署形态下必然踩中。

## 决策

**在 `CliCdcEngineClient.buildCommand` 里对**所有**提交注入作业级 checkpoint**：

```
-Dexecution.checkpointing.interval=<dataark.engine.checkpoint-interval，默认 30s>
-Dexecution.checkpointing.mode=EXACTLY_ONCE
-Dstate.checkpoints.num-retained=<dataark.engine.checkpoints-to-retain，默认 3>
[-Dstate.checkpoints.dir=<dataark.engine.checkpoint-storage，配置了才下发>]
```

- 配置里已存在的同类 `-D` 让位（避免两处各配一份、排障时看不出谁生效）；
- `checkpoint-interval` 配 `0/off/none` 可整体关闭（由运维在自己集群统一下发时使用）；
- **不默认设置** `state.checkpoints.dir`：容器/本地环境中 `file://` 路径只在平台进程内可见，
  而 JM/TM 在别的容器里，指过去会让 checkpoint 全部失败；这种失败**不阻断作业**，
  只会让"并行度 > 1 仍不切增量"更难查。需要跨重启保留状态时显式配置。

## 后果

**收益**

1. 并行度 > 1 从"静默丢增量"变为**可用**：真机矩阵 A–F（1/2/3/4 并行度）全部通过；
   护栏默认上限从 1 提到已验证的 4。
2. 顺带关闭一个长期缺口：共享集群此前**根本没有定期 checkpoint**（`completed` 恒为 0），
   故障一致性只能靠 binlog 回放；现在 checkpoint 可推进，界面上的 checkpoint 列终于有意义。
3. 状态可恢复性变好：quick 重启后可从最近 checkpoint 续跑（前提是配了 `checkpoint-storage`）。

**代价（必须写进验收与 SLA 口径）**

1. 并行度 > 1 时「快照写完 → 增量可见」多**一个 checkpoint 周期**：默认 30s 下实测 17~32s
   （并行度 1 是 5.4s）。这是 CDC 保证 exactly-once 交接的设计，不是缺陷。
2. 每个作业每 30s 一次 checkpoint：状态很小（binlog offset + 表进度），I/O 与 JM 压力可忽略；
   但**大规模作业要按这个频率规划**，不要把 interval 调到秒级。
3. 默认存储是 JobManager 内存 ⇒ **JM 重启后历史 checkpoint 不可用**，故障恢复仍靠 binlog 回放。
   需要"跨重启从状态恢复"必须配 `dataark.engine.checkpoint-storage`（并保证 JM/TM 都能访问）。

## 被否决的方案

| 方案 | 为什么否决 |
|---|---|
| 在 pipeline YAML 里写 `pipeline.execution.checkpointing.interval` | CDC 3.7 的 `PipelineOptions` 里没有这个键；实测三次生效值仍是 `MAX_VALUE`（`/jobs/:id/checkpoints/config` 可查） |
| 只压 source 并行度、让 sink 并行 | CDC 3.7 的 pipeline 只有全局 `pipeline.parallelism`，没有分算子并行度 |
| fork CDC 去掉 `currentParallelism == 1` 特判 | 会破坏 exactly-once：快照结束位点无法持久化，恢复时重放/漏读风险不可控。参考 ADR-0056 的教训：改厂商 jar 的成本远高于收益 |
| 保持并行度 1 的护栏 | 用户明确要求"调大并行度提吞吐"的能力；且根因已修复，没有理由继续限制 |

## 验证

- `tests/etl-g-gate/parallelism-matrix.py`：A(1×1) / B(1×2) / C(2×1) / D(2×2) / E(2×3) / F(4×4) 全过；
- `tests/etl-g-gate/parallelism-acceptance.py`（并行度 2）：快照完整性、增删改、主键变更、
  删除不复活、TM kill 恢复、双任务并发互不串写；
- `CliCdcEngineClientTest`：默认注入、冲突让位、可关闭、落盘目录可选；
- `/jobs/:id/checkpoints/config` 实测 `{"mode":"exactly_once","interval":30000}`（此前是 `Long.MAX_VALUE`）。
