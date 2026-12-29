# 批次 S 离线 PoC（SQL → AST → 双渲染 → L4）

这是 `docs/ADR/ADR-0064-restricted-sql-table-input.md` 的复跑入口，对应远端 ticket T02。

- 只做离线编译与断言；**不提交 Flink 作业**，不改 `dataark.etl.enabled` 默认值；
- 测试 `SqlTableInputCompilerTest` 使用真实引擎门面与真实 `CdcClasspathL4Validator`；
- 最小子集：直通列/别名/`*`、`ROUND`/`UPPER`、四类类型（INT/BIGINT/DECIMAL/VARCHAR）与 WHERE。

## 运行

```bash
export DATAARK_ENGINE_FLINK_CDC_HOME=/path/to/flink-cdc-3.7.0-1.20
export DATAARK_ENGINE_FLINK_HOME=/path/to/flink-1.20.1
bash tests/etl-sql-poc/run.sh
```

没有配置上述目录时，真实 L4 用例会被跳过（JUnit Assumption），不会被当成“通过”。

## 最近一次本机实测摘要（2026-12-29）

```text
Tests run: 9, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 1.495 s
BUILD SUCCESS
```

真机 MySQL + Doris + Flink CDC 端到端（快照/增量/过滤跨越/补数/核对）不在此 PoC 范围，
必须由 T09 的真实环境脚本证明；当前状态为 **未验证**。
