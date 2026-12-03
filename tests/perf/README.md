# 压测与备份恢复（T011）

| 目录 | 用途 | 命令 |
|---|---|---|
| `tests/perf/` | 补数吞吐、核对耗时、两任务并发 | `bash tests/perf/run.sh 200000` |
| `tests/backup-restore/` | 备份 → 删库 → 恢复 → 验证密文可解密 | `bash tests/backup-restore/run.sh` |
| `tests/e2e/` | 功能闭环（补数/核对/差异→补数/断点续跑） | `bash tests/e2e/run.sh` |
| `deploy/scripts/` | 生产用备份/恢复脚本 | 见 `docs/RUNBOOK.md` §10.4 |

## 前置条件

- Docker、Java 21+、Python 3（只用标准库）
- 压测额外需要：可写的 Doris 测试集群（`DORIS_HOST` / `DORIS_PWD` 等环境变量）

## 说明

- 压测默认 20 万行；`docs/PERF.md` 记录实测数字与「为什么不是 500 万」。
- 两个脚本都会自行清理（容器、Doris 测试库、临时目录），失败也清理（`trap`）。
- 凭据只从环境变量读取，仓库里不出现口令字面量。
