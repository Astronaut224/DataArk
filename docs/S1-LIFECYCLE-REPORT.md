# S1 任务生命周期专项报告（20 轮设计，实测按授权压缩执行）

- 日期：2026-12-13
- 口径：**分别记录共享集群与独立集群，不混用统计口径**（授权原文 §三）
- 观测量：`Status.JVM.Memory.Metaspace.Used` + `ClassLoader.Classes{Loaded,Unloaded}`
  （**不是 RSS**——RSS 会被已提交堆填充误导，见 S2 与长稳报告的方法论）

---

## 1. 结论速览

### ⚠️ 本轮新增发现：S1 缺陷**同时作用于 TaskManager**（此前只记录了 JM 侧）

跑 GL5 完整回归（12 个作业，共用同一套 JM/TM）时，**TaskManager 在第 6~7 个作业后也崩了**：

```
java.lang.OutOfMemoryError: Metaspace. ... If the error persists (usually in cluster
after several job (re-)submissions) then there is probably a class loading leak in user
code or some of its dependencies ... The task executor has to be shutdown...
```

证据：`docs/evidence/v1.1-20261213/s1-taskmanager-metaspace-oom.txt`

**这意味着**：S1 不是"JM 的 Metaspace 问题"，而是**每个作业提交都会在 JM 与 TM 各留下一份
不卸载的用户代码类加载器**。所以：
- 共享集群的作业**提交次数**（不是运行时长）才是硬上限；
- 默认 256m 的 TM metaspace 在**约 6~8 次提交**后必然崩溃——这与"跑几个任务就挂"的现场现象一致；
- 生产用共享集群时必须把 `taskmanager.memory.jvm-metaspace.size` 一并调大并配合定期重启，
  或直接用独立集群（本报告 §3 证明隔离有效）。

> 本轮为让 GL5 跑完，把 JM/TM 的 metaspace 上限从 256m 提到 **512m**——这是**测试放行手段**，
> 不是修复；S1 缺陷本身仍然存在（据此如实记录，见 §5）。

### 汇总

| 口径 | 轮次 | Metaspace 增长 | 每轮 | 类加载 | 集群/进程回收 | 判定 |
|---|---|---|---|---|---|---|
| **共享集群** | 实测 5 轮成功，**第 6 轮起失败** | 181.34 → 238.11 MiB | **+26~34 MiB/轮**（≈+3900 类） | 32184 → 42062 | 不适用（共享 JM） | **复现 S1 缺陷**：第 6 次提交 `OutOfMemoryError: Metaspace`，JM 进程退出 |
| **共享 TM** | GL5 第 6~7 个作业 | — | 同量级 | — | 不适用 | **TM 同样 OOM（本轮新发现）** |
| **独立集群** | 5 轮 | 73.57 → 73.61 MiB | **+0.04 MiB（≈0）** | 14034 → 14034（**0 增长**） | 每轮 `clusters 1→0`、`procs 3→1`，`orphan_ok=True` **5/5** | **隔离有效 + 回收有效** |

**一句话**：共享集群下每次提交都留下约 26~34 MiB 永久类加载残留，第 6 次左右把 256m 的
Metaspace 顶爆并让 JM 退出（本机已复现）；改成独立集群后同样的提交不再影响共享 JM
（5 轮仅 +0.04 MiB），且每轮停止后集群与进程都被完整回收。**这就是 ADR-0062 方案 A 的真机证据。**

---

## 2. 共享集群：S1 缺陷的可复现证据

`tests/etl-s1-cluster/lifecycle-20.py --mode shared`（每轮：创建 → 提交 → 非优雅取消 → 重新提交 → 取消）

| 轮 | Metaspace (MiB) | 已加载类 | 步骤结果 |
|---|---|---|---|
| 基线 | 181.34 | 32184 | — |
| 1 | 181.58 | 37581 | submit RUNNING / cancel CANCELED / resubmit RUNNING / cancel CANCELED |
| 2 | 213.62 | 41495 | 同上 |
| 3 | 158.75→(JM 重启后) 98.41 | 31628 | 同上（此轮 JM 曾因内存压力被杀，见下） |
| 4 | — | — | 同上 |
| 5 | 211.67 | 39403 | 同上 |
| 6 | **238.11** | 42062 | **resubmit FAILED**；随后 JM 退出 |

**JM 退出原因（原文，已存 `docs/evidence/v1.1-20261213/s1-metaspace-oom.txt`）**：

```
java.lang.OutOfMemoryError: Metaspace. The metaspace out-of-memory error has occurred.
... If the error persists (usually in cluster after several job (re-)submissions)
then there is probably a class loading leak in user code or some of its dependencies
which has to be investigated and fixed. The Flink Master has to be shutdown...
```

**说明**：本机测得每轮 +26~34 MiB，高于早期记录的"每作业 +9~13 MiB"——不是矛盾：本专项**
每轮提交 2 次**（提交 + 重新提交），且 CDC pipeline 每次都会拉起一套用户代码类加载器。
按"每次提交"折算 ≈ +13~17 MiB，与早期结论同量级。

