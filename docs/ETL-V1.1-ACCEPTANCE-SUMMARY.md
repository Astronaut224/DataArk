# DataArk V1.1 验收交付汇总

- 更新：2026-12-13（长稳进行中；本文件随门禁推进持续更新）
- 结论口径：**功能类阻断项已全部关闭；发布仍被时间类门禁挡住**（24h 长稳、GL14 大规模、72h）
- 生产开关：`dataark.etl.enabled` **保持 `false`**，由发布负责人确认后才可开启

关联文档：[ETL-RELEASE-READINESS](ETL-RELEASE-READINESS.md)（能不能发）｜
[ETL-G-GATE](ETL-G-GATE.md)（门禁台账）｜[S2-MEMORY-ANALYSIS](S2-MEMORY-ANALYSIS.md)（内存专项）｜
[DEVELOPMENT-PROGRESS](DEVELOPMENT-PROGRESS.md)（过程与风险登记）

---

## 1. 支持的配置范围（真机验证过的边界）

| 维度 | 已验证 | 未验证 / 仍拒绝 |
|---|---|---|
| 并行度 | **1 / 2 / 3 / 4**（矩阵 A–F 全过；p=2 另有深层验收） | **> 4 服务端拒绝**（`dataark.engine.max-sync-parallelism` 默认 4） |
| 部分列更新 | 单表 + 全列或部分列；**含 DELETE 传播**（12 项矩阵） | 部分列 + 多表（Stream Load 的 columns 头是作业级单值） |
| 序列列（sequence） | 有 / 无 sequence 都支持删除 | — |
| 组合主键 | 支持（精确删除，不误删同 id 另一键） | — |
| 主键变更 | 支持（旧键消失、新键出现） | — |
| 区间补数 | KEY 模式**双闭区间**；TIME 模式左闭右开 | 复合主键做区间分片（区间列只作用在范围列上） |
| 核对规模 | 单次 ≤ **500 000 键**（硬上限 `MAX_MAX_KEYS`）；千万级用**区间拼接** | 单次 > 50 万键（会被截断标记，不会谎报通过） |
| 迁移/Metabase | 不支持 Doris 侧的"软删除"能力（GL8/GL13 不适用） | — |

**并行度的代价（写进 SLA）**：并行度 > 1 时「快照写完 → 增量可见」多一个 checkpoint 周期，
默认 30s 下实测 17~32s；并行度 1 是 5.4s。这是 Flink CDC 保证 exactly-once 交接的设计。

---

## 2. 实测性能与容量（本机隔离栈，资源被刻意调小 ⇒ 数字偏保守）

| 场景 | 实测 | 备注 |
|---|---|---|
| 千万级实时快照 | **7 112 行/秒** | 并行度 1；增量延迟 8.7~18 秒 |
| 千万级历史补数 | **132 646 行/秒**（9 975 000 行 / 75.2s，20 片） | Stream Load batch 2 万 |
| 千万级完整核对 | **79 167 键/秒**（40 段 × 25 万键，覆盖率 1.0、零截断） | 单段 3.1s |
| 单次核对内存 | **0.39 KiB/键**（改造前 1.4 KiB/键） | 50 万键 ≈ 190 MiB |
| 平台稳态内存 | RSS 380~395 MiB；**GC 后存活集 29 MiB 稳定** | 3 任务长稳 |
| 集群内存 | TM 进程 2048m、JM 进程 2048m、BE 3g、FE 2.5g、平台 3g | 见 §3 |

---

## 3. 生产部署建议（按实测，不是推断）

| 项 | 建议值 | 依据 |
|---|---|---|
| 平台容器 | **3 GiB 上限**（堆按上限 70% ≈ 2.1 GiB） | 核对 2 并发 × 50 万键峰值 1.8 GiB（改造后 0.79~1.3 GiB） |
| 平台 JVM | `-XX:MaxRAMPercentage=70` + `-XX:G1PeriodicGCInterval=30000 -XX:+G1PeriodicGCInvokesConcurrent` | 空闲期归还内存实测 RSS 2678→852 MiB |
| **容器上限铁律** | **必须 ≥ 组件自报进程内存** | 实测踩坑：FE 给 1500m 跑在 1497/1500、JM 给 1500m 用 1139m，长稳中途会被 cgroup OOM kill（日志只有"进程没了"） |
| Doris BE | ≥ 4 GiB（有并发导入/Compaction 时 ≥ 8 GiB） | 千万级补数峰值 2.9 GiB、核对 1.6~2.2 GiB |
| Doris FE | ≥ 2.5 GiB | FE 的 JVM 堆默认就 2g |
| Flink JM/TM | 每 slot ≥ 2 GiB；slot 总数 ≈ Σ 并行度 × 1.2 | 并行度 1~4 已验证 |
| checkpoint | **必须开**（默认 30s、EXACTLY_ONCE、保留 3） | 不开则并行度 > 1 静默丢增量（ADR-0063） |
| 核对并发 | 2（`ReconcileConfig` 固定线程池） | 不要为提高速度调大：瓶颈是源库压力与单作业常驻 |
| 源库 | 快照期允许 `Threads_running ≈ 5`、无行锁等待 | 千万级实时链路实测 |

