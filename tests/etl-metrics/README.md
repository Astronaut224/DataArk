# tests/etl-metrics — 实时侧写入质量指标探针（P0 / R3）

回答一个问题：**实时同步时，Doris sink 有没有暴露"坏数据被过滤了多少行"这类指标？**
结论会决定平台怎么发现实时侧的写入质量问题（见 [ETL-PLAN](../../docs/ETL-PLAN.md) §6.12）。

## 实测结论（2026-12-10，Flink 1.20.1 + CDC 3.7.0 + Doris 3.x）

| 事实 | 证据 |
|---|---|
| sink 只有**通用 Flink 指标** | 枚举 sink vertex 全部指标，无任何 doris 专有计数器 |
| `DorisWriteMetrics` 的计数器**未注册** | `totalFlushFilteredRows` 等属 writer 路径；pipeline 走 batch 路径（`DorisBatchStreamLoad`） |
| `numRecordsSend` / `numBytesSend` **恒为 0** | 行已成功落库时仍为 0（2PC 在 checkpoint 提交） |
| `numRecordsSendErrors` **失败时仍为 0** | 注入超长字段后 Doris 返回 `DATA_QUALITY_ERROR`，checkpoint `failed=1`，该计数保持 0 |
| 计数器**随重启重置** | 恢复后 `numRecordsIn` 由 3 变回 2 |
| 坏数据**不被静默跳过** | 目标端一行未增（含同批正常行），作业对外仍 `RUNNING`，实际在 failed→restore |
| 异常里带**坏值明细地址** | `DATA_QUALITY_ERROR ... see more in http://<be>:8040/api/_load_error_log?file=...` |

**因此平台的可用信号只有三个**：checkpoint 失败/恢复次数、异常文本解析（含 ErrorURL）、
以及"疑似"的输入/目标行数偏离。**不得**把指标缺失显示为 0、不得把 RUNNING 当数据完整、
不得把 `numRecordsIn` 当目标表记录数（三不得写进 PRD §6.37.9）。

## 跑法

```bash
DORIS_PWD=<doris-root-口令> bash tests/etl-metrics/run.sh
```

脚本会：建隔离 MySQL（tmpfs）+ Doris 库 → 提交 1 个无 transform 的同步作业 →
枚举指标 → 读计数器真实值 → 注入 1 条超长坏数据 → 复查目标行数/作业状态/checkpoint → 清理。