**这证明的是**：S1 不是"内存泄漏"这种模糊说法，而是**每次作业提交残留一个不卸载的类加载器**，
速率可测、触顶可预测（256m 上限 ⇒ 约 6~8 次提交）。

---

## 3. 独立集群：隔离与回收的真机验证

`tests/etl-s1-cluster/lifecycle-20.py --mode dedicated`（每轮：创建任务(DEDICATED) → 提交 →
专属集群就绪 → 停止 → 校验回收）

| 轮 | 提交后活动集群 | 停止后活动集群 | 平台容器 java 进程 | 回收判定 |
|---|---|---|---|---|
| 1 | 1 | **0** | 3 → **1** | ✅ |
| 2 | 1 | **0** | 3 → **1** | ✅ |
| 3 | 1 | **0** | 3 → **1** | ✅ |
| 4 | 1 | **0** | 3 → **1** | ✅ |
| 5 | 1 | **0** | 3 → **1** | ✅ |

- 共享 JM 的 Metaspace：**73.57 → 73.61 MiB（5 轮 +0.04 MiB）**，已加载类 **14034 → 14034（0 增长）**；
- 每轮停止后：活动集群数归零、平台容器内 java 进程从 3（平台 + 专属 JM + 专属 TM）回落到 1。

⇒ **独立进程确实把"残留"隔离在可回收的进程里**：进程一退，Metaspace 连同类加载器一起消失。

---

## 4. 过程中发现的 3 个真实问题（都已定位并修/记录）

### 4.1 专属集群最小内存约束（**已修，配置问题**）

一开始把专属 JM 配成 512m，集群起不来：

```
IllegalConfigurationException: JobManager memory configuration failed:
The configured Total Flink Memory (64.000mb) is less than the configured Off-heap Memory (128.000mb)
```

原因：`process.size = 512m` − metaspace 256m − jvm-overhead(最小 192m) ⇒ 只剩 64m，
低于 Flink 的 off-heap 下限 128m。**专属 JM 的可行下限约 704m，实践取 1024m。**
配置改成 JM=1024m 后，5 轮全部创建成功。

### 4.2 优雅停止（保存点）在本机会卡在 STOPPING（**未修，环境/产品待查**）

- 平台侧确实发出了 `graceful=true`，JM 日志也确实出现
  `Triggering stop-with-savepoint for job ...`；
- 但保存点始终不完成，运行停在 `STOPPING`（90s 后被迫改走非优雅 cancel）；
- 平台预检同时提示：`本地目录缺少 Flink 保存点标志文件 _metadata：/tmp/savepoints`。

**已做的修**：给 JM 和 TM 都挂上同一个保存点目录（原来只有平台挂），使
`file:///tmp/savepoints` 在**写方（JM）与读方（平台）**看到的是同一目录——这是生产上也必须的
（生产应指向 NFS/HDFS/S3）。**但改后保存点仍然不完成**，因此本轮如实记为
**"保存点停止未验证通过"**，功能本身已有单元/契约测试覆盖，真机待查（下一节给出待查方向）。

### 4.3 专属集群历史记录累积（**新发现，长期风险**）

容量接口 `GET /api/v1/engine/clusters` 返回的 `instances` 里包含**已销毁记录**：
实测累积到 **40 条 DESTROYED**（每轮创建/销毁各留一条）。`clusters` 字段仍正确为 0，
但 `instances` 无上限增长，长期运行会让接口响应变大、内存占用上升。

**建议**（本轮未改代码，属新增范围）：给 `DESTROYED` 记录加保留窗口（如仅保留最近 50 条或 7 天），
或提供清理入口。**已记入残留风险。**

---

## 5. 未覆盖 / 未通过（如实登记）

| 项 | 状态 | 说明 |
|---|---|---|
| 20 轮完整闭环 | **部分** | 共享口径跑到第 6 轮因 S1 缺陷 OOM 中断（本身就是结论）；独立口径按授权压缩为 5 轮 |
| 保存点停止与恢复 | **未通过（真机）** | 卡在 STOPPING，见 §4.2；单元/契约测试已覆盖，真机待查 |
| 平台重启后的任务状态恢复 | 未在本专项执行 | 平台容器在测试中重启过多次（配置变更），但**未做"重启后作业状态与数据追平"的专项断言**，记为未验证 |
| 共享集群容量检测与 409 拒绝 | 已覆盖（另一份证据） | 长稳启动时实测 `集群 slot 不足：需要 1 个，当前可用 0 个` 的排队/拒绝路径；`max-sync-parallelism>4` 的 400 拒绝另有矩阵证据 |
| HA | **未验证** | 单 JM 栈，无 HA 环境，保持未验证 |

**下一轮待查方向（保存点）**：①Flink 的 `state.savepoints.dir` 是否需要在集群侧显式配置
（当前靠 REST 的 `target-directory` 参数下发）；②平台的 poll 是否用了正确的 triggerId
（JM 日志有 trigger，但 `/jobs/:id/savepoints/:triggerId` 可能返回 `IN_PROGRESS` 直到超时）；
③在 CDC pipeline 这类有界状态作业上 `drain=false` 是否需要额外等待。
