# tests/etl-numeric-semantics — CDC vs MySQL 数值语义对照（P0 / R4）

用同一批边界数据同时跑「CDC Pipeline Transform」与「MySQL 自己的 SELECT」，
逐格比对结果。**目的不是验证 CDC 对不对，而是量出两边的差异**，
据此定 V1 的数值规则（见 [ETL-PLAN](../../docs/ETL-PLAN.md) §6.13）。

## 实测结论（2026-12-10，70 格中 8 格不一致）

| 场景 | CDC | MySQL | 结论 |
|---|---|---|---|
| `DECIMAL(30,10)/DECIMAL(30,10)`，`10/3` | `3.0000000000` | `3.3333` | 除法按 **scale 0 + HALF_UP** 取整 |
| `DECIMAL(12,4)/DECIMAL(12,4)`，`2.5/3` | `0.8333000000` | `0.83333333` | 除法**固定 scale 4** |
| `INT*INT`，`2000000000*2` | `-294967296` | `4000000000` | **int 静默回绕** |
| `x/0` | `ArithmeticException` → 作业死 | `NULL` | 无除零保护 |
| `NULL + 2` | `NullPointerException` → 作业死 | `NULL` | 无 NULL 传播 |

一致的：同型加减、`DECIMAL*DECIMAL`、`ROUND`、`CAST`、`CASE WHEN`、比较。
**`ROUND(a/b, n)` 全部一致**——这就是把除法规范化的可用手段。

## 跑法

```bash
DORIS_PWD=<doris-root-口令> bash tests/etl-numeric-semantics/run.sh
```

脚本会：建隔离 MySQL 容器（tmpfs）→ 建 Doris 库 → 提交 1 个作业 → 比对 → 打印矩阵与差异格数 → 全部清理。

## 为什么源数据里没有 NULL 行和除零行

它们在 CDC 上会**抛异常打死作业**（不是返回 NULL）。矩阵需要作业活着才能跑，
所以这两类语义单独实测并记录在 ETL-PLAN §6.13.1，不放进本脚本的数据集。
