# tests/ — 测试资产

| 目录 | 用途 | 现状（2026-11-25） |
|---|---|---|
| `ci/` | 仓库完整性门禁与干净克隆构建（B10） | `check-repo-completeness.sh`（未跟踪源码 + `.gitignore` 深度规则，约 1 秒）、`clean-clone-build.sh`（克隆后重建） |
| `smoke/` | 已部署实例的黑盒冒烟（HTTP 级别） | `health-smoke.sh`（校验统一响应、traceId、版本格式） |
| `auth-smoke/` | 真实进程的鉴权 / 审计 / 越权留痕冒烟 | `run.sh`，30 项断言（含日志无凭据、审计查询、403 聚合） |
| `backup-restore/` | 备份→删库→恢复→自检演练，含审计保留期 | `run.sh`，18 项断言（错误主密钥必须失败、dry-run 不删） |
| `e2e/` | 真实 MySQL → Doris 的补数 + 逐键核对闭环 | `run.sh`，83 项断言；支持 `E2E_ROWS`（默认 5000，已验证 100 万行） |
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
