# P3 补数 SQL 与双引擎对照（真机）

验证 P3 设计的三条硬约束，**只依赖 Docker + MySQL，不需要 Flink/Doris**：

1. **非 ETL 补数 SQL 与改造前一致**：投影是列名、`WHERE` 只是分片谓词；
2. **ETL 补数 SQL 能真跑**：分片谓词在最前（保证走索引）、filter 整体加括号、
   计算列用 `MysqlRenderer` 产出的表达式；
3. **双引擎数值一致**：同一表达式在 MySQL 侧（补数）与 CDC 侧（实时）结果相同。

## 跑法

```bash
# 需要 docker；不需要 DORIS（只连 MySQL）
bash tests/etl-p3-backfill/run.sh
```

## 实测结论（2026-12-11，PASS=8 / FAIL=0）

| 断言 | 结果 |
|---|---|
| 非 ETL SQL 可执行、4 行、两列 | PASS |
| ETL SQL 命中 2 行（`qty > 0` 过滤生效，id=3 被排除） | PASS |
| 除法数值相等（MySQL `5.25` ↔ Doris 列 `DECIMAL(20,6)` 存 `5.250000`） | PASS |
| 除法保留 2 位（不是 0 位/4 位） | PASS |
| 整数提升乘法 `10*10=100` | PASS |
| `UPPER` 字符串 `ABC` | PASS |

## 一个必须记住的对照口径

MySQL `ROUND(x, 2)` 返回 `5.25`，Doris 目标列 `DECIMAL(20,6)` 落库为 `5.250000`。
**数值相等，文本 scale 不同**——所以"双引擎一致"必须按**数值**比较；
按字符串比较会得到成片的假不一致。本脚本用 `Decimal` 比较，并额外断言 scale 是 2。

## 边界（诚实说明）

- 本脚本验的是**补数 SQL 形状与 MySQL 侧计算**，不是"平台端到端补数作业"；
  端到端（作业创建 → 分片 → Stream Load → 断点续跑）由 `BackfillApiTest` 等 686 例后端测试覆盖。
- 实时侧对照值引用 P2 真机结果（jobId `6d13baaa…`、`b33004a4…`），
  本次未重复提交 Flink 作业——S1（Metaspace）风险受控前不扩大重复提交。
