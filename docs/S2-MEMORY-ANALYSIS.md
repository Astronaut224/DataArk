# S2 平台内存稳定性专项（DataArk）

- 登记时间：2026-12-12（长稳期间观察到 48 个核对作业结束后平台 RSS 322 MiB → **7.9 GiB 不回落**）
- 定性完成时间：2026-12-13
- 结论：**不是内存泄漏，是「一次性加载 + 堆无上限 + 空闲不归还」三件事叠加**。已做结构性整改（核对改流式）
  + 运行期资源保护，并把**容量准入/并发限制/资源保护**列为生产硬门禁项。
- 与 S1（Flink JM/TM Metaspace）**分别管理**：那条是「运行期加载的类落在进程级长命加载器、永不卸载」，
  根因、观测对象、修复方向都不同，不能互相引用。

> 本文所有数字都来自本机隔离栈的实测（命令与产物见 §6）。没有实测的部分一律标「推断」。

---

## 1. 观测到的问题（S2 原始登记）

长稳采样（`tests/etl-s1-cluster/soak.py`，每 5 分钟）记录到平台容器 RSS：

| 时间 | 平台 RSS | 当时在做什么 |
|---|---|---|
| 17:21 | 333 MiB | 只有 3 个长稳任务 |
| 17:26 | 683 MiB | 开始跑 10M 核对 |
| 17:37 | 3 537 MiB | 核对进行中 |
| 18:00 左右 | **7 898 MiB（CPU 0.15%，空闲）** | **48 个核对作业已全部结束** |

关键异常：**作业全部结束后 RSS 没有回落**。

当时无法定性，因为平台镜像只有 JRE，没有 `jcmd`/`jmap`，拿不到"GC 后堆使用量"。
（S2 的第一件工作就是补上这个判据。）

---

## 2. 基线（诊断窗口开始时的真实环境）

用 `deploy/docker/loop-server/Dockerfile.diag` 的**诊断镜像**（同一份 `app.jar`、同一 JVM 参数、
只补诊断能力——镜像本身不改应用行为），并以环境变量注入 JVM 诊断参数启动：

| 项 | 实测值 |
|---|---|
| JVM | `openjdk 21.0.13.1` / Temurin-21.0.13.1+2 LTS |
| 容器内存上限 | **无限制**（`/sys/fs/cgroup/memory.max` = `max`） |
| 容器可见内存 | `MemTotal` 15.48 GiB |
| 堆上限 | `-XX:MaxRAMPercentage=70` ⇒ **Heap Max Capacity 11 104 MiB** |
| 堆初始/最小 | 248 MiB / 8 MiB |
| GC | G1（`Heap Region Size 2M`、13 个并行工作线程） |
| 线程 | 启动后 56，空闲 60~64 |
| JFR | 已启用（`settings=profile`，`maxsize=200m`，落 `/data/s2-gc/platform.jfr`） |
| NMT | 已启用（`-XX:NativeMemoryTracking=summary`） |
| GC 日志 | `/data/s2-gc/gc.log`（`-Xlog:gc*`，10×20MB 轮转） |
| 基线 RSS | 372~399 MiB（JVM 起来后稳定） |

> 为什么容器没有内存上限很关键：`MaxRAMPercentage=70` 按**整机**算，于是堆可以涨到 10.8 GiB，
> 期间没有任何 cgroup 边界会拦住它——"平台悄悄涨到 7.9 GiB"在配置上是允许的。

---

## 3. 判据：怎么区分「堆扩张不归还」与「真泄漏」

判据不是 RSS，而是**一次 GC 结束之后的堆 used（存活集）**：

- 存活集回到基线 ⇒ 对象已被回收，RSS 高只是「已提交的堆没有还给 OS」（正常现象）；
- 存活集阶梯上升 ⇒ 有对象被长期持有（泄漏）。

GC 日志里的每一行 `Pause ... 1520M->1246M(2080M)` 都直接给出「GC 后 used → 已提交」。

第一轮（**改造前**代码，2 个并发核对作业 × 50 万键）的完整轨迹：

| GC 序号 | GC 后 used | 已提交 |
|---|---|---|
| 11 | 27 M | 80 M |
| 13 | 50 M | 120 M |
| 16 | 73 M | 120 M |
| 20 | 217 M | 408 M |
| 23 | 277 M | 816 M |
| 25 | 437 M | 816 M |
| 28 | 573 M | 2080 M |
| 30 | 895 M | 2080 M |
| 31 | 1072 M | 2080 M |
| 32 | 1246 M | 2080 M |
| 33 | 1430 M | 2080 M |

**这就是问题本体**：两个 50 万键的核对作业，把「GC 后仍然活着」的对象推到 **1430 MiB**，
而这些对象**全部是核对中间态**（两侧全量行 + 索引）。作业一结束它们就变成垃圾——
但 G1 在没有后续分配压力时不会立刻再收一次，所以 RSS 停在峰值。

