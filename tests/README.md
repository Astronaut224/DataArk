# tests/ — 测试资产

| 目录 | 用途 | 现状（2026-11-25） |
|---|---|---|
| `ci/` | 仓库完整性门禁与干净克隆构建（B10） | `check-repo-completeness.sh`（未跟踪源码 + `.gitignore` 深度规则，约 1 秒）、`clean-clone-build.sh`（克隆后重建） |
| `smoke/` | 已部署实例的黑盒冒烟（HTTP 级别） | `health-smoke.sh`（校验统一响应、traceId、版本格式） |
| `auth-smoke/` | 真实进程的鉴权 / 审计 / 越权留痕冒烟 | `run.sh`，30 项断言（含日志无凭据、审计查询、403 聚合） |
| `backup-restore/` | 备份→删库→恢复→自检演练，含审计保留期 | `run.sh`，18 项断言（错误主密钥必须失败、dry-run 不删） |
| `e2e/` | 真实 MySQL → Doris 的补数 + 逐键核对闭环 | `run.sh`，95 项断言（含表级映射 12 项）；支持 `E2E_ROWS`（默认 5000，已验证 100 万行） |
| `e2e-cdc/` | 真实 Flink CDC：源表与目标表**不同名**（含列改名）的快照 + 增量 | `run.sh`，19 项断言；复用既有 Flink，自建隔离 MySQL/平台/Doris 库，跑完清理 |
| `e2e-flink-sql/` | **R3-T03/T04/T05/T06 Flink SQL 独立真机闭环**：两表 INNER JOIN → Doris 的直通列/受限表达式/WHERE 语义、BIGINT、复合主键/唯一键与复合 JOIN、专属集群提交/停止/回收、checkpoint、凭据边界、重复启动 409、目标表独占、无自动 DDL、结构漂移、TM 进程丢失后自动重启并从 checkpoint 恢复追平 | `run.sh`（`E2E_SCENARIO=t03` 默认 / `t05` / `t06`）+ `verify.py` / `verify-t05.py` / `verify-t06.py`；隔离平台实例（新 jar、独立卷、显式开启功能与专属集群）；详见 [README](e2e-flink-sql/README.md) |
| `etl-p3-backfill/` | `run.sh` | 真机：补数 SQL 形状（分片谓词在前、filter 加括号）+ 双引擎数值对照（8 断言） |
| `etl-p2-engine/` | **P2 实时 ETL 真机验证**：平台渲染器产出的 `projection`+`filter` 跑真实 CDC，计算列与过滤逐格对照 MySQL | `run.sh`（快照对照）+ `run-incremental.sh`（增量：INSERT/UPDATE/跨阈值/DELETE/重启，12 断言）+ `metaspace-baseline.sh`（JM/TM Metaspace 基线）+ `EtlRunner.java` |
| `etl-p1-engine/` | **用平台渲染器跑真实引擎**（P1）：`ExpressionCompiler` 产出的文本交真实 CDC 执行，与 MySQL 逐列比对 | `run.sh` + `RenderRunner.java` |
| `etl-metrics/` | **实时侧指标探针**：枚举 Doris sink 指标、坏数据注入与 checkpoint 失败行为 | `run.sh` |
| `etl-numeric-semantics/` | **CDC vs MySQL 数值语义矩阵**：逐格比对，量出除法 scale/溢出/NULL 差异 | `run.sh` |
| `etl-l4/` | **表达式离线编译（L4）可行性**：不提交作业也能判定表达式能否被 Flink CDC 编译 | `run.sh` + `L4Probe.java`（6 断言）、`L4Check.java`（11 断言，P1 适配器）、`LoaderProbe.java`（类加载器泄漏测量） |
| `e2e-etl/` | **引擎能力边界**：pipeline `transform` 能做什么、哪些写法会静默出错（表达式列 / filter / 软删 / 跨类型算术 / 未投影列过滤） | `run.sh`，能力用例 + 2 个缺陷复现；结论见 [docs/ETL-PLAN.md](../docs/ETL-PLAN.md) §3 |
| `perf/` | 补数/核对压测与环境盘点 | `run.sh <行数>`、`probe-env.py`；20 万行基线与百万行数据见 [PERF.md](../docs/PERF.md) |

## 怎么跑

```bash
# 0) 仓库完整性（B10，约 1 秒；提交前自查最划算）
bash tests/ci/check-repo-completeness.sh
bash tests/ci/clean-clone-build.sh          # 克隆到临时目录后完整重建（--skip-frontend 可只验后端）

# 1) 黑盒冒烟（需先启动 dataark-server）
bash tests/smoke/health-smoke.sh http://127.0.0.1:8080

# 2) 鉴权与审计（会用一次性管理员起真实进程，不连生产库）
bash tests/auth-smoke/run.sh

# 3) 备份恢复演练（独立 SQLite 库，不碰现有 data/）
bash tests/backup-restore/run.sh

# 4) 真实 E2E（需要 Docker + 可达的 Doris；凭据只从环境变量读）
export DORIS_HOST=... DORIS_PORT=9030 DORIS_HTTP_PORT=8030 DORIS_USER=root DORIS_PWD=...
bash tests/e2e/run.sh
E2E_ROWS=1000000 E2E_WAIT_SECONDS=1800 bash tests/e2e/run.sh   # 百万行

# 4b) 引擎能力边界（CDC pipeline transform 能做什么 / 哪些写法会静默出错；需要一套能提交 CDC 的部署）
export E2E_ENGINE_SOURCE_CONTAINER=<已有平台容器名> DORIS_HOST=... DORIS_PWD=...
bash tests/e2e-etl/run.sh
E2E_SKIP_NEGATIVE=1 bash tests/e2e-etl/run.sh   # 只跑能力用例

# 5) 压测（需要 Doris）
bash tests/perf/run.sh 200000

# 5b) 本机没有 Doris？先用 Docker 起一套与生产同版本的（B34 的 L1 用）
#     镜像 apache/doris:fe-3.1.4 / be-3.1.4，命令与踩坑说明见 tests/perf/doris-local/README.md
```

单元/接口测试不在本目录：后端用 `mvn -f backend/pom.xml -B clean verify`（443 例），
前端用 `cd frontend && pnpm typecheck && pnpm test`（15 文件 / 126 例），
契约一致性由 `OpenApiContractTest` 守（见 [ADR-0034](../docs/ADR/ADR-0034-doc-and-contract-sync.md)）。

## 约定

- 集成测试必须指向**隔离/脱敏**数据库，禁止使用生产连接串；
- 测试数据中不得包含真实客户标识、真实手机号、真实 IP；口令在运行时随机生成，不入仓库；
- 任何一致性测试都要能区分"数量一致"和"键/字段一致"，并保留失败样例；
- 脚本失败也要清理（容器/临时库/临时目录），并且**不吞失败**：非 0 退出码即门禁失败。