---

## 4. 已验证的能力（附脚本，可复跑）

| 能力 | 脚本 | 结论 |
|---|---|---|
| G 门禁主链路 | `tests/etl-g-gate/driver.py` | GL1 14/14、GL2/GL3 11/11 |
| GL5 组合语义 | `tests/etl-g-gate/gl5-matrix.py` + `gl5-shared-legacy.py` | 12/12 + 2/2 |
| 并行度矩阵 | `tests/etl-g-gate/parallelism-matrix.py` | A–F（1/2/3/4 并行度）全过 |
| 并行度深层验收 | `tests/etl-g-gate/parallelism-acceptance.py` | 快照完整性/增删改/主键变更/TM kill 恢复/并发互不串写 |
| 千万级补数 + 核对 | `tests/etl-g-gate/gl10-scale.py` | 补数 132 646 行/秒、核对覆盖率 1.0、零截断 |
| 长稳 | `tests/etl-s1-cluster/soak.py` + `soak-analyze.py` | 进行中（判据可执行：一致性/全运行/存活集/checkpoint/重启） |
| 区间边界 | `BackfillPlannerTest`（8 例边界矩阵） | 单条/空区间/首尾/相邻/重试/MAX 溢出/负数/复合主键 |

---

## 5. 残留风险（如实登记，不隐藏）

| 风险 | 现状 | 处置 |
|---|---|---|
| **S1 Flink Metaspace 增长** | **未根治**：共享 JM 下每作业 +6 个类加载器、约 9~13 MiB，不卸载 | 生产用**专属集群**（停作业即回收，ADR-0062）；共享集群只跑小任务并靠重启策略兜底。本轮长稳观测到 JM Metaspace 180.8 MiB 稳定、Old GC 0 次（未触发 S1 表征） |
| **S2 平台内存** | **已定性 + 已整改**：不是泄漏；流式核对把单作业常驻降到 0.39 KiB/键 | 生产必须落实容器上限 + 空闲期 GC + 核对并发/键数预算（§3） |
| checkpoint 存储 | 默认 JobManager 内存，JM 重启后历史 checkpoint 不可用 | 需要跨重启恢复请配 `dataark.engine.checkpoint-storage`；当前故障恢复走 binlog 回放 |
| 共享目标表删除 | **行级语义**：任一任务删键会带走整行（Doris 唯一键模型决定） | 列级写入互不覆盖 + 重叠显式确认 + 文档如实告知 |
| 区间删除落在快照窗口 | 未验证：删除恰好发生在初始快照期间的行为 | 补数/核对已按幂等设计；仍建议变更窗口避开首次快照 |
| 单实例约束 | 会话/排队/巡检都在进程内 | 多实例前需共享会话 + 分布式锁 |
| 未验证的大规模档位 | GL14 大规模、72h 长稳未完成 | 见 §6 |

---

## 6. 门禁状态与下一步

| 门禁 | 状态 |
|---|---|
| GL1–GL12（除 GL8/GL13 不适用） | **通过** |
| GL10 千万级（实时/补数/核对） | **通过** |
| GL14 24h 长稳 | 进行中（起点 2026-12-13 00:20，判定脚本 `soak-analyze.py`） |
| GL14 大规模档位 | 待跑（`tests/etl-g-gate/gl14-large-scale.py`） |
| 最终 72h 长稳 | 待跑（24h 不替代） |

**下一步（按顺序，不跳档）**：24h 跑满并判读 → GL14 大规模 → 复跑完整 GL5（当前 slot 不足）
→ 72h 长稳 → 由发布负责人确认后开启 `dataark.etl.enabled`。
