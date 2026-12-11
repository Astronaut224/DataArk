# tests/etl-p3-orchestration — P3 真机验收（编排、并发一致性、删除竞争、版本绑定）

平台层 E2E：走**真实平台 API + 真实 Flink + 真实 MySQL + 真实 Doris**，验证补数接入实时 ETL
之后的四条硬要求。与 `../e2e-etl`（只验引擎能力边界）、`../etl-p3-backfill`（只验 SQL 形状）分工不同：
这里验的是**端到端数据结果**，并且按主键逐字段核对。

## 跑法

```bash
# 1) 起隔离全栈（真实 Flink 1.20.1 + CDC 3.7 + MySQL 8.0 + Doris 3.1.4 + 平台）
DATAARK_ETL_ENABLED=true DATAARK_LOOP_SLOTS=2 DATAARK_LOOP_SLOTS_PER_TM=2 \
  DATAARK_LOOP_TM_MEM_MB=3072 DATAARK_LOOP_MIN_FREE_MEMORY_MB=256 \
  bash deploy/scripts/loop-stack.sh up

# 2) 跑场景（可多选；默认只跑 s1）
PYTHONUTF8=1 python3 tests/etl-p3-orchestration/driver.py s1 s2
PYTHONUTF8=1 python3 tests/etl-p3-orchestration/driver.py --list    # 看有哪些场景
```

参数：`P3_API`（默认 `http://127.0.0.1:8081`）、`P3_FLINK`（默认 `http://127.0.0.1:18081`）、
`DATAARK_LOOP_STATE`（默认仓库 `.loop`，用来读管理员口令与数据源口令）。
`--keep-previous` 保留上次的 p3-* 任务（默认先清理，避免残留 RUNNING 占满 2 个 slot）。

## 设计原则（改脚本时别破坏）

1. **期望值独立计算**：Python 自己按规格算 `amount/2`（HALF_UP 到 2 位）、`qty*qty`、`UPPER(s1)`，
   **不拿平台的表达式当 oracle**——否则等于自证。
2. **DECIMAL 按数值比**：`5.25` 与 `5.250000` 是同一个值（Doris 目标列 `DECIMAL(20,6)`）。
3. **NULL / 字符串 / 时间分别判定**：NULL 与空串算差异；字符串精确比（不 trim、不折叠大小写，
   与 ADR-0015 口径一致）；时间按墙上时刻比。
4. **轮询到收敛再判定**：CDC 快照首批行实测 10–60s，固定 sleep 会把"还没开始"误判成"丢行"。
5. **资源带 `p3_` 前缀**，跑完自删；不碰 `ark_demo` 之外的既有库。

## 场景与状态

| 场景 | 覆盖 | 状态（2026-12-11） |
|---|---|---|
| `s1` | 编排端到端：停实时（savepoint）→ 补数 → 恢复 → 追平；期间 INSERT/UPDATE/DELETE；恢复后继续增量；逐主键逐字段核对 | **PASS 14/14** |
| `s2` | 无可靠版本列的 ETL 任务（即使没有 Filter）实时+补数并发被服务端拒绝；反方向（补数在跑时提交实时）同样拒绝；取消后可正常提交 | **PASS 6/6** |
| `s3` | 有 sequence 时实时与补数**并发**，终值必须是最新源值（旧补数值不得覆盖） | **PASS 5/5** |
| `s4` | 补数运行期间源端物理删除 → 已删行不得在目标端复活 | **PASS 4/4** |
| `s5` | 版本绑定：建补数（v1）→ 改任务配置（v2）→ 执行仍按 v1；新补数按 v2 | **PASS 12/12** |
| `s6` | 同一 job 重试 label 幂等、新 job 合法重补、行数守恒 | **PASS 6/6** |
| `s7` | 编排进行中重启平台：编排继续到 SUCCEEDED、数据一致、写入互斥仍生效 | **PASS 3/3** |
| `s8` | 跨 Filter 边界（跨出→删除、跨入→出现）+ filter 任务禁止并发补数 | **PASS 6/6** |

## 本套脚本抓到的真实缺陷（都已修，回归见各单测）

| 缺陷 | 现象 | 修复 |
|---|---|---|
| **冗余投影裁剪吞掉 ETL** | 任务「全列 + 不改列 + 计算列」被判成冗余投影整条删除，作业 RUNNING、Doris 照常写、计算列永远 NULL，平台无任何报错 | `TaskRunService.isPureIdentityProjection`：只有**无计算列且无 filter** 才允许裁剪；`RedundantTransformPruningTest` |
| Doris 的 `decimalv3(20, 6)` 不认 | 计算列 DECIMAL 被判"目标列不存在"，文案把人引向"手工建列" | `SqlTypeMapper` 认 `decimalv3/decimalv2`（含逗号空格）；`SqlTypeMapperTest` |
| L4 只认 `FLINK_HOME` | 容器只配 `DATAARK_ENGINE_FLINK_HOME` 时报 `NoClassDefFoundError: ParseException`，像版本不兼容 | `CdcClasspathL4Validator.fromEnvironment` 优先平台变量；`CdcClasspathL4ValidatorEnvTest` |
| spec_json 往返（守护） | 若反序列化丢 `etlEnabled`，提交期会静默生成不带 transform 的 YAML | `TaskSpecDocumentJsonTest` 钉住每个 ETL 字段 |
| **sequence 表完全写不进去** | 生成器只写建表属性；预建表上 Doris 拒绝 `need to specify the sequence column`，作业 RUNNING 但零行；补数 Stream Load 同样缺该头 | YAML 增 `sink.properties.function_column.sequence_col`；补数 `LoadRequest.sequenceColumn` + HTTP 头；`FlinkCdcYamlGeneratorTest`、`HttpDorisStreamLoadClientTest` |
| 拒绝文案误导 | filter 任务并发时先被"配 sequence 即可"的通用提示拦，而 filter 加了 sequence 也不行 | `BackfillService.create` 让 ETL 专用判定优先 |

## 环境前置（踩过的坑）

- **metaspace**：S1 未修复前，JM 每提交一次约 +18MB 且 GC 回收不掉（每个作业残留一个
  `ChildFirstClassLoader`），默认 256m 在第 6 次提交左右 OOM。真机验收期间用
  `DATAARK_LOOP_JM_METASPACE_MB / DATAARK_LOOP_TM_METASPACE_MB=512` 顶住——**这是测试环境手段，
  不是 S1 的修复**，见 `docs/S1-METASPACE-ANALYSIS.md`。
- **准入内存下限**：小集群（1 TM / 3072MiB）剩余内存低于 1024 时提交会被判"内存余量不足"排进队列，
  本套脚本前请把 `DATAARK_LOOP_MIN_FREE_MEMORY_MB` 调到 256。
- **slot 只有 2 个**：并发场景必须串行；残留 RUNNING 会表现为"提交后一直不 RUNNING"。
