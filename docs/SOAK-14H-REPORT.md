# 长稳实测报告（14.45 小时，压缩版验收）

- 起止：**2026-12-13T00:20:53 ~ 2026-12-13T15:25:43**（实测 **14.76 小时**）
- 采样：**166 轮**（间隔 5 分钟，含 90s 收敛窗口）
- 构建：见 `docs/evidence/v1.1-20261213/commit.txt`
- 环境：单 TM × 4 slot × 2 GiB、JM 2 GiB、BE 3 GiB、FE 3.5 GiB、平台 3 GiB（WSL 10 GiB）

## 结论（分级如实标记）

- 数据一致性：**通过**（166/166 轮一致，0 轮不一致）
- 作业存活：**通过**（真实异常 0 轮；另有 31 轮因**平台令牌过期**状态取不到，已用 Flink REST 独立通道复核）
- 时长：**实测 14.76 小时；24h/72h 未完成（本次授权明确延期，不相乘为通过）**

## 资源曲线（RSS，MiB）

| 组件 | 最小 | 最大 | 前 1/3 均值 | 后 1/3 均值 |
|---|---|---|---|---|
| 平台 | 376.7 | 402.5 | 389.4 | 397.6 |
| Flink JM | 1069.1 | 1538.0 | 1449.2 | 1501.4 |
| TaskManager | 1191.9 | 1239.0 | 1218.4 | 1202.5 |

> 平台 RSS 增长属**已提交堆填充**（实测 GC 后存活集仅 23~29 MiB，见 `platform-gc-pauses.txt`）；
> JM 同理：`-Xms == -Xmx`（1459 MiB），堆在两次 Young GC 之间会填到接近上限，Old GC 全程 0 次。

## Checkpoint（Flink REST 独立观测）

- 观测采样：33 条
- 首个采样计数：{'soak-3': 1451, 'soak-2': 1451, 'soak-1': 1452}
- 末个采样计数：{'soak-1': 1772, 'soak-3': 1771, 'soak-2': 1772}
- **失败累计：0；恢复累计：0**
- 异常采样：无

> 这一列是本轮修复的直接证据：修复前共享集群 `completed` 恒为 0（没有定期 checkpoint），
> 现在稳定推进且零失败。

## 停止方式（按规定安全停止）

| 任务 | run | 停止前状态 | HTTP |
|---|---|---|---|
| soak-3 | run_594f527b8e984831 | RUNNING | 200 |
| soak-2 | run_23f9d74a4b7d4a84 | RUNNING | 200 |
| soak-1 | run_731a325c34c7446f | RUNNING | 200 |

## 证据文件（`docs/evidence/v1.1-20261213/`）

| 文件 | 内容 |
|---|---|
| `soak-samples.jsonl` | 逐轮采样（一致性/资源/状态/checkpoint） |
| `flink-watch.jsonl` | Flink REST 独立观测（作业状态 + checkpoint 计数） |
| `platform-gc-pauses.txt` | 平台 GC 明细（用于算 GC 后存活集） |
| `jm-heap-watch.log` | JM 堆 55 分钟连续观测（peak→GC→回落） |
| `jvm-metrics.txt` | JM 元空间/堆/线程快照 |
| `container-memory.txt` | 各容器用量 vs 上限 + 重启次数 |
| `final-jobs.txt` | 结束时刻作业状态与 checkpoint 统计 |
| `platform-env.txt` / `containers.txt` / `commit*.txt` | 环境、镜像、构建版本 |

## 明确未覆盖

- **24 小时连续运行：未完成**（本次授权延期，不得相乘为本报告结论）；
- **72 小时连续运行：未完成**（同上）；
- 跨日/跨周的资源漂移、日志与 SQLite 增长等长期风险，改由针对性主动验证覆盖（见 `DEVELOPMENT-PROGRESS` 的压缩版验收入口），不冒充多日长稳。
