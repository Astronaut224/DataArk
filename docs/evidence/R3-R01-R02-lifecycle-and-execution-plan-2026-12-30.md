# R3-R01/R3-R02 运行生命周期与统一执行计划验证

- 日期：2026-12-30
- 提交：`3a21d3b`（`feat(flinksql): 完成 R3-R01/R3-R02 运行生命周期与统一执行计划`）
- 结论：代码、自动化测试与两项真实 Flink 1.20.1 最小验证通过；完整 T03–T06 真机回归与生产发布未在本票执行，留 R3-R06。
- 范围：R3-R01 运行生命周期自主收敛；R3-R02 预览/L4/提交统一执行计划与 checkpoint 保留数归属。

## 环境

| 项 | 实际值 |
|---|---|
| Flink | Docker 镜像 `flink:1.20.1-scala_2.12-java17`，`flink-version=1.20.1`、`flink-commit=cb1e7b5` |
| Doris connector | `.loop/flink-cdc/lib/flink-cdc-pipeline-connector-doris.jar`（Flink CDC 3.7.0-1.20 包内嵌 Doris connector） |
| L4 类路径 | Flink 1.20.1 `lib` + CDC 的 mysql/doris pipeline connector + `mysql-connector-j-8.4.0.jar` |
| 真机验证作业 | `datagen` → `blackhole`，不连接 MySQL/Doris，仅验证 Flink checkpoint 保留与真实 Planner 离线编译 |
| 代码基线 | `3a21d3b`；干净提交树不含工作区既有功能开关/主题改动 |

## Checkpoint 保留数

锁定 Flink 1.20.1 的 `CheckpointingOptions.MAX_RETAINED_CHECKPOINTS.key()` 实测为
`execution.checkpointing.num-retained`；`CheckpointConfig` 本身没有保留数字段，保留数是 JM/TM 集群级配置。

### 正例：集群配置生效

JM/TM 的 `FLINK_PROPERTIES` 写入：

```yaml
execution.checkpointing.num-retained: 3
```

作业 SQL 只设置间隔/模式/目录（不设置保留数）：

```sql
SET 'pipeline.name' = 'checkpoint-retention-cluster-conf';
SET 'parallelism.default' = '1';
SET 'execution.checkpointing.interval' = '1s';
SET 'execution.checkpointing.mode' = 'EXACTLY_ONCE';
SET 'execution.checkpointing.dir' = 'file:///tmp/checkpoints';
```

作业 `f3d06a06e358c4b7788426849b95fe16` 完成 17 次 checkpoint 后，JM 中实际保留：

```text
/tmp/checkpoints/f3d06a06e358c4b7788426849b95fe16/chk-16
/tmp/checkpoints/f3d06a06e358c4b7788426849b95fe16/chk-17
/tmp/checkpoints/f3d06a06e358c4b7788426849b95fe16/chk-18
```

### 对照：不生效的路径

| 路径 | 实测结果 |
|---|---|
| SQL `SET 'execution.checkpointing.num-retained' = '3'` | 完成 26 次 checkpoint 后只保留 `chk-26` |
| SQL `SET 'state.checkpoints.num-retained' = '3'` | 完成 18 次 checkpoint 后只保留 `chk-18` |
| SQL Client `flink-conf.yaml` 写 `execution.checkpointing.num-retained: 3` | 完成 17 次 checkpoint 后只保留 `chk-17` |

因此执行计划的值对象把保留数交给专属集群配置生成器写入 JM/TM 的 `flink-conf.yaml`；SQL 计划只保留作业名、并行度、checkpoint 间隔/模式，并在预览中显示保留数说明行，不写无效的保留数 `SET`。

## L4 真实离线编译

`FlinkSqlL4ValidatorTest` 在设置 `DATAARK_ENGINE_FLINK_HOME` / `DATAARK_ENGINE_FLINK_CDC_HOME` 指向上述 Flink 1.20.1 与 CDC 3.7.0 类路径后运行：

```text
Tests run: 3, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

生成的执行计划在预览/提交中保持 `sink.enable-delete=true` 与真实目标表；L4 仅把 Doris `table.identifier` 替换为空占位值，避免 delete=true 规划期访问 FE，DDL/INSERT 其余语义不变。执行计划单测同时断言 L4 与提交的源 DDL、INSERT 完全一致，仅 sink 目标表绑定与凭据不同。

## 自动化回归

- 干净提交树后端：`mvn -o -B -f backend/pom.xml -pl dataark-server -am test` → **879 项，0 失败**。
- 干净提交树前端：`pnpm typecheck`、`pnpm test`（38 文件 / **351 项**）、`pnpm build` 均通过。
- UI 门禁：`bash tests/ci/check-ui-guardrails.sh` 通过。
- 当前工作区（含既有功能开关/主题改动）：后端 884 项、前端 40 文件 / 365 项全部通过。
- 本票定向测试：`FlinkSqlExecutionPlanTest` 3、`FlinkSqlDraftCompilerTest` 12、`FlinkSqlRendererExecutableTest` 2、`FlinkSqlValidateApiTest` 7、`FlinkSqlRunApiTest` 18、`FlinkSqlRunStatusSchedulerTest` 3、`SqlClientFlinkSqlJobRunnerTest` 3、`ProcessClusterProvisionerTest` 8、`SchemaMigratorTest` 8、`RunStatusConvergenceTest` 13。

## 未验证

- 完整 T03–T06 真机 E2E 未在本票重跑；预览/提交计划一致性与真实 Doris 目标的端到端验证留 R3-R06。
- 未执行生产发布；功能开关仍默认 `false`。
- MySQL CDC 前置检查接入、SQL 拒绝形态测试缺口仍按规格列为 Out of Scope，不在本票结论内。
