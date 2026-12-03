# ADR-0009：运行生命周期（提交、状态、停止、恢复）

- 状态：已接受
- 日期：2026-11-24
- 关联：T006；`docs/API.md` §7；`docs/ADR/ADR-0007-cdc-engine-boundary.md`、`ADR-0008-task-versioning.md`

## 背景

T005 只做到「配置与版本」。T006 要把它真正跑起来：提交到 Flink 集群、看状态、停止、从保存点恢复。约束：

1. 提交必须走 **Flink CDC CLI**（REST 不能提交 YAML，ADR-0007）；
2. 密码只应在提交瞬间存在，且不能落库、不能进日志；
3. 用户可能连点两次提交——不能产生两个作业同时写同一张 Doris 表；
4. 失败必须留下痕迹（否则「为什么没数据」无从排查）；
5. 停止/恢复必须与 Flink 1.20 的真实 REST 语义一致（T004 实测：`?mode=stop` 已移除）。

## 决策

### 1. run 是提交动作的记录，绑定不可变版本

`sync_task_run` 记录 `task_id + task_version + job_id + status + trigger`：
- `trigger=SUBMIT` 表示首次提交，`RESUME` 表示从保存点恢复；
- `task_version` 指向 `sync_task_version`，因此「某次运行用的是哪份配置」永远可回答；
- run 与任务版本的关联是单向的：版本被冻结，run 只是引用。

### 2. 活跃 run 唯一，两层保证

- 服务层：提交前 `findActive(taskId)`，存在则 409；
- 数据库层：部分唯一索引
  ```sql
  CREATE UNIQUE INDEX ux_sync_task_run_active ON sync_task_run (task_id)
      WHERE status IN ('SUBMITTING','RUNNING','STOPPING');
  ```
  并发点击时第二个 INSERT 直接失败，而不是靠「大概率不会同时」。

终态（STOPPED/CANCELED/FAILED/FINISHED）不在索引范围，因此失败后可立即重试。

### 3. 密码只活一次：临时文件 + finally 删除

提交流程：`解密 → assemble → generate YAML → createTempFile(600) → CLI → deleteIfExists`。

- 临时文件权限尽力设为 `OWNER_READ/OWNER_WRITE`（POSIX 平台生效，Windows 退化为默认权限并记 debug 日志）；
- 删除放在 `finally`，即使 CLI 抛异常也执行；
- `message` 只保存 CLI 输出尾部且**逐行剔除含 password/secret 的内容**（`CliCdcEngineClient.tail`）；
- 响应永远不含 YAML 全文与密码（用例断言）。

### 4. 提交失败也写 run

失败时 run 落为 `FAILED` + 脱敏 message，接口仍返回 201（本次操作确实创建了一条运行记录）。
这样界面能展示「提交失败：退出码 1 …」而不是一句无上下文的 500，同时不影响重试（FAILED 不占活跃位）。

### 5. 状态以 Flink 为准，但收敛语义由我们决定

- 刷新时读 `GET /jobs/{id}`，映射：`RUNNING/INITIALIZING/RESTARTING/CREATED/RECONCILING → RUNNING`，
  `CANCELLING → STOPPING`，`FAILED → FAILED`，`CANCELED → CANCELED`；
- `FINISHED` 有歧义：可能是「我们请求过停止」的收尾，也可能是作业自己跑完（流作业一般不会）。
  因此用当前状态区分：`STOPPING + FINISHED → STOPPED`，否则 `→ FINISHED`；
- 终态不再查询 Flink，避免无意义的 REST 调用。

### 6. 停止/取消/重复停止

| 动作 | Flink 调用 | 结果状态 |
|---|---|---|
| 停止（优雅） | **POST** `/jobs/{id}/stop`（body `{"drain":true}`） | `STOPPING` → 收敛后 `STOPPED` |
| 取消 | PATCH `/jobs/{id}?mode=cancel` | `STOPPING` → 收敛后 `CANCELED` |

`STOPPING` 再次调用 stop 返回 409：重复触发会再要一次保存点，可能互相覆盖。

### 7. 优雅停止必须提供保存点目录（实测修正）

`POST /jobs/{id}/stop` 带 `drain=true` 时，Flink **要求** `targetDirectory`，否则返回 HTTP 400
（T006 端到端首次停止即踩到）。因此 `dataark.engine.savepoint-directory` 是提交/停止的必备配置项之一，
停止时随请求体下发。

同时，引擎异常（`EngineException`）统一映射为 **502 `ENGINE_CALL_FAILED`**，
不再落到 500 —— 这是「上游依赖不可用」，不是本服务内部缺陷。

### 8. STOPPING 不可被 Flink 的 RUNNING 覆盖（实测修正）

停止请求发出后，Flink 在收敛期间仍可能报 `RUNNING`。若按「以 Flink 为准」直接覆盖，
停止意图会丢失，最终 `FINISHED` 被记成「自然结束」（`FINISHED`）而不是「已停止」（`STOPPED`）。
规则改为：**当前状态为 STOPPING 时，RUNNING 系状态不覆盖它**；只有 `FINISHED → STOPPED`、
`CANCELED → CANCELED`、`FAILED → FAILED` 才终结。

### 9. server-id 冲突检测

MySQL CDC 的 `server-id` 在同一 MySQL 实例上必须唯一。提交前遍历**其他任务的当前版本**，
发现相同区间即 409 并指出占用者名字。

当前实现是 O(任务数) 的逐条比较（任务量小、可读性好）。任务数上来后应把 `server_id` 冗余到
`sync_task` 并加唯一索引，同时在提交前校验集群内已占用的区间。

## 后果

- 集群侧的作业生命周期（failover、checkpoint 配置）仍由 Flink 负责，平台只做提交与收敛观察；
- 平台重启后「活跃 run」仍是数据库记录，靠 `refresh` 重新对齐 Flink（不会自动丢失，也不会自动续跑）；
- 未实现自动巡检（定时 refresh），目前依赖前端刷新与运维手动调用；T011 交付项；
- 保存点路径由 Flink 目标目录决定（`--flink-home` 与集群配置），平台只透传；生产需固定保存点目录并纳入备份策略；
- 同一任务不允许并行两个 run，意味着「先停再起」是唯一路径，切换期间存在短暂空窗——这与 Doris 侧
  UNIQUE KEY 覆盖语义一起，构成 T005/T006 遗留的风险点，需在 T007 补数方案里一并考虑。