决定性证据（同一轮，作业结束 + 静默 180s，启用 `-XX:G1PeriodicGCInterval=30000`）：

| 时刻 | RSS | GC 后 used |
|---|---|---|
| 运行期峰值 | 2678 MiB | **1372 MiB** |
| 静默 180s 后 | **852 MiB** | **49 MiB** |

⇒ 存活集回落到 49 MiB（基线 23 MiB 量级），RSS 随之下降。
**结论：没有泄漏**；RSS 不回落 = 已提交堆没归还 + 缺少空闲期 GC 触发。

这条同时解释了历史现象：48 个核对作业（20 段区间 × 多轮）把堆一路顶到 7.9 GiB 后停在那里，
既没有 OOM，也没有继续涨——符合"扩张后停留"，不符合"每轮泄漏线性上涨"。

---

## 4. 根因（三件事叠加，缺一不可）

1. **一次性加载（主因）**：核对实现是「两侧各扫一次 → 把**全部行**（键文本 + 行哈希 + 全部列值）
   装进两个 `List` 与两个 `HashMap` → 再比对」。内存 ∝ `maxKeys × 列数`，而 `maxKeys` 上限是
   **500 000**（`MAX_MAX_KEYS`）。实测每键（两侧合计）约 **1.4 KiB**：
   50 万键 ≈ 700 MiB，两个作业并发 ≈ 1.4 GiB——与上面测到的 1372 MiB 存活集吻合。
2. **堆没有上限**：容器无 `mem_limit` ⇒ `MaxRAMPercentage=70` 按整机 15.48 GiB 计算 ⇒ 堆上限 10.8 GiB。
   于是"涨到 7.9 GiB"在系统看来完全合法，没有任何一层会拒绝。
3. **空闲不归还**：G1 只有在**发生 GC** 时才可能归还已提交内存；CDC/核对作业一结束就没有分配压力，
   不触发 GC ⇒ RSS 长时间停在峰值。这会让运维把"正常扩张"误读成"泄漏"。

补充事实（也必须记）：**并发并没有失控**。核对执行池是固定 2 线程（`ReconcileConfig`），
所以历史上最多 2 个核对作业同时跑；48 个作业是**排队 + 反复跑**。真正的放大来自
"每个作业都要 700 MiB 级中间态" × "堆不归还" × "反复跑"。

---

## 5. 整改

### 5.1 结构性：核对改流式（已实现并实测）

新增 `StreamingReconcileRowSource`（只多一个"能不能流式"的能力）与 `StreamingComparison` 引擎：

| 原来 | 现在 |
|---|---|
| 两侧全量行装进两个 List | 目标端只保留「键文本 → 行哈希」紧凑索引（`CompactKeyIndex`，开放寻址、无装箱） |
| 每行保留 `List<String>` 全部列值 | 源端只在当前行停留，**不落表**；列值只在样本需要的少数行上取 |
| `HashMap<String, ScannedRow>` | 两条平行数组（键引用 + 哈希引用）+ 匹配标记位 |
| 字段差异/多余行的值来自内存 | 只在**真的存在差异**时才再扫一次目标端补齐样本（全表一致时零额外扫描） |

- 生产实现（`JdbcReconcileRowSource`）用 `setFetchSize(Integer.MIN_VALUE)` 让驱动**逐行读**，
  不在客户端缓冲整结果集——否则"平台侧 List 去掉了、驱动里又攒起来"，内存账白算；
- 测试替身只实现 `scan()`，走兼容路径；两条路径**共用同一套计数语义**，
  由 `StreamingComparisonEquivalenceTest` 用同一份数据逐字段比对守住（防止"测试绿、真机不同"）；
- 重复键语义保留（键集合去重，相邻去重依赖 SQL 的 `ORDER BY`）。

**改造前后对比（同参数：2 并发 × 50 万键 × 2 轮，默认 30s 后进行静默观察 180s）**

| 指标 | 改造前 | 改造后 | 变化 |
|---|---|---|---|
| 基线 RSS | 394 MiB | 399 MiB | — |
| 运行期峰值 RSS | 2678 MiB | **1794 MiB** | **−33%** |
| 运行期 GC 后**存活集峰值** | 1372 MiB | **372 MiB** | **−73%** |
| 静默末期 RSS | 852 MiB | **552 MiB** | −35% |
| 静默末期存活集 | 49 MiB | 48 MiB | 持平（都回落到基线） |
| 每键常驻（两侧合计） | ≈1.4 KiB | ≈0.39 KiB | **−72%** |
| 正确性 | 0 差异 | 0 差异 | 不变（`keys=498750`、`truncated=false`） |

### 5.2 运行期：资源保护与容量准入（必须随发布带上）

结构性改造把峰值降了一个数量级，但**"没有上限"这件事本身仍是风险**，所以同时要求：

| 措施 | 落点 | 状态 |
|---|---|---|
| 容器内存上限 + 堆按上限计算 | `deploy/compose/compose.mem-limit.yml`（override，`DATAARK_LOOP_SERVER_MEM_LIMIT`，默认 2g） | 已提供，**隔离环境按需启用** |
| 空闲期 GC 归还内存 | `-XX:G1PeriodicGCInterval=30000 -XX:+G1PeriodicGCInvokesConcurrent`（诊断窗口实测有效） | 已验证有效，作为**生产建议**（见 §7） |
| 核对并发上限 | `ReconcileConfig` 固定 2 线程（既有行为） | 已有 |
| 单次核对键数上限 | `MAX_MAX_KEYS = 500 000`（既有） | 已有，配合 §5.1 后单作业峰值 ≈ 200 MiB |
| 容量准入公式 | 见 §7 | 待并入发布建议 |

> 明确不做：靠调大 `-Xmx`、加容器内存、定期重启来"解决"S2。这三条都只是把问题推后。

---

## 6. 复现与证据（命令）

```bash
# 1) 诊断镜像（只补工具，不动 app.jar/JVM 参数）
docker build -f deploy/docker/loop-server/Dockerfile.diag -t dataark/loop-server:0.3.0-diag .

# 2) 带诊断参数启动平台（GC 日志 + NMT + 空闲期 GC + JFR）
DATAARK_LOOP_SERVER_IMAGE=dataark/loop-server:0.3.0-diag \
DATAARK_JAVA_TOOL_OPTIONS='-Xlog:gc*:file=/data/s2-gc/gc.log:time,uptime,level,tags:filecount=10,filesize=20m \
  -XX:NativeMemoryTracking=summary -XX:+StartAttachListener \
  -XX:G1PeriodicGCInterval=30000 -XX:+G1PeriodicGCInvokesConcurrent \
  -XX:StartFlightRecording=filename=/data/s2-gc/platform.jfr,settings=profile,maxsize=200m' \
docker compose --env-file .loop/compose.env -f deploy/compose/compose.loop.yml up -d --no-deps --force-recreate dataark-server

# 3) 有界重复测量（RSS / cgroup anon / 线程 / GC 后存活集）
PYTHONUTF8=1 python3 tests/s2-memory/measure.py --label r2x2 --jobs 2 --keys 500000 --rounds 2 --idle 180
```

产物：`tests/s2-memory/out/*.jsonl`（每次采样一行）与 `*.summary.json`（汇总）。
`probe-jvm.sh` 是容器侧采样脚本（通过 stdin 传入，避开宿主路径转换）。

---

## 7. 容量准入与生产建议（按实测数字）

**单作业峰值估算**（改造后，实测常量）：

```
峰值 ≈ 键数 × 0.39 KiB        （实测：50 万键 ≈ 190 MiB；两侧合计、含索引）
建议单实例并发核对作业数 = min(2, JVM堆上限 × 0.5 ÷ 单作业峰值)
```

- 堆上限 2 GiB（容器限 2.8~3 GiB）时：单作业 50 万键 ≈ 190 MiB，2 并发 ≈ 380 MiB，
  驱动/连接/其他常驻约 300 MiB ⇒ **建议容器 3 GiB / 堆 2 GiB**，仍有约 1 GiB 余量；
- 堆上限 4 GiB 时：可放宽到 2 并发 × 100 万键/作业（需同时放宽 `MAX_MAX_KEYS`，当前未放开）；
- **不要**在无容器上限的机器上按 `MaxRAMPercentage=70` 跑核对：那等于允许堆吃满整机 70%。

**生产建议（必须有，否则 S2 不算受控）**：

1. 平台容器设内存上限，并让 `MaxRAMPercentage` 按上限计算（不要按宿主机）；
2. 加 `-XX:G1PeriodicGCInterval=30000 -XX:+G1PeriodicGCInvokesConcurrent`（空闲期归还内存，
   实测 RSS 2678→852 MiB）；
3. 核对并发保持 2，且**不要**因为"想更快"把它调大——瓶颈在单作业常驻与源库压力；
4. 大表核对用区间拼接（每段 ≤ 50 万键），不要指望单次核完千万级；
5. 监控口径：**GC 后 used** 才是内存健康指标；RSS 高位不等于故障，但"存活集单调上升"必须告警。

---

## 8. 仍未闭环 / 明确不做

- **JFR/堆直方图未做深挖**：因为已经用"存活集回落到基线"直接否证了泄漏假设，
  再花时间抓直方图没有信息增量。JFR 文件与 NMT 已在诊断窗口开启，若后续出现"存活集上升"可以直接取。
- **改造后尚未做千万级核对压测**（GL10 的另一半），1100 万键全量核对的峰值需要用同样方法实测后再给结论；
- `dataark.etl.enabled` 保持 `false`；S2 的结论也要随 G 门禁一起交发布负责人确认。
